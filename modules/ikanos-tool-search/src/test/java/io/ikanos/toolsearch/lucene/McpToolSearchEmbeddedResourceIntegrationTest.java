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
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.ProtocolDispatcher;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The resources a tool's {@code content} embeds (#1214), when a guest runs the tool through
 * {@code call-tool} in deferred mode: the same decision as a direct {@code tools/call}. A literal
 * URI answers to its resource's requirement before the call, and a URI the output names when it
 * is read. Real HTTP, on an {@code apikey} adapter with {@code required: false}, whose skill file
 * answers to the adapter's requirement, which a guest does not meet.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class McpToolSearchEmbeddedResourceIntegrationTest {

    private static final String GUIDE = "Guide a customer through the shop.";

    private McpServerAdapter adapter;
    private String baseUrl;

    /** Whether the adapter runs on the Restlet MCP server (#838), for the subclass that says so. */
    protected boolean onRestlet() {
        return false;
    }

    @BeforeAll
    void start() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        baseUrl = "http://127.0.0.1:" + port + "/";
        String yaml = """
                ikanos: "%s"
                info:
                  title: "Tool search embedded resources"
                  description: "call-tool of tools whose content embeds a skill file"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "guide-shop"
                      description: "Guest tools that embed a skill file"
                      authentication:
                        type: "apikey"
                        key: "X-MCP-Key"
                        value: "abc-key-456"
                        required: false
                      toolSearch:
                        mode: "deferred"
                      skills:
                        shop-guide:
                          description: "Guide a customer through the shop."
                      tools:
                        - name: "guide"
                          description: "Embeds the shop guide"
                          hints:
                            readOnly: true
                          authorization:
                            access: "anonymous"
                          outputParameters:
                            - type: "string"
                              value: "ok"
                          content:
                            - resource: "skill://shop-guide/SKILL.md"
                        - name: "guide-from-output"
                          description: "Embeds the file its output names"
                          hints:
                            readOnly: true
                          authorization:
                            access: "anonymous"
                          outputParameters:
                            target:
                              type: "string"
                              value: "skill://shop-guide/SKILL.md"
                          content:
                            - resource: "{{target}}"
                  consumes: []
                """.formatted(VersionHelper.getSchemaVersion(), port);
        adapter = McpTestServer.adapterOf(new Capability(
                IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class)), onRestlet());
        adapter.start();
    }

    @AfterAll
    void stop() throws Exception {
        if (adapter != null) {
            adapter.stop();
        }
    }

    @Test
    void callToolShouldRefuseAGuestALiteralResourceAsADirectCallDoes() throws Exception {
        assertEquals(401, send("guide", JSON.createObjectNode(), null).statusCode());

        HttpResponse<String> response = callThroughCallTool("guide", null);

        assertEquals(401, response.statusCode(), response.body());
        assertFalse(response.body().contains(GUIDE), response.body());
    }

    @Test
    void callToolShouldNotEmbedForAGuestAResourceTheOutputNames() throws Exception {
        for (HttpResponse<String> response : java.util.List.of(
                send("guide-from-output", JSON.createObjectNode(), null),
                callThroughCallTool("guide-from-output", null))) {
            assertEquals(200, response.statusCode(), response.body());
            assertTrue(response.body().contains("may not read resource"), response.body());
            assertFalse(response.body().contains(GUIDE), response.body());
        }
    }

    @Test
    void callToolShouldEmbedTheResourceForACallerWithTheKey() throws Exception {
        for (String tool : java.util.List.of("guide", "guide-from-output")) {
            HttpResponse<String> response = callThroughCallTool(tool, "abc-key-456");

            assertEquals(200, response.statusCode(), response.body());
            assertTrue(response.body().contains(GUIDE), response.body());
        }
    }

    private HttpResponse<String> callThroughCallTool(String tool, String key) throws Exception {
        ObjectNode arguments = JSON.createObjectNode();
        arguments.putArray("calls").addObject().put("name", tool).putObject("arguments");
        return send("call-tool", arguments, key);
    }

    private HttpResponse<String> send(String name, ObjectNode arguments, String key)
            throws Exception {
        ObjectNode body = JSON.createObjectNode();
        body.put("jsonrpc", "2.0");
        body.put("id", 1);
        body.put("method", "tools/call");
        ObjectNode params = body.putObject("params");
        params.put("name", name);
        params.set("arguments", arguments);
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion", ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities");
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl))
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .header("Mcp-Method", "tools/call")
                .header("Mcp-Name", name);
        if (key != null) {
            request.header("X-MCP-Key", key);
        }
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
