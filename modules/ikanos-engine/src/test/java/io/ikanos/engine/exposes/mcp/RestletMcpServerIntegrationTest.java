/**
 * Copyright 2025-2026 Naftiko
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */
package io.ikanos.engine.exposes.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import java.io.File;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The Restlet MCP server ({@link RestletMcpServer}, #838) against the default one: the same
 * capability runs on both, over HTTP, and the tools they list and the results of their calls
 * must match. The {@code _meta} of results is left out, as Restlet merges it where the default
 * server replaces it, a wire change #838 accepts.
 */
class RestletMcpServerIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.lenientJson();
    private static final String CAPABILITY =
            "src/test/resources/mcp/mcp-untyped-input-capability.yaml";
    private static final String VERSION = ProtocolDispatcher.MCP_PROTOCOL_VERSION;
    private static final String TITLED = "src/test/resources/mcp/mcp-hints-capability.yaml";
    private static final String TAGGED = "src/test/resources/mcp/mcp-tool-catalog-capability.yaml";

    private static McpServerAdapter restlet;
    private static McpServerAdapter standard;
    private static HttpClient client;

    @BeforeAll
    static void startBoth() throws Exception {
        client = HttpClient.newHttpClient();
        standard = start(false);
        restlet = start(true);
    }

    @AfterAll
    static void stopBoth() throws Exception {
        if (restlet != null) {
            restlet.stop();
        }
        if (standard != null) {
            standard.stop();
        }
        client.close();
    }

    @Test
    void serverDiscoverShouldNameTheNamespaceAndAdvertiseTools() throws Exception {
        JsonNode result = send(restlet, "server/discover", JSON.createObjectNode(), null)
                .path("result");

        assertTrue(result.path("supportedVersions").toString().contains(VERSION),
                "supportedVersions: " + result);
        assertEquals("untyped-mcp", result.path("_meta")
                .path("io.modelcontextprotocol/serverInfo").path("name").asString());
        assertTrue(result.path("capabilities").has("tools"), "capabilities: " + result);
    }

    @Test
    void toolsListShouldMatchTheDefaultServer() throws Exception {
        assertEquals(tools(standard), tools(restlet));
    }

    @Test
    void toolsCallShouldMatchTheDefaultServerForAFlowTool() throws Exception {
        ObjectNode arguments = JSON.createObjectNode().put("name", "Ada");

        JsonNode result = call(restlet, "hello", arguments);

        assertFalse(result.path("isError").asBoolean(), "tool call failed: " + result);
        assertEquals(call(standard, "hello", arguments), result);
    }

    @Test
    void toolsCallShouldMatchTheDefaultServerForAnInlineTool() throws Exception {
        ObjectNode arguments = JSON.createObjectNode().put("owner", "naftiko");

        assertEquals(call(standard, "echo-owner", arguments), call(restlet, "echo-owner",
                arguments));
    }

    /**
     * Arguments that break the tool's {@code inputSchema} are a tool error the model can act on,
     * as MCP asks since {@code 2025-11-25}: the SDK checks them before the call. The default
     * server answers -32602 instead, a wire change #838 lists.
     */
    @Test
    void toolsCallShouldAnswerAToolErrorWhenArgumentsBreakTheInputSchema() throws Exception {
        ObjectNode arguments = JSON.createObjectNode();
        arguments.putArray("name").add("a").add("b");

        JsonNode result = call(restlet, "hello", arguments);

        assertTrue(result.path("isError").asBoolean(), "expected a tool error: " + result);
        assertTrue(result.path("content").toString().contains("/name"),
                "the error names the input: " + result);
    }

    @Test
    void toolsCallShouldAnswerInvalidRequestForAnUnknownToolSearchMode() throws Exception {
        ObjectNode params = JSON.createObjectNode().put("name", "hello");
        params.putObject("arguments").put("name", "Ada");

        JsonNode error = send(restlet, "?toolSearch=bogus", "tools/call", params, "hello")
                .path("error");

        assertEquals(-32600, error.path("code").asInt(), "error: " + error);
        assertEquals(send(standard, "?toolSearch=bogus", "tools/call", params.deepCopy(),
                "hello").path("error").path("code").asInt(), error.path("code").asInt());
    }

    @Test
    void toolsListShouldMatchTheDefaultServerForATagFilter() throws Exception {
        McpServerAdapter tagged = start(TAGGED, true);
        McpServerAdapter taggedStandard = start(TAGGED, false);
        try {
            JsonNode listed = send(tagged, "?tags=billing", "tools/list",
                    JSON.createObjectNode(), null).path("result").path("tools");

            assertFalse(listed.isEmpty(), "no billing tool listed");
            assertTrue(listed.size() < tools(tagged).size(), "the tag filter must narrow the list");
            assertEquals(send(taggedStandard, "?tags=billing", "tools/list",
                    JSON.createObjectNode(), null).path("result").path("tools"), listed);
        } finally {
            tagged.stop();
            taggedStandard.stop();
        }
    }

    @Test
    void toolsListShouldMatchTheDefaultServerForAToolWithADisplay() throws Exception {
        McpServerAdapter titled = start(TITLED, true);
        McpServerAdapter titledStandard = start(TITLED, false);
        try {
            JsonNode listed = tools(titled);

            assertTrue(listed.toString().contains("\"title\":\"Read Data\""),
                    "the tool's display is its title: " + listed);
            assertEquals(tools(titledStandard), listed);
        } finally {
            titled.stop();
            titledStandard.stop();
        }
    }

    @Test
    void toolsListShouldAnswerInvalidRequestForAnUnknownToolSearchMode() throws Exception {
        JsonNode error = send(restlet, "?toolSearch=bogus", "tools/list",
                JSON.createObjectNode(), null).path("error");

        assertEquals(-32600, error.path("code").asInt(), "error: " + error);
    }

    @Test
    void constructorShouldRefuseACapabilityWithResourcesAndPrompts() throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(
                new File("src/test/resources/mcp/mcp-resources-prompts-capability.yaml"),
                IkanosSpec.class);

        Throwable failure = org.junit.jupiter.api.Assertions.assertThrows(Exception.class,
                () -> build(spec, true));

        String messages = messages(failure);
        assertTrue(messages.contains("resources") && messages.contains("prompts")
                && messages.contains("does not serve yet"), messages);
    }

    private static String messages(Throwable failure) {
        StringBuilder text = new StringBuilder();
        for (Throwable t = failure; t != null; t = t.getCause()) {
            text.append(t.getMessage()).append('\n');
        }
        return text.toString();
    }

    private static JsonNode tools(McpServerAdapter adapter) throws Exception {
        return send(adapter, "tools/list", JSON.createObjectNode(), null).path("result")
                .path("tools");
    }

    /** The result of a call, or its error, without {@code _meta}. */
    private static JsonNode call(McpServerAdapter adapter, String tool, ObjectNode arguments)
            throws Exception {
        ObjectNode params = JSON.createObjectNode().put("name", tool);
        params.set("arguments", arguments.deepCopy());
        JsonNode response = send(adapter, "tools/call", params, tool);
        if (response.has("error")) {
            return response.path("error");
        }
        ObjectNode result = (ObjectNode) response.path("result");
        result.remove("_meta");
        return result;
    }

    private static JsonNode send(McpServerAdapter adapter, String method, ObjectNode params,
            String name) throws Exception {
        return send(adapter, "", method, params, name);
    }

    private static JsonNode send(McpServerAdapter adapter, String query, String method,
            ObjectNode params, String name) throws Exception {
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion", VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities");
        ObjectNode request = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", 1)
                .put("method", method);
        request.set("params", params);
        McpServerSpec spec = adapter.getMcpServerSpec();
        HttpRequest.Builder http = HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:" + spec.getPort() + "/" + query))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", VERSION).header("Mcp-Method", method)
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(request)));
        if (name != null) {
            http.header("Mcp-Name", name);
        }
        HttpResponse<String> response =
                client.send(http.build(), HttpResponse.BodyHandlers.ofString());
        return JSON.readTree(response.body());
    }

    /** A listener that can't bind must not leave Restlet's adapter started, with its executors. */
    @Test
    void startShouldStopTheRestletServerWhenTheListenerCannotStart() throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(new File(CAPABILITY),
                IkanosSpec.class);
        McpServerSpec serverSpec = (McpServerSpec) spec.getCapability().getExposes().getFirst();
        serverSpec.setAddress("127.0.0.1");
        try (ServerSocket taken = new ServerSocket(0, 1,
                java.net.InetAddress.getLoopbackAddress())) {
            serverSpec.setPort(taken.getLocalPort());
            McpServerAdapter adapter = build(spec, true);

            try {
                adapter.start();
                org.junit.jupiter.api.Assertions.fail("start must fail on a bound port");
            } catch (Exception expected) {
                // the listener could not start
            }

            assertFalse(adapter.isRestletServerStarted(),
                    "Restlet's adapter was left started after a failed start");
        }
    }

    private static McpServerAdapter start(boolean onRestlet) throws Exception {
        return start(CAPABILITY, onRestlet);
    }

    private static McpServerAdapter start(String capability, boolean onRestlet)
            throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(new File(capability),
                IkanosSpec.class);
        McpServerSpec serverSpec = (McpServerSpec) spec.getCapability().getExposes().getFirst();
        serverSpec.setPort(freePort());
        serverSpec.setAddress("127.0.0.1");
        McpServerAdapter adapter = build(spec, onRestlet);
        adapter.start();
        return adapter;
    }

    /** The spec's first adapter, built on the Restlet server or the default one. */
    static McpServerAdapter build(IkanosSpec spec, boolean onRestlet) throws Exception {
        // The property is read when the adapter is built, so it is set only around that
        String previous = System.getProperty(McpServerAdapter.SERVER_PROPERTY);
        try {
            if (onRestlet) {
                System.setProperty(McpServerAdapter.SERVER_PROPERTY,
                        McpServerAdapter.RESTLET_SERVER);
            } else {
                System.clearProperty(McpServerAdapter.SERVER_PROPERTY);
            }
            return (McpServerAdapter) new Capability(spec).getServerAdapters().getFirst();
        } finally {
            if (previous == null) {
                System.clearProperty(McpServerAdapter.SERVER_PROPERTY);
            } else {
                System.setProperty(McpServerAdapter.SERVER_PROPERTY, previous);
            }
        }
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
