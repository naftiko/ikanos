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
package io.ikanos.engine.consumes.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.representation.StringRepresentation;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.memory.MemoryStoreProvider;
import io.ikanos.engine.LogCapture;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.execution.DurableScope;
import io.ikanos.engine.execution.JsonPayloadCodec;
import io.ikanos.engine.execution.StepOutcomes;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.utils.TestUtils;

/**
 * A consumed MCP server that speaks only the legacy revision (2025-11-25), with sessions: it
 * answers {@code server/discover} with a {@code 4xx} and opens a session on {@code initialize}.
 * {@code protocolVersion: auto} falls back to it, keeps its session, and reaches its tools,
 * resources and prompts through Restlet's era-neutral methods; what only 2026-07-28 has is
 * refused, naming the revision.
 */
class McpLegacyUpstreamIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final ObjectMapper YAML = IkanosMappers.yaml();
    private static final String SESSION = "legacy-session-1";

    /** Each request: its method, its {@code Mcp-Session-Id} and its {@code Authorization}. */
    private final List<String> seen = new CopyOnWriteArrayList<>();

    /** Each {@code tools/call}: its {@code invoice-id} and its {@code Authorization}. */
    private final List<String> callCredentials = new CopyOnWriteArrayList<>();

    /** The revision the server answers {@code initialize} with. */
    private static volatile String revision = "2025-11-25";

    /** Whether the legacy server declares the resources capability. */
    private static volatile boolean resources = true;

    private Component upstream;
    private int port;
    private McpClientAdapter adapter;

    @BeforeEach
    void startUpstream() throws Exception {
        port = TestUtils.freePorts(1)[0];
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, port);
        upstream.getDefaultHost().attachDefault(new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                try {
                    if (!Method.POST.equals(request.getMethod())) {
                        response.setStatus(Method.DELETE.equals(request.getMethod())
                                ? Status.SUCCESS_OK : Status.CLIENT_ERROR_METHOD_NOT_ALLOWED);
                        return;
                    }
                    JsonNode rpc = JSON.readTree(request.getEntity().getText());
                    String method = rpc.path("method").asString();
                    seen.add(method + " "
                            + request.getHeaders().getFirstValue("Mcp-Session-Id", true) + " "
                            + request.getHeaders().getFirstValue("Authorization", true));
                    if ("tools/call".equals(method)) {
                        callCredentials.add(rpc.path("params").path("arguments")
                                .path("invoice-id").asString() + " "
                                + request.getHeaders().getFirstValue("Authorization", true));
                    }
                    answer(method, rpc, response);
                } catch (Exception e) {
                    response.setStatus(Status.SERVER_ERROR_INTERNAL, e);
                }
            }
        });
        upstream.start();
    }

    /** How the legacy server answers one request. */
    private static void answer(String method, JsonNode rpc, Response response) {
        if ("server/discover".equals(method)) {
            // A legacy server knows no such method, and says so without a JSON-RPC response
            response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST);
            return;
        }
        if (method.startsWith("notifications/")) {
            response.setStatus(Status.SUCCESS_ACCEPTED);
            return;
        }
        String body = switch (method) {
            case "initialize" -> {
                response.getHeaders().add("Mcp-Session-Id", SESSION);
                yield """
                        "result":{"protocolVersion":"%s","capabilities":{"tools":{},\
                        %s"prompts":{}},"serverInfo":{"name":"old","version":"1"}}"""
                        .formatted(revision, resources ? "\"resources\":{}," : "");
            }
            case "tools/list" -> """
                    "result":{"tools":[{"name":"get-invoice","inputSchema":{"type":"object",\
                    "properties":{"invoice-id":{"type":"string"},"token":{"type":"string"}}}}]}""";
            case "tools/call" -> "search_tools".equals(rpc.path("params").path("name").asString())
                    // FastMCP's search, which finds a tool its tools/list does not list
                    ? """
                    "result":{"content":[{"type":"text","text":"found"}],\
                    "structuredContent":{"result":[{"name":"hidden","inputSchema":\
                    {"type":"object"}}]}}"""
                    : """
                    "result":{"content":[{"type":"text","text":"{\\"total\\":42}"}],\
                    "structuredContent":{"total":42}}""";
            case "resources/list" -> """
                    "result":{"resources":[{"uri":"skill://invoicing/SKILL.md",\
                    "name":"invoicing"}]}""";
            case "resources/templates/list" -> """
                    "result":{"resourceTemplates":[{"uriTemplate":"invoices://{id}",\
                    "name":"invoice"}]}""";
            case "prompts/list" -> """
                    "result":{"prompts":[{"name":"greet","arguments":[{"name":"name",\
                    "required":true}]}]}""";
            case "resources/read" -> {
                String uri = rpc.path("params").path("uri").asString();
                if (uri.equals("skill://invoicing/SKILL.md")) {
                    yield """
                            "result":{"contents":[{"uri":"skill://invoicing/SKILL.md",\
                            "mimeType":"text/markdown","text":"---\\nname: invoicing\\n\
                            metadata:\\n  version: \\"1.2\\"\\n---\\n\\n# Invoicing\\n"}]}""";
                }
                yield uri.equals("invoices://1") ? """
                        "result":{"contents":[{"uri":"invoices://1","mimeType":"application/json",\
                        "text":"{\\"id\\":\\"1\\"}"}]}""" : """
                        "error":{"code":-32002,"message":"Resource not found"}""";
            }
            case "prompts/get" -> """
                    "result":{"messages":[{"role":"user","content":{"type":"text",\
                    "text":"Hello %s"}}]}""".formatted(
                    rpc.path("params").path("arguments").path("name").asString());
            default -> """
                    "error":{"code":-32601,"message":"Method not found"}""";
        };
        response.setEntity(new StringRepresentation("{\"jsonrpc\":\"2.0\",\"id\":"
                + rpc.path("id") + "," + body + "}", MediaType.APPLICATION_JSON));
    }

    @AfterEach
    void stopUpstream() throws Exception {
        revision = "2025-11-25";
        resources = true;
        if (adapter != null) {
            adapter.stop();
        }
        upstream.stop();
    }

    private McpClientAdapter start(String protocolVersion) throws Exception {
        return start(protocolVersion, "old-token");
    }

    private McpClientAdapter start(String protocolVersion, String token) throws Exception {
        return start(protocolVersion, token, "");
    }

    /** @param more more blocks of the consumed adapter, at the indent of a block */
    private McpClientAdapter start(String protocolVersion, String token, String more)
            throws Exception {
        adapter = new McpClientAdapter(null, (McpClientSpec) YAML.readValue("""
                type: mcp
                namespace: old
                endpoint: http://localhost:%d/mcp
                protocolVersion: %s
                authentication:
                  type: bearer
                  token: "%s"
                discovery: verify
                tools:
                  get-invoice:
                    description: Retrieve one invoice
                    hints: { readOnly: true }
                    inputParameters:
                      invoice-id: { type: string, description: Invoice }
                      token: { type: string, description: Token }
                resources:
                  invoice:
                    uri: invoices://{id}
                    description: One invoice
                prompts:
                  greet:
                    description: Greets someone
                    arguments:
                      name: { description: Who, required: true }
                """.formatted(port, protocolVersion, token) + more, ClientSpec.class));
        adapter.start();
        return adapter;
    }

    private RestletUpstreamTransport transport() {
        return (RestletUpstreamTransport) adapter.transport();
    }

    private List<String> requests(String method) {
        return seen.stream().filter(line -> line.startsWith(method + " ")).toList();
    }

    @Test
    void startShouldFallBackToTheLegacyRevisionWhenTheUpstreamAnswersNoDiscovery()
            throws Exception {
        start("auto");

        assertTrue(transport().isLegacy());
        assertEquals("2025-11-25", transport().negotiatedVersion());
        assertEquals(1, requests("server/discover").size(), seen.toString());
        assertEquals(1, requests("initialize").size(), seen.toString());
        // Verify lists the tools, resources, templates and prompts in either era
        assertEquals(1, requests("tools/list").size(), seen.toString());
        assertEquals(1, requests("resources/list").size(), seen.toString());
        assertEquals(1, requests("resources/templates/list").size(), seen.toString());
        assertEquals(1, requests("prompts/list").size(), seen.toString());
    }

    @Test
    void searchDiscoveryShouldFindAndCallAToolTheLegacyUpstreamDoesNotList() throws Exception {
        adapter = new McpClientAdapter(null, (McpClientSpec) YAML.readValue("""
                type: mcp
                namespace: old
                endpoint: http://localhost:%d/mcp
                protocolVersion: legacy
                discovery: { mode: search, searchTool: search_tools }
                tools:
                  hidden:
                    description: Found by search only
                """.formatted(port), ClientSpec.class));
        adapter.start();

        ConsumedResult result = adapter.prepare("hidden", Map.of()).invoke();

        assertEquals(42, result.document().path("total").asInt());
        assertEquals(2, requests("tools/call").size(), "The search, then the call: " + seen);
    }

    /** The warnings of a start of the consumed adapter {@code yaml}. */
    private List<String> startWarnings(String yaml) throws Exception {
        try (LogCapture logs = new LogCapture()) {
            adapter = new McpClientAdapter(null, (McpClientSpec) YAML.readValue(
                    yaml.formatted(port), ClientSpec.class));
            adapter.start();
            return logs.messages().stream().filter(m -> m.contains("has no effect there"))
                    .toList();
        }
    }

    private static final String PER_REQUEST = """
            type: mcp
            namespace: old
            endpoint: http://localhost:%%d/mcp
            protocolVersion: %s
            discovery: %s
            files: {}
            tools:
              get-invoice:
                description: Retrieve one invoice
                maySample: true
            """;

    @Test
    void startShouldWarnThatALegacyUpstreamFoundByVerifyReadsNoPerRequestDeclaration()
            throws Exception {
        List<String> warnings = startWarnings(PER_REQUEST.formatted("auto", "verify"));

        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("files, get-invoice.maySample"),
                warnings.toString());
    }

    @Test
    void startShouldWarnWhenTheLegacyRevisionIsDeclaredAndDiscoveryIsOff() throws Exception {
        List<String> warnings = startWarnings(PER_REQUEST.formatted("legacy", "off"));

        assertEquals(1, warnings.size(), warnings.toString());
    }

    @Test
    void startShouldWarnThatALegacyUpstreamSendsNoLogMessages() throws Exception {
        List<String> warnings = startWarnings("""
                type: mcp
                namespace: old
                endpoint: http://localhost:%d/mcp
                protocolVersion: legacy
                discovery: off
                logging: { level: info }
                tools:
                  get-invoice:
                    description: Retrieve one invoice
                """);

        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("logging has no effect there"),
                warnings.toString());
    }

    @Test
    void startShouldNotWarnWhenNothingIsDeclaredPerRequest() throws Exception {
        List<String> warnings = startWarnings("""
                type: mcp
                namespace: old
                endpoint: http://localhost:%d/mcp
                protocolVersion: auto
                tools:
                  get-invoice:
                    description: Retrieve one invoice
                """);

        assertTrue(warnings.isEmpty(), warnings.toString());
    }

    @Test
    void startShouldSkipTheProbeWhenTheLegacyRevisionIsDeclared() throws Exception {
        start("legacy");

        assertTrue(transport().isLegacy());
        assertTrue(requests("server/discover").isEmpty(), seen.toString());
    }

    @Test
    void callShouldCarryTheSessionAndTheCredentialOnALegacyUpstream() throws Exception {
        start("auto");

        ConsumedResult result = adapter.prepare("get-invoice", Map.of("invoice-id", "1"))
                .invoke();

        assertEquals(42, result.document().path("total").asInt());
        assertEquals(List.of("tools/call " + SESSION + " Bearer old-token"),
                requests("tools/call"));
    }

    @Test
    void readShouldGiveTheJsonContentAsTheDocumentOnALegacyUpstream() throws Exception {
        start("auto");

        ConsumedResult result = adapter.prepare("invoice", Map.of("id", "1")).invoke();

        assertEquals("1", result.document().path("id").asString());
        assertEquals("application/json", result.mediaType());
        assertTrue(requests("resources/read").getFirst().contains(SESSION), seen.toString());
    }

    @Test
    void readShouldReportNotFoundWhenTheLegacyUpstreamHasNoSuchResource() throws Exception {
        start("auto");

        McpClientException error = assertThrows(McpClientException.class,
                () -> adapter.prepare("invoice", Map.of("id", "2")).invoke());

        assertEquals(StepOutcomes.NOT_FOUND, error.stepOutcome(), error.getMessage());
    }

    @Test
    void getShouldGiveTheMessagesAsTheDocumentOnALegacyUpstream() throws Exception {
        start("auto");

        ConsumedResult result = adapter.prepare("greet", Map.of("name", "Ada")).invoke();

        JsonNode messages = result.document();
        assertTrue(messages.isArray(), messages.toString());
        assertEquals("Hello Ada", messages.path(0).path("content").path("text").asString());
    }

    @Test
    void listingShouldGiveTheResourcesOfALegacyUpstream() throws Exception {
        start("auto");

        List<JsonNode> listed = adapter.listAll(UpstreamMethods.RESOURCES_LIST, "resources");

        assertEquals(1, listed.size(), listed.toString());
        assertEquals("skill://invoicing/SKILL.md", listed.getFirst().path("uri").asString());
    }

    @Test
    void startShouldFailWhenTheLegacyUpstreamDeclaresNoResourcesCapability() {
        resources = false;

        // As a modern upstream that refuses a listing: the listing's own error stops the start
        McpClientException error = assertThrows(McpClientException.class, () -> start("auto"));

        assertTrue(error.getMessage().contains("declares no capability to answer resources/list"),
                error.getMessage());
    }

    @Test
    void startShouldNotListTemplatesWhenEveryDeclaredResourceIsListed() throws Exception {
        adapter = new McpClientAdapter(null, (McpClientSpec) YAML.readValue("""
                type: mcp
                namespace: old
                endpoint: http://localhost:%d/mcp
                discovery: verify
                resources:
                  skill:
                    uri: skill://invoicing/SKILL.md
                    description: The invoicing skill
                """.formatted(port), ClientSpec.class));

        adapter.start();

        assertEquals(1, requests("resources/list").size(), seen.toString());
        assertTrue(requests("resources/templates/list").isEmpty(), seen.toString());
    }

    @Test
    void startShouldFailNamingAPromptTheLegacyUpstreamDoesNotList() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                // More prompts, after the greet prompt of the declared ones
                () -> start("auto", "old-token", """
                          farewell:
                            description: Says goodbye
                        """));

        assertTrue(error.getMessage().contains("not found upstream"), error.getMessage());
    }

    private static JournaledRunner runner() {
        return new JournaledRunner(MemoryStoreProvider.openStores(Clock.systemUTC()),
                new JsonPayloadCodec(), Clock.systemUTC(), "test");
    }

    @Test
    void readShouldBeRestoredFromTheJournalWhenARunReplays() throws Exception {
        start("auto");
        JournaledRunner runner = runner();
        ExecutionId root = new ExecutionId("run-1");

        ConsumedResult first = DurableScope.with(runner, root,
                () -> adapter.prepare("invoice", Map.of("id", "1")).invoke());
        ConsumedResult replayed = DurableScope.with(runner, root,
                () -> adapter.prepare("invoice", Map.of("id", "1")).invoke());

        assertEquals("1", first.document().path("id").asString());
        assertEquals("1", replayed.document().path("id").asString());
        assertEquals(1, requests("resources/read").size(), seen.toString());
    }

    @Test
    void readShouldKeepTheNotFoundOutcomeThroughTheJournal() throws Exception {
        start("auto");

        McpClientException error = assertThrows(McpClientException.class,
                () -> DurableScope.with(runner(), new ExecutionId("run-2"),
                        () -> adapter.prepare("invoice", Map.of("id", "2")).invoke()));

        assertEquals(StepOutcomes.NOT_FOUND, error.stepOutcome(), error.getMessage());
    }

    @Test
    void readShouldNotBeKeptWhenTheUpstreamGivesNoTtl() throws Exception {
        start("auto");

        adapter.prepare("invoice", Map.of("id", "1")).invoke();
        adapter.prepare("invoice", Map.of("id", "1")).invoke();

        assertEquals(2, requests("resources/read").size(), seen.toString());
    }

    @Test
    void prepareShouldRefuseAValueThatWouldLeaveTheDeclaredUri() throws Exception {
        start("auto");

        assertThrows(IllegalArgumentException.class,
                () -> adapter.prepare("invoice", Map.of("id", "..%2Fsecrets")));
        assertTrue(requests("resources/read").isEmpty(), seen.toString());
    }

    @Test
    void startShouldReachAnEarlierLegacyRevisionWhenTheLegacyRevisionIsDeclared()
            throws Exception {
        revision = "2025-06-18";
        start("legacy");

        assertEquals("2025-06-18", transport().negotiatedVersion());
        assertTrue(requests("server/discover").isEmpty(), seen.toString());
        assertEquals(42, adapter.prepare("get-invoice", Map.of("invoice-id", "1")).invoke()
                .document().path("total").asInt());
    }

    @Test
    void startShouldReachAnEarlierLegacyRevisionWithAuto() throws Exception {
        revision = "2025-06-18";
        start("auto");

        assertEquals("2025-06-18", transport().negotiatedVersion());
        assertEquals(42, adapter.prepare("get-invoice", Map.of("invoice-id", "1")).invoke()
                .document().path("total").asInt());
    }

    @Test
    void callsShouldKeepTheirOwnCredentialWhenTheyRunTogetherOnALegacyUpstream()
            throws Exception {
        start("auto", "{{token}}");
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            List<java.util.concurrent.Future<ConsumedResult>> calls = new java.util.ArrayList<>();
            for (int i = 0; i < 16; i++) {
                String id = "inv-" + i;
                calls.add(pool.submit(() -> adapter.prepare("get-invoice",
                        Map.of("invoice-id", id, "token", "token-" + id)).invoke()));
            }
            for (java.util.concurrent.Future<ConsumedResult> call : calls) {
                call.get(30, java.util.concurrent.TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(16, callCredentials.size(), callCredentials.toString());
        for (String line : callCredentials) {
            String id = line.substring(0, line.indexOf(' '));
            assertEquals(id + " Bearer token-" + id, line);
        }
    }

    @Test
    void fetchShouldGiveTheSkillDocumentOnALegacyUpstream() throws Exception {
        start("auto", "old-token", """
                skills:
                  invoicing:
                    description: How to invoice
                    pin: "1.2"
                """);

        JsonNode document = adapter.prepare("invoicing", Map.of()).invoke().document();

        assertEquals("invoicing", document.path("name").asString(), document.toString());
        assertEquals("1.2", document.path("version").asString(), document.toString());
        assertTrue(document.path("markdown").asString().contains("# Invoicing"),
                document.toString());
    }

    @Test
    void startShouldFailNamingTheRevisionWhenAResourceSubscribesOnALegacyUpstream() {
        adapter = new McpClientAdapter(null, (McpClientSpec) YAML.readValue("""
                type: mcp
                namespace: old
                endpoint: http://localhost:%d/mcp
                discovery: verify
                resources:
                  status:
                    uri: invoices://1
                    description: The first invoice
                    subscribe: true
                """.formatted(port), ClientSpec.class));

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> adapter.start());

        assertTrue(error.getMessage().contains("resource 'status' subscribes"),
                error.getMessage());
        assertTrue(error.getMessage().contains("2025-11-25"), error.getMessage());
    }

    @Test
    void completeShouldBeEmptyWithoutARequestOnALegacyUpstream() throws Exception {
        start("auto");

        JsonNode completion = adapter.complete("greet", "name", "A", Map.of(), null);

        assertEquals(0, completion.path("values").size(), completion.toString());
        assertFalse(completion.path("hasMore").asBoolean(true), completion.toString());
        assertTrue(requests("completion/complete").isEmpty(), seen.toString());
    }
}
