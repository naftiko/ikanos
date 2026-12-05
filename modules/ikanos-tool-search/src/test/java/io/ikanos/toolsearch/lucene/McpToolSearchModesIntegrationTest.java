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
package io.ikanos.toolsearch.lucene;

import static io.ikanos.toolsearch.lucene.McpTestServer.JSON;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.exposes.mcp.McpToolSearchSpec;
import io.ikanos.spec.util.IkanosMappers;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Deferred and listed modes of tool search over real HTTP, on the 40-tool operations catalog. The
 * module is on the classpath, so {@code ?toolSearch=deferred} lists the two meta-tools and the
 * pinned tools, and the meta-tools search the others and call them.
 */
class McpToolSearchModesIntegrationTest {

    private static final String CATALOG = McpToolSearchIntegrationTest.CATALOG;
    private static final String DEFERRED = "toolSearch=deferred";

    private static McpTestServer server;

    @BeforeAll
    static void startServer() throws Exception {
        server = McpTestServer.start(CATALOG);
    }

    @AfterAll
    static void stopServer() throws Exception {
        server.close();
    }

    private static List<String> names(JsonNode tools) {
        List<String> names = new ArrayList<>();
        tools.forEach(tool -> names.add(tool.path("name").asString()));
        return names;
    }

    /** The tools a request lists. */
    private static JsonNode list(String query) throws Exception {
        return McpTestServer.tools(server.listTools(query));
    }

    /** The result of a call, or its error, without {@code _meta}. */
    private static JsonNode call(String query, String tool, ObjectNode arguments)
            throws Exception {
        JsonNode response = server.callToolResponse(query, tool, arguments);
        if (response.has("error")) {
            return response.path("error");
        }
        ObjectNode result = (ObjectNode) response.path("result");
        result.remove("_meta");
        return result;
    }

    private static ObjectNode query(String text) {
        return JSON.createObjectNode().put("query", text);
    }

    private static ObjectNode batch(String... names) {
        ObjectNode arguments = JSON.createObjectNode();
        var list = arguments.putArray("calls");
        for (String name : names) {
            list.addObject().put("name", name).putObject("arguments");
        }
        return arguments;
    }

    @Test
    void deferredListShouldHoldTheMetaToolsThenThePinnedTools() throws Exception {
        assertEquals(List.of("search-tools", "call-tool", "delete-namespace", "cancel-subscription",
                "rotate-api-key"), names(list(DEFERRED)));
    }

    @Test
    void deferredListShouldApplyTheTagFilterToPinnedToolsOnly() throws Exception {
        assertEquals(List.of("search-tools", "call-tool", "delete-namespace"),
                names(list(DEFERRED + "&tags=kubernetes")));
    }

    @Test
    void listedListShouldHoldEveryToolButNotTheMetaTools() throws Exception {
        for (String query : new String[] {null, "toolSearch=listed", "tags=incidents"}) {
            assertFalse(names(list(query)).contains("search-tools"), String.valueOf(query));
        }
        assertEquals(40, list(null).size());
    }

    @Test
    void searchToolsShouldReportBadArgumentsAsToolErrors() throws Exception {
        ObjectNode nonStringTags = query("list");
        nonStringTags.putArray("tags").addObject();

        JsonNode result = call(DEFERRED, "search-tools", nonStringTags);
        JsonNode missing = call(DEFERRED, "search-tools", JSON.createObjectNode());

        assertTrue(result.path("isError").asBoolean(), result.toString());
        assertTrue(missing.path("isError").asBoolean(), missing.toString());
    }

    @Test
    void callToolShouldRunTheNamedTools() throws Exception {
        JsonNode result = call(DEFERRED, "call-tool",
                batch("get-status-page", "launch-rocket", "get-status-page"));

        assertFalse(result.path("isError").asBoolean(), result.toString());
        assertEquals(3, result.path("structuredContent").path("results").size());
    }

    @Test
    void anUnlistedToolShouldStillBeCalledByNameInDeferredMode() throws Exception {
        JsonNode result = call(DEFERRED, "get-status-page", JSON.createObjectNode());

        assertFalse(result.path("isError").asBoolean(), result.toString());
    }

    @Test
    void theMetaToolsShouldBeUnknownInListedMode() throws Exception {
        // each with the arguments it takes: the SDK checks a registered tool's arguments first
        JsonNode search = call(null, "search-tools", query("deployment"));
        JsonNode call = call(null, "call-tool", batch("get-status-page"));

        assertEquals(-32602, search.path("code").asInt(), search.toString());
        assertEquals(-32602, call.path("code").asInt(), call.toString());
    }

    @Test
    void aCapabilityDeclaringDeferredModeShouldBeDeferredWithoutTheParameter() throws Exception {
        for (String query : new String[] {null, "toolSearch=listed"}) {
            IkanosSpec spec = IkanosMappers.lenientYaml()
                    .readValue(new File(CATALOG), IkanosSpec.class);
            McpToolSearchSpec toolSearch = new McpToolSearchSpec();
            toolSearch.setMode("deferred");
            ((McpServerSpec) spec.getCapability().getExposes().getFirst())
                    .setToolSearch(toolSearch);
            JsonNode tools;
            try (McpTestServer declared = McpTestServer.start(spec)) {
                tools = McpTestServer.tools(declared.listTools(query));
            }

            if (query == null) {
                assertEquals("search-tools", tools.get(0).path("name").asString());
            } else {
                assertEquals(40, tools.size());
            }
        }
    }

    @Test
    void aToolNamedLikeAMetaToolShouldKeepItsNameWithoutDeferredSearch() throws Exception {
        // the catalog warns and stays listed: the capability's tool is its own
        String yaml = Files.readString(Path.of(CATALOG)).replace("      get-incident:\n",
                "      search-tools:\n");
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);
        JsonNode tools;
        JsonNode called;
        try (McpTestServer clash = McpTestServer.start(spec)) {
            tools = McpTestServer.tools(clash.listTools("toolSearch=deferred"));
            called = clash.callToolResponse(null, "search-tools",
                    JSON.createObjectNode().put("incident-id", "INC-1"));
        }

        assertEquals(40, tools.size());
        assertTrue(names(tools).contains("search-tools"), names(tools).toString());
        assertFalse(names(tools).contains("call-tool"), names(tools).toString());
        // the capability's own tool ran: its call to the upstream failed, as a tool error that
        // carries no schema rejection (which would be the meta-tool's definition)
        assertFalse(called.has("error"), called.toString());
        assertTrue(called.path("result").path("isError").asBoolean(), called.toString());
        assertFalse(called.toString().contains("Invalid arguments"), called.toString());
    }

    @Test
    void anUnknownToolSearchValueShouldBeRefused() throws Exception {
        JsonNode error = JSON.readTree(server.listTools("toolSearch=lazy").body()).path("error");

        assertEquals(-32600, error.path("code").asInt(), error.toString());
    }

    /**
     * The stdio variant with {@code mode: deferred} (design {@code mcp-tool-search.md} §11.2): on
     * stdio there is no URL, so the adapter's mode applies; {@code tools/list} gives the
     * meta-tools then the pinned tools, and {@code search-tools} and a {@code call-tool} batch
     * answer.
     */
    @Test
    void deferredModeShouldBeServedOverStdio() throws Exception {
        java.util.Map<Integer, JsonNode> answers = overStdio(
                stdioRequest(1, "tools/list", JSON.createObjectNode()),
                stdioRequest(2, "tools/call", JSON.createObjectNode().put("name", "search-tools")
                        .set("arguments", query("deployment"))),
                stdioRequest(3, "tools/call", JSON.createObjectNode().put("name", "call-tool")
                        .set("arguments", batch("get-status-page", "get-status-page"))));

        assertEquals(List.of("search-tools", "call-tool", "delete-namespace", "cancel-subscription",
                "rotate-api-key"), names(answers.get(1).path("tools")));
        assertFalse(answers.get(2).path("isError").asBoolean(), answers.get(2).toString());
        assertEquals(2, answers.get(3).path("structuredContent").path("results").size(),
                answers.get(3).toString());
    }

    /** A request of a client that declares no capability, as one stdio line. */
    private static ObjectNode stdioRequest(int id, String method, ObjectNode params) {
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion", "2026-07-28");
        meta.putObject("io.modelcontextprotocol/clientCapabilities");
        ObjectNode request = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", id)
                .put("method", method);
        request.set("params", params);
        return request;
    }

    /**
     * The results by request ID, without {@code _meta}, of requests piped to the catalog served
     * over stdio in deferred mode, read once the input has ended and every request is answered.
     */
    private static java.util.Map<Integer, JsonNode> overStdio(ObjectNode... requests)
            throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(
                new File(McpToolSearchIntegrationTest.CATALOG), IkanosSpec.class);
        McpServerSpec serverSpec = (McpServerSpec) spec.getCapability().getExposes().getFirst();
        serverSpec.setTransport("stdio");
        McpToolSearchSpec toolSearch = new McpToolSearchSpec();
        toolSearch.setMode("deferred");
        serverSpec.setToolSearch(toolSearch);
        StringBuilder input = new StringBuilder();
        for (ObjectNode request : requests) {
            input.append(JSON.writeValueAsString(request)).append('\n');
        }
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        io.ikanos.engine.exposes.mcp.McpServerAdapter adapter =
                McpTestServer.adapterOf(new io.ikanos.Capability(spec));
        adapter.useStdioStreams(new java.io.ByteArrayInputStream(
                input.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)), output);
        adapter.start();
        try {
            adapter.stdioEnded().get(30, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            adapter.stop();
        }
        java.util.Map<Integer, JsonNode> results = new java.util.HashMap<>();
        for (String line : output.toString(java.nio.charset.StandardCharsets.UTF_8).split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            JsonNode response = JSON.readTree(line);
            JsonNode result = response.has("error") ? response.path("error")
                    : response.path("result");
            if (result instanceof ObjectNode object) {
                object.remove("_meta");
            }
            results.put(response.path("id").asInt(), result);
        }
        return results;
    }
}
