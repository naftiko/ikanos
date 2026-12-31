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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.net.ServerSocket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Progressive tool discovery ({@code discovery: search}) and the files extension (experimental) of
 * a consumed MCP adapter, against a stub upstream: one that lists only its search meta-tool, finds
 * its other tools by search, and returns a file as a download target.
 */
public class McpClientSearchFilesIntegrationTest {

    private static final String FILES = "io.modelcontextprotocol/files";
    private static final String LOOKUP = "{\"name\":\"lookup\",\"inputSchema\":{\"type\":\"object\","
            + "\"properties\":{\"id\":{\"type\":\"string\"}},\"required\":[\"id\"]},"
            + "\"outputSchema\":{\"type\":\"object\",\"properties\":{\"ok\":{\"type\":"
            + "\"boolean\"}},\"required\":[\"ok\"]}}";
    private static final String EXPORT_URL = "https://store.example.com/exports/q3.csv";

    private final ObjectMapper json = IkanosMappers.json();
    /** The queries of every search the upstream received. */
    private final List<String> searches = new CopyOnWriteArrayList<>();
    /** The names of every tool the upstream listed and was called with. */
    private final List<String> lists = new CopyOnWriteArrayList<>();
    /** The client capabilities of every {@code tools/call} of a declared tool. */
    private final List<JsonNode> declared = new CopyOnWriteArrayList<>();
    /** The upstream's search meta-tool. */
    private volatile String searchTool = "search-tools";
    /** Whether {@code tools/list} lists only the search meta-tool. */
    private volatile boolean searchOnly;
    /** Whether the search answers as FastMCP's does, under {@code result}. */
    private volatile boolean fastMcp;
    /** Whether a call of the lookup tool is refused with {@code HeaderMismatch}. */
    private volatile boolean mismatch;
    /** The calls of the lookup tool the upstream received. */
    private final List<String> lookups = new CopyOnWriteArrayList<>();
    /** What the lookup tool returns as {@code structuredContent}. */
    private volatile String lookupResult = "{\"ok\":true}";
    /** The download targets of the export tool's result. */
    private volatile String exportTargets = "[{\"url\":\"" + EXPORT_URL + "\",\"size\":2048,"
            + "\"mimeType\":\"text/csv\",\"name\":\"q3.csv\",\"credentials\":\"omit\"}]";

    private Component upstream;
    private int upstreamPort;
    private Capability consumer;

    @BeforeEach
    void startUpstream() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            upstreamPort = socket.getLocalPort();
        }
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, upstreamPort);
        upstream.getDefaultHost().attachDefault(new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                try {
                    JsonNode call = json.readTree(request.getEntity().getText());
                    ObjectNode reply = json.createObjectNode();
                    reply.put("jsonrpc", "2.0");
                    reply.set("id", call.get("id"));
                    if (mismatch && "lookup".equals(call.path("params").path("name").asString())) {
                        lookups.add("refused");
                        reply.set("error", json.readTree("{\"code\":-32020,"
                                + "\"message\":\"Header mismatch\"}"));
                    } else {
                        reply.set("result", json.readTree(answer(
                                call.path("method").asString(), call.path("params"))));
                    }
                    response.setStatus(Status.SUCCESS_OK);
                    response.setEntity(reply.toString(), MediaType.APPLICATION_JSON);
                } catch (Exception e) {
                    response.setStatus(Status.SERVER_ERROR_INTERNAL);
                }
            }
        });
        upstream.start();
    }

    private String answer(String method, JsonNode params) {
        String ttl = ",\"resultType\":\"complete\",\"ttlMs\":0,\"cacheScope\":\"private\"}";
        switch (method) {
            case "server/discover":
                return "{\"supportedVersions\":[\"2026-07-28\"],\"capabilities\":{\"tools\":{}},"
                        + "\"serverInfo\":{\"name\":\"catalog\",\"version\":\"1\"}" + ttl;
            case "tools/list":
                lists.add("tools/list");
                // With search, only the search meta-tool and a pinned tool (listed, never
                // searched): the catalog is found by search
                return "{\"tools\":[{\"name\":\"" + searchTool + "\",\"inputSchema\":"
                        + "{\"type\":\"object\",\"properties\":{\"query\":{\"type\":"
                        + "\"string\"}}}},{\"name\":\"pinned\",\"inputSchema\":{\"type\":"
                        + "\"object\"}}" + (searchOnly ? "" : "," + LOOKUP + ",{\"name\":"
                        + "\"export\",\"inputSchema\":{\"type\":\"object\"}}") + "]" + ttl;
            default:
                break;
        }
        String name = params.path("name").asString();
        if (name.equals(searchTool)) {
            String query = params.path("arguments").path("query").asString();
            searches.add(query);
            String found = query.equals("lookup") ? "[" + LOOKUP + "]"
                    : query.equals("export") ? "[{\"name\":\"export\",\"inputSchema\":"
                            + "{\"type\":\"object\"}}]"
                    : "[]";
            String structured = fastMcp ? "{\"result\":" + found + "}"
                    : "{\"tools\":" + found + "}";
            return "{\"content\":[{\"type\":\"text\",\"text\":\"found\"}],\"structuredContent\":"
                    + structured + ",\"resultType\":\"complete\"}";
        }
        declared.add(params.path("_meta").path("io.modelcontextprotocol/clientCapabilities"));
        if (name.equals("lookup")) {
            lookups.add("answered");
        }
        if (name.equals("export")) {
            return "{\"content\":[{\"type\":\"text\",\"text\":\"The export is ready.\"}],"
                    + "\"structuredContent\":{\"rows\":42},\"_meta\":{\"" + FILES
                    + "\":{\"downloads\":" + exportTargets + "}},\"resultType\":\"complete\"}";
        }
        return "{\"content\":[{\"type\":\"text\",\"text\":\"done\"}],\"structuredContent\":"
                + lookupResult + ",\"resultType\":\"complete\"}";
    }

    @AfterEach
    void stopAll() throws Exception {
        if (consumer != null) {
            consumer.stop();
        }
        upstream.stop();
    }

    /**
     * @param discovery the consumed adapter's {@code discovery}
     * @param files its {@code files} line, or empty
     * @param tools the tools it declares (each a YAML line under {@code tools})
     */
    private McpServerAdapter start(String discovery, String files, String tools)
            throws Exception {
        String yaml = """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: mcp
                      namespace: catalog
                      endpoint: http://localhost:%d/
                      discovery: %s
                %s
                      tools:
                %s
                  exposes:
                    - type: mcp
                      transport: http
                      address: localhost
                      port: 0
                      namespace: front
                      files: {}
                      tools:
                        lookup:
                          description: Look one item up
                          inputParameters:
                            id: { type: string, description: The item, required: true }
                          call: catalog.lookup
                          with:
                            id: "{{id}}"
                        export:
                          description: Export Q3
                          call: catalog.export
                          outputParameters:
                            - type: object
                              mapping: "$"
                              properties:
                                url: { type: string, mapping: "$.url" }
                                size: { type: number, mapping: "$.size" }
                          download:
                            url: url
                            size: size
                """.formatted(VersionHelper.getSchemaVersion(), upstreamPort, discovery, files,
                tools);
        consumer = new Capability(IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class));
        consumer.start();
        for (ServerAdapter adapter : consumer.getServerAdapters()) {
            if (adapter instanceof McpServerAdapter mcp) {
                return mcp;
            }
        }
        throw new IllegalStateException("No MCP adapter");
    }

    /** The two tools the consumed adapter declares. */
    private static final String TOOLS =
            "        lookup:\n          description: Looks one item up\n"
                    + "          inputParameters:\n            id: { type: string }\n"
                    + "        export:\n          description: Exports a quarter";

    private JsonNode call(McpServerAdapter adapter, String tool, String arguments,
            boolean download) throws Exception {
        ObjectNode params = json.createObjectNode();
        params.put("name", tool);
        params.set("arguments", json.readTree(arguments));
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        ObjectNode capabilities = meta.putObject("io.modelcontextprotocol/clientCapabilities");
        if (download) {
            capabilities.putObject("extensions").putObject(FILES).putObject("download");
        }
        ObjectNode request = json.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", "tools/call");
        request.set("params", params);
        return new ProtocolDispatcher(adapter).dispatch(request).responseBody().path("result");
    }

    @Test
    void searchDiscoveryShouldFindADeclaredToolTheUpstreamDoesNotList() throws Exception {
        searchOnly = true;
        McpServerAdapter adapter = start("search", "", TOOLS);

        assertEquals(List.of("lookup", "export"), searches,
                "One search per declared tool, by its name");
        JsonNode result = call(adapter, "lookup", "{\"id\":\"a1\"}", false);

        assertFalse(result.path("isError").asBoolean(false), result.toString());
        assertTrue(result.path("content").path(0).path("text").asString().contains("\"ok\":true"),
                result.toString());
    }

    @Test
    void searchDiscoveryShouldFindAPinnedToolInTheListingWhenTheSearchLeavesItOut()
            throws Exception {
        searchOnly = true;
        start("search", "", TOOLS + "\n        pinned:\n          description: Always listed");

        assertEquals(List.of("lookup", "export", "pinned"), searches);
        assertFalse(lists.isEmpty(), "A listing, for the tool the search left out");
    }

    @Test
    void searchDiscoveryShouldCallASearchedToolAgainAfterTheUpstreamRefusedOneCall()
            throws Exception {
        searchOnly = true;
        McpServerAdapter adapter = start("search", "", TOOLS);
        mismatch = true;

        JsonNode refused = call(adapter, "lookup", "{\"id\":\"a1\"}", false);
        mismatch = false;
        JsonNode next = call(adapter, "lookup", "{\"id\":\"a1\"}", false);

        assertTrue(refused.path("isError").asBoolean(false), refused.toString());
        assertTrue(lookups.contains("refused"), lookups.toString());
        // The SDK's own retry lists the tools again, which do not list it: the searched
        // definition stays, and the next call goes through once the upstream takes it
        assertFalse(next.path("isError").asBoolean(false), next.toString());
        assertEquals("answered", lookups.getLast(), lookups.toString());
    }

    @Test
    void searchDiscoveryShouldSearchAgainAfterTheUpstreamRefusedASearchedToolForItsHeaders()
            throws Exception {
        searchOnly = true;
        McpServerAdapter adapter = start("search", "", TOOLS);
        assertEquals(List.of("lookup", "export"), searches);
        mismatch = true;

        call(adapter, "lookup", "{\"id\":\"a1\"}", false);

        // A searched definition has no expiry and no listen stream tells of a change here: the
        // refusal starts a new search in the background, which finds the tool's definition again
        long deadline = System.currentTimeMillis() + 10_000;
        while (searches.size() < 4 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertEquals(List.of("lookup", "export", "lookup", "export"), searches);
    }

    @Test
    void searchDiscoveryShouldFailTheStartWhenTheSearchDoesNotFindADeclaredTool() {
        Exception error = assertThrows(Exception.class, () -> start("search", "",
                TOOLS + "\n        ghost:\n          description: Not in the catalog"));

        assertTrue(String.valueOf(error.getMessage()).contains(
                "tool 'ghost' not found by the upstream's search (search-tools)"),
                error.getMessage());
    }

    @Test
    void searchDiscoveryShouldCallTheSearchToolItNamesAndReadAFastMcpAnswer() throws Exception {
        searchTool = "search_tools";
        fastMcp = true;
        searchOnly = true;
        McpServerAdapter adapter = start("{ mode: search, searchTool: search_tools }", "",
                TOOLS);

        JsonNode result = call(adapter, "lookup", "{\"id\":\"a1\"}", false);

        assertEquals(List.of("lookup", "export"), searches);
        assertTrue(result.path("content").path(0).path("text").asString().contains("\"ok\":true"),
                result.toString());
    }

    @Test
    void searchDiscoveryShouldValidateResultsAgainstTheOutputSchemaTheSearchGave()
            throws Exception {
        lookupResult = "{\"ok\":\"yes\"}";
        searchOnly = true;
        McpServerAdapter adapter = start("search", "", TOOLS);

        JsonNode result = call(adapter, "lookup", "{\"id\":\"a1\"}", false);

        assertTrue(result.path("isError").asBoolean(false),
                "The structuredContent violates the searched outputSchema: " + result);
    }

    @Test
    void filesShouldDeclareTheExtensionWithDownloadOnEachCall() throws Exception {
        McpServerAdapter adapter = start("off", "      files: {}", TOOLS);

        call(adapter, "export", "{}", false);

        JsonNode extension = declared.get(0).path("extensions").path(FILES);
        assertTrue(extension.has("download"), declared.toString());
        assertFalse(extension.has("upload"), "Ikanos sends files inline only: " + declared);
    }

    @Test
    void withoutFilesNothingOfTheExtensionShouldBeDeclared() throws Exception {
        McpServerAdapter adapter = start("off", "", TOOLS);

        call(adapter, "export", "{}", false);

        assertFalse(declared.get(0).path("extensions").has(FILES), declared.toString());
    }

    @Test
    void anUpstreamDownloadTargetShouldBeHandedToACallerThatAcceptsDownloads()
            throws Exception {
        McpServerAdapter adapter = start("off", "      files: {}", TOOLS);

        JsonNode result = call(adapter, "export", "{}", true);

        JsonNode target = result.path("_meta").path(FILES).path("downloads").path(0);
        assertEquals(EXPORT_URL, target.path("url").asString(), result.toString());
        assertEquals(2048, target.path("size").asInt(), result.toString());
    }

    @Test
    void aDownloadTargetThatNeedsTheUpstreamsCredentialShouldFailTheCall() throws Exception {
        exportTargets = "[{\"path\":\"/files/abc\",\"size\":2048,\"mimeType\":\"text/csv\","
                + "\"credentials\":\"include\"}]";
        McpServerAdapter adapter = start("off", "      files: {}", TOOLS);

        JsonNode result = call(adapter, "export", "{}", true);

        assertTrue(result.path("isError").asBoolean(false), result.toString());
        assertFalse(result.toString().contains("/files/abc"), result.toString());
    }
}
