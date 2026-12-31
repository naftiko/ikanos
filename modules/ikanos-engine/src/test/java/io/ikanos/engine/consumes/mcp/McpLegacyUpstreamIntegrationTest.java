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

    /** The sessions the server says expired: a request that carries one gets 404. */
    private static final java.util.Set<String> EXPIRED =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Whether the server refuses an {@code initialize} that carries a session, with 400. */
    private static volatile boolean refuseInitializeOnSession;

    /** The revision the server answers {@code initialize} with. */
    private static volatile String revision = "2025-11-25";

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
                    String session = request.getHeaders().getFirstValue("Mcp-Session-Id", true);
                    seen.add(method + " " + session + " "
                            + request.getHeaders().getFirstValue("Authorization", true));
                    if (session != null && EXPIRED.contains(session)) {
                        response.setStatus(Status.CLIENT_ERROR_NOT_FOUND);
                        return;
                    }
                    if (session != null && refuseInitializeOnSession
                            && "initialize".equals(method)) {
                        response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST);
                        return;
                    }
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
                        "resources":{},"prompts":{}},"serverInfo":{"name":"old","version":"1"}}"""
                        .formatted(revision);
            }
            case "tools/list" -> """
                    "result":{"tools":[{"name":"get-invoice","inputSchema":{"type":"object",\
                    "properties":{"invoice-id":{"type":"string"},"token":{"type":"string"}}}}]}""";
            case "tools/call" -> """
                    "result":{"content":[{"type":"text","text":"{\\"total\\":42}"}],\
                    "structuredContent":{"total":42}}""";
            case "resources/read" -> {
                String uri = rpc.path("params").path("uri").asString();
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
        EXPIRED.clear();
        refuseInitializeOnSession = false;
        if (adapter != null) {
            adapter.stop();
        }
        upstream.stop();
    }

    private McpClientAdapter start(String protocolVersion) throws Exception {
        return start(protocolVersion, "old-token");
    }

    private McpClientAdapter start(String protocolVersion, String token) throws Exception {
        return start(protocolVersion, token, null);
    }

    /** Starts the adapter, keeping its state in {@code state} first when not {@code null}. */
    private McpClientAdapter start(String protocolVersion, String token,
            io.ikanos.engine.execution.ClientState state) throws Exception {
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
                """.formatted(port, protocolVersion, token), ClientSpec.class));
        if (state != null) {
            adapter.keepIn(state);
        }
        adapter.start();
        return adapter;
    }

    /** A client state store of the adapter {@code old}, in memory, sealed. */
    private static io.ikanos.engine.execution.ClientState memoryState() {
        return io.ikanos.engine.execution.ClientState.over(
                MemoryStoreProvider.openStores(Clock.systemUTC()).clients(), "old",
                io.ikanos.engine.exposes.mcp.McpRequestState.randomKey(), "pod-a");
    }

    /** The legacy session id kept in {@code state}, or {@code null}. */
    private static String keptSession(io.ikanos.engine.execution.ClientState state) {
        return state.readFresh(RestletUpstreamTransport.SESSION_KEY)
                .map(entry -> entry.value().path("id").asString(null)).orElse(null);
    }

    private static void keepSession(io.ikanos.engine.execution.ClientState state, String id) {
        state.write(RestletUpstreamTransport.SESSION_KEY,
                JSON.createObjectNode().put("id", id), java.time.Duration.ofHours(1));
    }

    @Test
    void startShouldKeepTheSessionTheUpstreamOpenedInTheStore() throws Exception {
        io.ikanos.engine.execution.ClientState state = memoryState();

        start("legacy", "old-token", state);

        assertEquals(SESSION, keptSession(state));
    }

    @Test
    void startShouldOfferTheSessionKeptInTheStore() throws Exception {
        io.ikanos.engine.execution.ClientState state = memoryState();
        keepSession(state, "kept-7");

        start("legacy", "old-token", state);
        adapter.prepare("get-invoice", Map.of("invoice-id", "1")).invoke();

        assertEquals(List.of("initialize kept-7 Bearer old-token"), requests("initialize"));
        assertEquals(List.of("tools/call kept-7 Bearer old-token"), requests("tools/call"));
        assertEquals("kept-7", keptSession(state));
    }

    @Test
    void startShouldOpenANewSessionWhenTheUpstreamRefusesTheKeptOne() throws Exception {
        io.ikanos.engine.execution.ClientState state = memoryState();
        keepSession(state, "kept-7");
        refuseInitializeOnSession = true;

        start("legacy", "old-token", state);

        assertEquals(List.of("initialize kept-7 Bearer old-token",
                "initialize null Bearer old-token"), requests("initialize"));
        assertEquals(SESSION, keptSession(state));
    }

    @Test
    void callShouldBeSentOnANewSessionWhenTheKeptOneExpired() throws Exception {
        io.ikanos.engine.execution.ClientState state = memoryState();
        keepSession(state, "kept-7");
        start("legacy", "old-token", state);
        EXPIRED.add("kept-7");

        ConsumedResult result = adapter.prepare("get-invoice", Map.of("invoice-id", "1"))
                .invoke();

        assertEquals(42, result.document().path("total").asInt());
        assertEquals(List.of("tools/call kept-7 Bearer old-token",
                "tools/call " + SESSION + " Bearer old-token"), requests("tools/call"));
        assertEquals(SESSION, keptSession(state));
    }

    @Test
    void stopShouldDropTheSessionItOpenedFromTheStore() throws Exception {
        io.ikanos.engine.execution.ClientState state = memoryState();
        start("legacy", "old-token", state);

        adapter.stop();
        adapter = null;

        assertEquals(null, keptSession(state));
    }

    @Test
    void stopShouldKeepTheSessionItWasOfferedInTheStore() throws Exception {
        io.ikanos.engine.execution.ClientState state = memoryState();
        keepSession(state, "kept-7");
        start("legacy", "old-token", state);

        adapter.stop();
        adapter = null;

        assertEquals("kept-7", keptSession(state));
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
        // Verify lists the tools only: Restlet lists no legacy resource or prompt
        assertEquals(1, requests("tools/list").size(), seen.toString());
        assertTrue(requests("resources/list").isEmpty(), seen.toString());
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
    void listingShouldBeRefusedNamingTheRevisionOnALegacyUpstream() throws Exception {
        start("auto");

        McpClientException error = assertThrows(McpClientException.class,
                () -> adapter.listAll(UpstreamMethods.RESOURCES_LIST, "resources"));

        assertTrue(error.getMessage().contains("2025-11-25"), error.getMessage());
        assertFalse(seen.stream().anyMatch(line -> line.startsWith("resources/list")));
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
}
