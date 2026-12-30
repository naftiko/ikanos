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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.restlet.Request;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.NodePath;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.memory.MemoryStoreProvider;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.FakeRetryTiming;
import io.ikanos.engine.consumes.oauth2.TokenEndpoint;
import io.ikanos.engine.execution.DurableScope;
import io.ikanos.engine.execution.ExecutionInputs;
import io.ikanos.engine.execution.InputRequiredException;
import io.ikanos.engine.execution.JsonPayloadCodec;
import io.ikanos.engine.observability.OtelTestFixtures;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The retry of a consumed MCP server (#384), against an upstream that fails on demand, in both
 * protocol revisions and with and without a journal. No test waits: the clock is the test's.
 */
class McpClientRetryTest {

    private static final ObjectMapper JSON = IkanosMappers.json();

    /** What the upstream answers next to a method, before its usual answer. */
    private static final String DROP = "drop";
    private static final String BUSY = "503";
    /** A {@code 200} whose event stream ends before the answer. */
    private static final String BREAK = "break";

    /** What the YAML says, before the test's policy of three attempts replaces it. */
    private static final int DECLARED_ATTEMPTS = 4;
    private static final String RETRY =
            "resiliency: { retry: { maxAttempts: " + DECLARED_ATTEMPTS + " } }";

    private static final String TASK = """
            {"resultType":"task","taskId":"t1","status":"working",\
            "createdAt":"2026-01-01T00:00:00Z","lastUpdatedAt":"2026-01-01T00:00:00Z",\
            "ttlMs":60000,"pollIntervalMs":250}""";
    private static final String COMPLETE = """
            {"content":[],"structuredContent":{"total":42},"resultType":"complete"}""";
    private static final String QUESTION = """
            "inputRequests":{"sure":{"method":"elicitation/create","params":{"mode":"form",\
            "message":"Sure?","requestedSchema":{"type":"object","properties":{}}}}}""";
    private static final Map<NodePath, Object> ANSWER = Map.of(new NodePath("sure"),
            Map.of("action", "accept", "content", Map.of()));

    private final FakeRetryTiming timing = new FakeRetryTiming();
    private final InMemorySpanExporter spans = InMemorySpanExporter.create();
    private final Map<String, Deque<String>> scripted = new ConcurrentHashMap<>();
    /** The method of each request the upstream received. */
    private final List<String> seen = new CopyOnWriteArrayList<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    /** The Authorization of each {@code tools/call}. */
    private final List<String> credentials = new CopyOnWriteArrayList<>();

    private volatile boolean legacy;
    private volatile String retryAfter;
    private volatile String toolResult = COMPLETE;
    private volatile boolean taskAsks;

    private HttpServer upstream;
    private int port;
    private McpClientAdapter adapter;

    @BeforeEach
    void setUp() throws Exception {
        TelemetryBootstrap.init(OpenTelemetrySdk.builder()
                .setTracerProvider(OtelTestFixtures.tracerProvider(spans)).build());
        serve(0);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (adapter != null) {
            adapter.stop();
        }
        upstream.stop(0);
        TelemetryBootstrap.reset();
        Thread.interrupted();
    }

    private void serve(int on) throws IOException {
        upstream = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), on), 0);
        upstream.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        upstream.createContext("/mcp", this::answer);
        upstream.start();
        port = upstream.getAddress().getPort();
    }

    private void answer(HttpExchange exchange) throws IOException {
        try (exchange) {
            JsonNode rpc = JSON.readTree(exchange.getRequestBody().readAllBytes());
            String method = rpc.path("method").asString("DELETE");
            seen.add(method);
            if ("tools/call".equals(method)) {
                bodies.add(rpc.path("params").toString());
                credentials.add(String.valueOf(
                        exchange.getRequestHeaders().getFirst("Authorization")));
            }
            Deque<String> next = scripted.get(method);
            String failure = next == null ? null : next.poll();
            if (DROP.equals(failure)) {
                return;
            }
            if (BREAK.equals(failure)) {
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(": working\n\n".getBytes(
                        StandardCharsets.UTF_8));
                return;
            }
            if (failure != null) {
                if (retryAfter != null) {
                    exchange.getResponseHeaders().set("Retry-After", retryAfter);
                }
                exchange.sendResponseHeaders(Integer.parseInt(failure), -1);
                return;
            }
            if (legacy && "server/discover".equals(method)) {
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            if (method.startsWith("notifications/") || "DELETE".equals(method)) {
                exchange.sendResponseHeaders(202, -1);
                return;
            }
            byte[] body = ("{\"jsonrpc\":\"2.0\",\"id\":" + rpc.path("id") + "," + outcome(method)
                    + "}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private String outcome(String method) {
        String result = switch (method) {
            case "server/discover" -> """
                    {"supportedVersions":["2026-07-28"],"capabilities":{"tools":{}},"serverInfo":\
                    {"name":"up","version":"1"},"resultType":"complete","ttlMs":0,\
                    "cacheScope":"private"}""";
            case "initialize" -> """
                    {"protocolVersion":"2025-11-25","capabilities":{"tools":{},"resources":{},\
                    "prompts":{}},"serverInfo":{"name":"old","version":"1"}}""";
            case "tools/list" -> """
                    {"tools":[{"name":"get-invoice","inputSchema":{"type":"object"}},\
                    {"name":"pay","inputSchema":{"type":"object"}},\
                    {"name":"confirm","inputSchema":{"type":"object"}},\
                    {"name":"cancel","inputSchema":{"type":"object"},\
                    "annotations":{"idempotentHint":true}},\
                    {"name":"refund","inputSchema":{"type":"object"},\
                    "annotations":{"idempotentHint":true}}],\
                    "resultType":"complete","ttlMs":0,"cacheScope":"private"}""";
            case "resources/read" -> """
                    {"contents":[{"uri":"invoices://1","mimeType":"application/json",\
                    "text":"{\\"total\\":42}"}],"resultType":"complete","ttlMs":0,\
                    "cacheScope":"private"}""";
            case "prompts/get" -> """
                    {"messages":[{"role":"user","content":{"type":"text","text":"Hello"}}],\
                    "resultType":"complete"}""";
            case "tasks/update", "tasks/cancel" -> "{\"resultType\":\"complete\"}";
            case "tasks/get" -> taskAsks ? """
                    {"taskId":"t1","status":"input_required","createdAt":"2026-01-01T00:00:00Z",\
                    "lastUpdatedAt":"2026-01-01T00:00:01Z","ttlMs":60000,%s,\
                    "resultType":"complete"}""".formatted(QUESTION) : """
                    {"taskId":"t1","status":"completed","createdAt":"2026-01-01T00:00:00Z",\
                    "lastUpdatedAt":"2026-01-01T00:00:01Z","ttlMs":60000,"result":{"content":[],\
                    "structuredContent":{"total":42},"resultType":"complete"},\
                    "resultType":"complete"}""";
            default -> toolResult;
        };
        return result.startsWith("\"error\"") ? result : "\"result\":" + result;
    }

    private void fail(String method, String... answers) {
        scripted.put(method, new ArrayDeque<>(List.of(answers)));
    }

    private long requests(String method) {
        return seen.stream().filter(method::equals).count();
    }

    private McpClientAdapter start(String era, String discovery, String resiliency)
            throws Exception {
        legacy = "legacy".equals(era);
        adapter = new McpClientAdapter(null, (McpClientSpec) IkanosMappers.yaml().readValue("""
                type: mcp
                namespace: billing
                endpoint: http://localhost:%d/mcp
                protocolVersion: %s
                discovery: { mode: "%s", card: null }
                %s
                tools:
                  get-invoice: { description: One invoice, hints: { readOnly: true } }
                  pay: { description: Pays an invoice }
                  confirm: { description: Asks before it pays, mayElicit: true }
                  cancel: { description: Cancels an invoice }
                  refund: { description: Refunds, hints: { idempotent: false } }
                resources:
                  invoice: { uri: "invoices://1", description: One invoice }
                prompts:
                  greet: { description: Greets someone }
                """.formatted(port, era, discovery, resiliency), ClientSpec.class));
        if (!resiliency.isEmpty()) {
            assertEquals(DECLARED_ATTEMPTS, ((RestletUpstreamTransport) adapter.transport())
                    .retryPolicy().maxAttempts());
            adapter.setRetryPolicy(timing.policy(3));
        }
        adapter.start();
        return adapter;
    }

    private McpClientAdapter start(String era) throws Exception {
        // The upstream lists no resource nor prompt: verified for its tools only when legacy
        return start(era, "legacy".equals(era) ? "verify" : "off",
                RETRY);
    }

    private ConsumedResult invoke(String target, boolean journaled) throws Exception {
        if (!journaled) {
            return adapter.prepare(target, Map.of()).invoke();
        }
        return DurableScope.with(runner(), new ExecutionId("run"),
                () -> adapter.prepare(target, Map.of()).invoke());
    }

    private static JournaledRunner runner() {
        return new JournaledRunner(MemoryStoreProvider.openStores(Clock.systemUTC()),
                new JsonPayloadCodec(), Clock.systemUTC(), "test");
    }

    @ParameterizedTest
    @CsvSource({"get-invoice, tools/call", "invoice, resources/read", "greet, prompts/get"})
    void everyKindOfRequestShouldBeSentAgainInBothErasJournaledOrNot(String target,
            String method) throws Exception {
        for (String era : List.of("modern", "legacy")) {
            start(era);
            for (boolean journaled : new boolean[] {false, true}) {
                String which = era + " journaled=" + journaled;
                seen.clear();
                fail(method, BUSY, DROP);

                assertTrue(invoke(target, journaled).hasBody(), which);
                assertEquals(3, requests(method), which + " " + seen);
            }
            adapter.stop();
        }
    }

    @ParameterizedTest
    @CsvSource({"429, 2", "502, 2", "503, 2", "504, 2", "400, 1", "403, 1", "404, 1", "500, 1"})
    void onlyAnAnswerThatMayImproveShouldBeRetried(String status, int sends) throws Exception {
        start("modern");
        fail("tools/call", status);

        if (sends == 2) {
            assertEquals(42, invoke("get-invoice", false).document().path("total").asInt());
        } else {
            assertThrows(McpClientException.class, () -> invoke("get-invoice", false));
        }
        assertEquals(sends, requests("tools/call"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aToolNothingSaysIsIdempotentShouldBeSentOnce(boolean journaled)
            throws Exception {
        start("modern");
        fail("tools/call", BUSY, BUSY);

        assertThrows(McpClientException.class, () -> invoke("pay", journaled));
        assertEquals(1, requests("tools/call"));
        // A listing before the call reads its definition; none follows, to decide on a retry
        assertEquals("tools/call", seen.getLast(), "The failing upstream is asked nothing");
    }

    @Test
    void theAnnotationsOfStartUpShouldDecideUnlessAHintDoes() throws Exception {
        start("legacy");
        fail("tools/call", BUSY);
        assertEquals(42, invoke("cancel", false).document().path("total").asInt());
        assertEquals(2, requests("tools/call"));

        seen.clear();
        fail("tools/call", BUSY);
        assertThrows(McpClientException.class, () -> invoke("refund", false));
        assertEquals(1, requests("tools/call"));
        seen.clear();
        fail("tools/call", BUSY);
        assertThrows(McpClientException.class, () -> invoke("pay", false));
        assertEquals(1, requests("tools/call"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anErrorResultShouldNotBeRetried(boolean journaled) throws Exception {
        toolResult = """
                {"content":[{"type":"text","text":"no"}],"isError":true,"resultType":"complete"}""";
        start("modern");

        assertThrows(McpClientException.class, () -> invoke("get-invoice", journaled));
        assertEquals(1, requests("tools/call"));
    }

    @Test
    void aJsonRpcErrorShouldNotBeRetried() throws Exception {
        toolResult = "\"error\":{\"code\":-32603,\"message\":\"no\"}";
        start("modern");

        assertThrows(McpClientException.class, () -> invoke("get-invoice", false));
        assertEquals(1, requests("tools/call"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theLastFailureShouldReachTheCallerOnceAttemptsRunOut(boolean journaled)
            throws Exception {
        start("modern");
        fail("tools/call", "502", "504", BUSY, BUSY);

        McpClientException error = assertThrows(McpClientException.class,
                () -> invoke("get-invoice", journaled));

        assertTrue(error.getMessage().contains("503"), error.getMessage());
        assertEquals(3, requests("tools/call"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"modern", "legacy"})
    void retryAfterShouldBeTheShortestWaitAndEndTheCallPastTheLimit(String era) throws Exception {
        start(era);
        retryAfter = "2";
        fail("tools/call", BUSY);
        invoke("get-invoice", false);
        assertEquals(2000, timing.slept());

        seen.clear();
        retryAfter = "31";
        fail("tools/call", BUSY);
        assertThrows(McpClientException.class, () -> invoke("get-invoice", false));
        assertEquals(1, requests("tools/call"));
        assertEquals(2000, timing.slept(), "No wait");
    }

    @Test
    void everyAttemptShouldSendTheSameCall() throws Exception {
        start("modern");
        fail("tools/call", BUSY);

        invoke("get-invoice", false);

        assertEquals(2, bodies.size());
        JsonNode first = JSON.readTree(bodies.get(0));
        assertEquals(first.path("arguments"), JSON.readTree(bodies.get(1)).path("arguments"));
        assertEquals(first.path("name"), JSON.readTree(bodies.get(1)).path("name"));
    }

    @Test
    void anUpstreamRefusingTheConnectionShouldBeTriedAgain() throws Exception {
        upstream.stop(0);
        start("modern");
        AtomicBoolean back = new AtomicBoolean();
        timing.onSleep(() -> {
            if (back.compareAndSet(false, true)) {
                try {
                    serve(port);
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }
        });

        assertEquals(42, invoke("get-invoice", false).document().path("total").asInt());
        assertEquals(1, requests("tools/call"));
    }

    @Test
    void theFirstCallShouldSurviveAFailingStartOfTheClient() throws Exception {
        start("modern");
        fail("server/discover", BUSY);

        assertEquals(42, invoke("get-invoice", false).document().path("total").asInt());
        assertEquals(1, requests("tools/call"));
    }

    @Test
    void theLastPollFailureShouldNotCallTheToolAgain() throws Exception {
        toolResult = TASK;
        start("modern");
        fail("tools/call", BUSY);
        fail("tasks/get", BUSY, DROP);

        assertEquals(42, invoke("get-invoice", true).document().path("total").asInt());
        assertEquals(2, requests("tools/call"));
        assertEquals(3, requests("tasks/get"));

        seen.clear();
        fail("tasks/get", BUSY, BUSY, BUSY);
        assertThrows(McpClientException.class, () -> invoke("pay", true));
        assertEquals(1, requests("tools/call"), "A failed poll never calls the tool again");
        assertEquals(3, requests("tasks/get"), "A poll changes nothing upstream");
    }

    @Test
    void theAnswersToATaskShouldBeSentAgainAndTheToolNot() throws Exception {
        toolResult = TASK;
        taskAsks = true;
        start("modern");
        JournaledRunner runner = runner();
        ExecutionId root = new ExecutionId("run");
        assertThrows(InputRequiredException.class, () -> DurableScope.with(runner, root,
                () -> adapter.prepare("confirm", Map.of()).invoke()));

        taskAsks = false;
        fail("tasks/update", BUSY, DROP);
        ConsumedResult result = ExecutionInputs.with(ANSWER, ANSWER, 1,
                () -> DurableScope.with(runner, root,
                        () -> adapter.prepare("confirm", Map.of()).invoke()));

        assertEquals(42, result.document().path("total").asInt());
        assertEquals(3, requests("tasks/update"));
        assertEquals(1, requests("tools/call"));
    }

    @Test
    void anAnswerToAToolThatIsNotIdempotentShouldBeSentOnce() throws Exception {
        toolResult = "{\"resultType\":\"input_required\",\"requestState\":\"s1\"," + QUESTION
                + "}";
        start("modern");
        JournaledRunner runner = runner();
        ExecutionId root = new ExecutionId("run");
        assertThrows(InputRequiredException.class, () -> DurableScope.with(runner, root,
                () -> adapter.prepare("confirm", Map.of()).invoke()));

        seen.clear();
        toolResult = COMPLETE;
        fail("tools/call", BUSY, BUSY);
        assertThrows(McpClientException.class, () -> ExecutionInputs.with(ANSWER, ANSWER, 1,
                () -> DurableScope.with(runner, root,
                        () -> adapter.prepare("confirm", Map.of()).invoke())));
        assertEquals(1, requests("tools/call"));
        assertTrue(bodies.getLast().contains("s1"), "The answer was sent: " + bodies.getLast());
    }

    @Test
    void aRunCancelledWhileItWaitsToPollAgainShouldCancelTheUpstreamTask() throws Exception {
        toolResult = TASK;
        start("modern");
        fail("tasks/get", BUSY);
        timing.onSleep(() -> Thread.currentThread().interrupt());

        assertThrows(Exception.class, () -> invoke("pay", true));

        assertEquals(1, requests("tasks/get"));
        assertEquals(1, requests("tasks/cancel"));
        assertEquals(1, requests("tools/call"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aBrokenEventStreamShouldNotBeRetried(boolean journaled) throws Exception {
        start("modern");
        fail("tools/call", BREAK);

        assertThrows(McpClientException.class, () -> invoke("get-invoice", journaled));
        assertEquals(1, requests("tools/call"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"modern", "legacy"})
    void aTokenRenewalShouldNotCountAsAnAttempt(String era) throws Exception {
        try (TokenEndpoint tokens = new TokenEndpoint()) {
            start(era, "off", RETRY + """

                    authentication:
                      type: oauth2
                      grant: clientCredentials
                      tokenEndpoint: "%s"
                      clientId: ikanos
                      clientSecret: secret""".formatted(tokens.uri()));
            fail("tools/call", BUSY, "401", BUSY);

            // Attempt 1: 503. Attempt 2: 401, renewed, 503. Attempt 3: the answer.
            assertEquals(42, invoke("get-invoice", false).document().path("total").asInt());
            assertEquals(List.of("Bearer tok-1", "Bearer tok-1", "Bearer tok-2", "Bearer tok-2"),
                    credentials);
            assertEquals(2, tokens.requests.get());
        }
    }

    @Test
    void theReplyToALegacyServersRequestShouldNotCountAsTheAnswerOfTheCall() throws Exception {
        RestletUpstreamTransport transport =
                (RestletUpstreamTransport) start("legacy").transport();
        Request call = message("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\"}");
        Request reply = message("{\"jsonrpc\":\"2.0\",\"id\":7,\"result\":{}}");
        Request notification =
                message("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\"}");

        transport.legacy(new RestletUpstreamTransport.CallState(Map.of(), true,
                io.opentelemetry.context.Context.root()), () -> {
                    transport.customizeLegacy(call);
                    transport.customizeLegacy(reply);
                    transport.customizeLegacy(notification);
                    return null;
                });

        String attribute = "io.ikanos.consumed.last-answer";
        assertTrue(call.getAttributes().containsKey(attribute));
        assertFalse(reply.getAttributes().containsKey(attribute));
        assertFalse(notification.getAttributes().containsKey(attribute));
    }

    private Request message(String json) {
        Request request = new Request(Method.POST, "http://localhost:" + port + "/mcp");
        request.setEntity(json, MediaType.APPLICATION_JSON);
        return request;
    }

    @Test
    void aReplayShouldRestoreTheAnswerOfTheLastAttempt() throws Exception {
        start("modern");
        fail("tools/call", BUSY);
        JournaledRunner runner = runner();
        ExecutionId root = new ExecutionId("run");

        for (int run = 0; run < 2; run++) {
            assertEquals(42, DurableScope.with(runner, root,
                    () -> adapter.prepare("get-invoice", Map.of()).invoke()).document()
                    .path("total").asInt());
        }
        assertEquals(2, requests("tools/call"));
    }

    @Test
    void aStoppingRunShouldLeaveTheCallToTheNextProcess() throws Exception {
        start("modern");
        fail("tools/call", BUSY);
        AtomicBoolean stopping = new AtomicBoolean();
        timing.onSleep(() -> stopping.set(true));
        JournaledRunner runner = runner();
        ExecutionId root = new ExecutionId("run");

        assertThrows(DurableScope.Stopped.class, () -> DurableScope.with(runner, root,
                stopping::get, () -> adapter.prepare("get-invoice", Map.of()).invoke()));
        assertEquals(1, requests("tools/call"));

        assertEquals(42, DurableScope.with(runner, root,
                () -> adapter.prepare("get-invoice", Map.of()).invoke()).document()
                .path("total").asInt());
        assertEquals(2, requests("tools/call"));
    }

    @Test
    void anInterruptedWaitShouldEndTheCall() throws Exception {
        start("modern");
        fail("tools/call", BUSY);
        timing.onSleep(() -> Thread.currentThread().interrupt());

        assertThrows(McpClientException.class, () -> invoke("get-invoice", false));
        assertTrue(Thread.interrupted());
        assertEquals(1, requests("tools/call"));
    }

    @Test
    void aStoppedAdapterShouldSendNothingMore() throws Exception {
        start("modern");
        fail("tools/call", BUSY);
        timing.onSleep(() -> {
            try {
                adapter.stop();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        assertThrows(McpClientException.class, () -> invoke("get-invoice", false));
        assertEquals(1, requests("tools/call"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void everyAttemptShouldHaveItsClientSpan(boolean journaled) throws Exception {
        start("modern");
        fail("tools/call", BUSY);

        invoke("get-invoice", journaled);

        List<SpanData> finished = spans.getFinishedSpanItems();
        List<Long> resends = finished.stream()
                .map(span -> span.getAttributes()
                        .get(AttributeKey.longKey("http.request.resend_count")))
                .toList();
        // Journaled, the attempts are under the span of the call, which ends last
        assertEquals(journaled ? 3 : 2, resends.size(), resends.toString());
        assertNull(resends.get(0));
        assertEquals(1L, resends.get(1));
        if (journaled) {
            String call = finished.get(2).getSpanId();
            assertEquals(List.of(call, call), List.of(finished.get(0).getParentSpanId(),
                    finished.get(1).getParentSpanId()));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void withoutResiliencyACallShouldBeSentOnce(boolean journaled) throws Exception {
        start("modern", "off", "");
        fail("tools/call", BUSY);

        assertThrows(McpClientException.class, () -> invoke("get-invoice", journaled));
        assertEquals(1, requests("tools/call"));
        assertNull(((RestletUpstreamTransport) adapter.transport()).retryPolicy());
    }
}
