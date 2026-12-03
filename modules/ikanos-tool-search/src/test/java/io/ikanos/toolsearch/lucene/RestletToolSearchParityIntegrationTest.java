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
 * Deferred tool search on the Restlet MCP server (#838) against the default one: the same catalog
 * on both, the same requests, and the results must match. The module is on the classpath, so
 * {@code ?toolSearch=deferred} lists the two meta-tools and the pinned tools, and the meta-tools
 * search the others and call them.
 */
@SuppressWarnings("unchecked")
class RestletToolSearchParityIntegrationTest {

    private static final String CATALOG = McpToolSearchIntegrationTest.CATALOG;
    private static final String DEFERRED = "toolSearch=deferred";

    private static McpTestServer restlet;
    private static McpTestServer standard;

    @BeforeAll
    static void startServers() throws Exception {
        restlet = McpTestServer.start(CATALOG, true);
        standard = McpTestServer.start(CATALOG, false);
    }

    @AfterAll
    static void stopServers() throws Exception {
        try {
            restlet.close();
        } finally {
            standard.close();
        }
    }

    private static List<String> names(JsonNode tools) {
        List<String> names = new ArrayList<>();
        tools.forEach(tool -> names.add(tool.path("name").asString()));
        return names;
    }

    /** The tools a request lists, on each server. */
    private static JsonNode[] lists(String query) throws Exception {
        return new JsonNode[] {McpTestServer.tools(restlet.listTools(query)),
                McpTestServer.tools(standard.listTools(query))};
    }

    /** The result of a call on each server, or its error, without {@code _meta}. */
    private static JsonNode[] calls(String query, String tool, ObjectNode arguments)
            throws Exception {
        JsonNode[] results = new JsonNode[2];
        McpTestServer[] both = {restlet, standard};
        for (int i = 0; i < 2; i++) {
            JsonNode response = both[i].callToolResponse(query, tool, arguments.deepCopy());
            if (response.has("error")) {
                results[i] = response.path("error");
                continue;
            }
            ObjectNode result = (ObjectNode) response.path("result");
            result.remove("_meta");
            results[i] = result;
        }
        return results;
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
    void deferredListShouldHoldTheMetaToolsThenThePinnedToolsLikeTheDefaultServer()
            throws Exception {
        JsonNode[] lists = lists(DEFERRED);

        assertEquals(List.of("search-tools", "call-tool", "delete-namespace", "cancel-subscription",
                "rotate-api-key"), names(lists[0]));
        assertEquals(lists[1], lists[0]);
    }

    @Test
    void deferredListShouldApplyTheTagFilterToPinnedToolsOnly() throws Exception {
        JsonNode[] lists = lists(DEFERRED + "&tags=kubernetes");

        assertEquals(List.of("search-tools", "call-tool", "delete-namespace"), names(lists[0]));
        assertEquals(lists[1], lists[0]);
    }

    @Test
    void listedListShouldHoldEveryToolButNotTheMetaTools() throws Exception {
        for (String query : new String[] {null, "toolSearch=listed", "tags=incidents"}) {
            JsonNode[] lists = lists(query);

            assertFalse(names(lists[0]).contains("search-tools"), String.valueOf(query));
            assertEquals(lists[1], lists[0], String.valueOf(query));
        }
        assertEquals(40, lists(null)[0].size());
    }

    @Test
    void searchToolsShouldFindTheSameTools() throws Exception {
        ObjectNode tagged = query("list");
        tagged.putArray("tags").add("billing");
        ObjectNode limited = query("incident").put("limit", 2);

        for (JsonNode[] results : List.of(
                calls(DEFERRED, "search-tools", query("deployment")),
                calls(DEFERRED, "search-tools", tagged),
                calls(DEFERRED, "search-tools", limited),
                calls(DEFERRED + "&tags=incidents", "search-tools", query("list")),
                calls(DEFERRED, "search-tools", query("delete a kubernetes namespace")))) {
            assertFalse(results[0].path("isError").asBoolean(), results[0].toString());
            assertEquals(results[1], results[0]);
        }
    }

    @Test
    void searchToolsShouldReportBadArgumentsLikeTheDefaultServer() throws Exception {
        ObjectNode nonStringTags = query("list");
        nonStringTags.putArray("tags").addObject();

        JsonNode[] results = calls(DEFERRED, "search-tools", nonStringTags);

        // a tool error on both, Restlet's SDK wording a schema violation its own way
        assertTrue(results[0].path("isError").asBoolean(), results[0].toString());
        assertTrue(results[1].path("isError").asBoolean(), results[1].toString());
        JsonNode[] missing = calls(DEFERRED, "search-tools", JSON.createObjectNode());
        assertTrue(missing[0].path("isError").asBoolean(), missing[0].toString());
        assertTrue(missing[1].path("isError").asBoolean(), missing[1].toString());
    }

    @Test
    void callToolShouldRunTheNamedToolsLikeTheDefaultServer() throws Exception {
        JsonNode[] results = calls(DEFERRED, "call-tool",
                batch("get-status-page", "launch-rocket", "get-status-page"));

        assertFalse(results[0].path("isError").asBoolean(), results[0].toString());
        assertEquals(3, results[0].path("structuredContent").path("results").size());
        assertEquals(results[1], results[0]);
    }

    @Test
    void anUnlistedToolShouldStillBeCalledByNameInDeferredMode() throws Exception {
        JsonNode[] results = calls(DEFERRED, "get-status-page", JSON.createObjectNode());

        assertFalse(results[0].path("isError").asBoolean(), results[0].toString());
        assertEquals(results[1], results[0]);
    }

    @Test
    void theMetaToolsShouldBeUnknownInListedMode() throws Exception {
        // each with the arguments it takes: the SDK checks a registered tool's arguments first
        JsonNode[] search = calls(null, "search-tools", query("deployment"));
        JsonNode[] call = calls(null, "call-tool", batch("get-status-page"));

        assertEquals(-32602, search[0].path("code").asInt(), search[0].toString());
        assertEquals(search[1], search[0]);
        assertEquals(-32602, call[0].path("code").asInt(), call[0].toString());
        assertEquals(call[1], call[0]);
    }

    /**
     * The stdio variant with {@code mode: deferred} (design {@code mcp-tool-search.md} §11.2): on
     * stdio there is no URL, so the adapter's mode applies; {@code tools/list} gives the
     * meta-tools then the pinned tools, and {@code search-tools} and a {@code call-tool} batch
     * answer as on the default server.
     */
    @Test
    void deferredModeShouldBeServedOverStdioLikeTheDefaultServer() throws Exception {
        ObjectNode[] requests = {
            stdioRequest(1, "tools/list", JSON.createObjectNode()),
            stdioRequest(2, "tools/call", JSON.createObjectNode().put("name", "search-tools")
                    .set("arguments", query("deployment"))),
            stdioRequest(3, "tools/call", JSON.createObjectNode().put("name", "call-tool")
                    .set("arguments", batch("get-status-page", "get-status-page")))};
        java.util.Map<Integer, JsonNode>[] answers = new java.util.Map[2];
        boolean[] kinds = {true, false};
        for (int i = 0; i < 2; i++) {
            answers[i] = overStdio(kinds[i], requests);
        }

        assertEquals(List.of("search-tools", "call-tool", "delete-namespace", "cancel-subscription",
                "rotate-api-key"), names(answers[0].get(1).path("tools")));
        assertFalse(answers[0].get(2).path("isError").asBoolean(), answers[0].get(2).toString());
        assertEquals(2, answers[0].get(3).path("structuredContent").path("results").size(),
                answers[0].get(3).toString());
        for (int id = 1; id <= 3; id++) {
            assertEquals(answers[1].get(id), answers[0].get(id), "request " + id);
        }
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
    private static java.util.Map<Integer, JsonNode> overStdio(boolean onRestlet,
            ObjectNode... requests) throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(new File(CATALOG),
                IkanosSpec.class);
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
                McpTestServer.adapterOf(new io.ikanos.Capability(spec), onRestlet);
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

    @Test
    void aCapabilityDeclaringDeferredModeShouldBeDeferredWithoutTheParameter() throws Exception {
        for (String query : new String[] {null, "toolSearch=listed"}) {
            JsonNode[] lists = new JsonNode[2];
            boolean[] kinds = {true, false};
            for (int i = 0; i < 2; i++) {
                IkanosSpec spec = IkanosMappers.lenientYaml()
                        .readValue(new File(CATALOG), IkanosSpec.class);
                McpToolSearchSpec toolSearch = new McpToolSearchSpec();
                toolSearch.setMode("deferred");
                ((McpServerSpec) spec.getCapability().getExposes().getFirst())
                        .setToolSearch(toolSearch);
                try (McpTestServer server = McpTestServer.start(spec, kinds[i])) {
                    lists[i] = McpTestServer.tools(server.listTools(query));
                }
            }

            assertEquals(lists[1], lists[0], String.valueOf(query));
            if (query == null) {
                assertEquals("search-tools", lists[0].get(0).path("name").asString());
            } else {
                assertEquals(40, lists[0].size());
            }
        }
    }

    @Test
    void aToolNamedLikeAMetaToolShouldKeepItsNameWithoutDeferredSearch() throws Exception {
        JsonNode[] lists = new JsonNode[2];
        JsonNode[] called = new JsonNode[2];
        boolean[] kinds = {true, false};
        for (int i = 0; i < 2; i++) {
            // the catalog warns and stays listed: the capability's tool is its own
            String yaml = Files.readString(Path.of(CATALOG)).replace("      get-incident:\n",
                    "      search-tools:\n");
            IkanosSpec spec = IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);
            try (McpTestServer server = McpTestServer.start(spec, kinds[i])) {
                lists[i] = McpTestServer.tools(server.listTools("toolSearch=deferred"));
                called[i] = server.callToolResponse(null, "search-tools",
                        JSON.createObjectNode().put("incident-id", "INC-1"));
            }
        }

        assertEquals(40, lists[0].size());
        assertTrue(names(lists[0]).contains("search-tools"), names(lists[0]).toString());
        assertFalse(names(lists[0]).contains("call-tool"), names(lists[0]).toString());
        assertEquals(lists[1], lists[0]);
        // the capability's own tool ran on both: its call to the upstream failed, as a tool error
        // that carries no schema rejection (which would be the meta-tool's definition) and
        // differs only by a random reference
        for (JsonNode response : called) {
            assertFalse(response.has("error"), response.toString());
            assertTrue(response.path("result").path("isError").asBoolean(), response.toString());
            assertFalse(response.toString().contains("Invalid arguments"), response.toString());
        }
        assertEquals(masked(called[1]), masked(called[0]));
    }

    /** A response without its {@code _meta} and the random reference of a tool error. */
    private static String masked(JsonNode response) {
        ObjectNode copy = (ObjectNode) response.deepCopy();
        ((ObjectNode) copy.path("result")).remove("_meta");
        return copy.toString().replaceAll("\\(reference: [0-9a-f-]+\\)", "(reference)");
    }

    @Test
    void anUnknownToolSearchValueShouldBeRefusedOnBothServers() throws Exception {
        JsonNode onRestlet = JSON.readTree(restlet.listTools("toolSearch=lazy").body())
                .path("error");
        JsonNode onDefault = JSON.readTree(standard.listTools("toolSearch=lazy").body())
                .path("error");

        assertEquals(-32600, onRestlet.path("code").asInt(), onRestlet.toString());
        assertEquals(onDefault, onRestlet);
    }
}
