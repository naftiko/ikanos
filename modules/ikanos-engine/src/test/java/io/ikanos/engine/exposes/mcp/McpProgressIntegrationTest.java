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
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * {@code notifications/progress} on {@code tools/call} (#1213): a client that passes a
 * {@code progressToken} gets one notification when the tool's steps start and one per finished
 * step, before the result, on an SSE response over Streamable HTTP and as lines over stdio. A
 * client without a token, a client that does not read SSE and a tool without steps get the plain
 * JSON answer they got before.
 */
class McpProgressIntegrationTest {

    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();
    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String BOTH = "application/json, text/event-stream";

    private Server upstream;
    private int upstreamPort;
    private final AtomicInteger upstreamCalls = new AtomicInteger();
    /** When set, the second upstream call waits for it, to show the progress is streamed. */
    private volatile CountDownLatch secondCallGate;
    private final AtomicBoolean gateOpenedInTime = new AtomicBoolean();
    private McpServerAdapter adapter;

    @BeforeEach
    void setUp() throws Exception {
        upstreamPort = findFreePort();
        upstream = new Server(Protocol.HTTP, "127.0.0.1", upstreamPort);
        upstream.setNext(new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                CountDownLatch gate = secondCallGate;
                if (upstreamCalls.incrementAndGet() == 2 && gate != null) {
                    try {
                        gateOpenedInTime.set(gate.await(10, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                response.setStatus(Status.SUCCESS_OK);
                response.setEntity("{\"status\":\"shipped\"}", MediaType.APPLICATION_JSON);
            }
        });
        upstream.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (adapter != null) {
            adapter.stop();
        }
        upstream.stop();
    }

    @Test
    void stepsToolWithATokenShouldStreamProgressThenTheResult() throws Exception {
        HttpResponse<String> response = post(callBody("ship-order", "\"progress-1\""), BOTH);

        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.headers().firstValue("Content-Type").orElse("")
                .startsWith("text/event-stream"), response.headers().toString());
        List<JsonNode> events = events(response.body());
        assertEquals(4, events.size(), response.body());
        long[] expected = {0, 1, 2};
        String[] messages = {null, "check-order done", "confirm-order done"};
        for (int i = 0; i < 3; i++) {
            JsonNode notification = events.get(i);
            assertEquals("notifications/progress", notification.path("method").asString());
            assertFalse(notification.has("id"), "a notification has no id");
            JsonNode params = notification.path("params");
            assertEquals("progress-1", params.path("progressToken").asString());
            assertEquals(expected[i], params.path("progress").asLong());
            assertEquals(2, params.path("total").asLong());
            assertEquals(messages[i], params.has("message")
                    ? params.path("message").asString() : null);
        }
        JsonNode result = events.get(3);
        assertEquals(7, result.path("id").asInt());
        assertEquals("shipped", result.path("result").path("structuredContent")
                .path("status").asString(), result.toString());
    }

    @Test
    void progressShouldReachTheClientBeforeTheToolFinishes() throws Exception {
        secondCallGate = new CountDownLatch(1);
        startAdapter();
        List<JsonNode> events = new ArrayList<>();
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<Stream<String>> response = client.send(request(
                    callBody("ship-order", "\"progress-2\""), BOTH),
                    HttpResponse.BodyHandlers.ofLines());
            Iterator<String> lines = response.body().iterator();
            while (lines.hasNext()) {
                String line = lines.next();
                if (!line.startsWith("data:")) {
                    continue;
                }
                JsonNode event = JSON.readTree(line.substring(5).trim());
                events.add(event);
                // The first step is done while the second one waits on the upstream
                if (event.path("params").path("progress").asLong() == 1) {
                    secondCallGate.countDown();
                }
            }
        }
        assertTrue(gateOpenedInTime.get(),
                "the notification of the first step must arrive while the second one runs");
        assertEquals(4, events.size(), events.toString());
    }

    @Test
    void streamedCallShouldHoldItsSlotUntilTheToolEnds() throws Exception {
        secondCallGate = new CountDownLatch(1);
        startLimitedAdapter();
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<Stream<String>> response = client.send(request(
                    callBody("ship-order", "\"progress-slot\""), BOTH),
                    HttpResponse.BodyHandlers.ofLines());
            Iterator<String> lines = response.body().iterator();
            readUntilProgress(lines, 1);

            // The response has started and the tool still runs: the one slot is taken
            HttpResponse<String> refused = post(callBody("order-status", null), BOTH);
            assertEquals(503, refused.statusCode(), refused.body());

            secondCallGate.countDown();
            while (lines.hasNext()) {
                lines.next();
            }
        }
        assertEquals(200, awaitAdmitted().statusCode(), "the slot is given back once the tool ends");
    }

    @Test
    void streamedCallShouldGiveItsSlotBackWhenTheToolEndsAfterTheClientLeft() throws Exception {
        secondCallGate = new CountDownLatch(1);
        startLimitedAdapter();
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<java.io.InputStream> response = client.send(request(
                    callBody("ship-order", "\"progress-gone\""), BOTH),
                    HttpResponse.BodyHandlers.ofInputStream());
            java.io.InputStream body = response.body();
            readUntilProgress(new java.io.BufferedReader(new java.io.InputStreamReader(body,
                    StandardCharsets.UTF_8)).lines().iterator(), 1);
            // The client goes away while the second step waits on its upstream
            body.close();
        }

        // The tool still runs, so it still holds the slot
        HttpResponse<String> refused = post(callBody("order-status", null), BOTH);
        assertEquals(503, refused.statusCode(), refused.body());

        secondCallGate.countDown();
        assertEquals(200, awaitAdmitted().statusCode(),
                "the slot is given back once the tool ends, even with nobody reading");
    }

    /** A failure no tool error result catches, such as a broken engine invariant. */
    private static final class BrokenEngine extends Error {
        private static final long serialVersionUID = 1L;

        BrokenEngine() {
            super("the engine broke between two steps");
        }
    }

    @Test
    void callThatThrowsAfterItsFirstNotificationShouldEndTheStreamWithAnInternalError()
            throws Exception {
        adapter = adapter("address: \"127.0.0.1\"\n      port: " + findFreePort(),
                builder -> builder.stepHandler("confirm-order", context -> {
                    throw new BrokenEngine();
                }));
        adapter.start();

        HttpResponse<String> response = assertTimeoutPreemptively(Duration.ofSeconds(20),
                () -> post(callBody("ship-order", "\"progress-broken\""), BOTH));

        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.headers().firstValue("Content-Type").orElse("")
                .startsWith("text/event-stream"), response.headers().toString());
        List<JsonNode> events = events(response.body());
        assertEquals(3, events.size(), response.body());
        assertEquals(0, events.get(0).path("params").path("progress").asLong());
        assertEquals(1, events.get(1).path("params").path("progress").asLong());
        JsonNode error = events.get(2);
        assertEquals(7, error.path("id").asInt(), "the error answers the request");
        assertEquals(-32603, error.path("error").path("code").asInt(), error.toString());
    }

    @Test
    void integerTokenShouldBeEchoedAsAnInteger() throws Exception {
        HttpResponse<String> response = post(callBody("ship-order", "42"), BOTH);

        JsonNode first = events(response.body()).get(0);
        assertTrue(first.path("params").path("progressToken").isIntegralNumber());
        assertEquals(42, first.path("params").path("progressToken").asInt());
    }

    @Test
    void callWithoutATokenShouldGetPlainJson() throws Exception {
        HttpResponse<String> response = post(callBody("ship-order", null), BOTH);

        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.headers().firstValue("Content-Type").orElse("")
                .startsWith("application/json"));
        assertEquals("shipped", JSON.readTree(response.body()).path("result")
                .path("structuredContent").path("status").asString());
    }

    @Test
    void clientThatDoesNotReadSseShouldGetPlainJson() throws Exception {
        HttpResponse<String> response = post(callBody("ship-order", "\"progress-3\""),
                "application/json");

        assertTrue(response.headers().firstValue("Content-Type").orElse("")
                .startsWith("application/json"));
        assertFalse(response.body().contains("notifications/progress"), response.body());
    }

    @Test
    void toolWithoutStepsShouldGetPlainJson() throws Exception {
        HttpResponse<String> response = post(callBody("order-status", "\"progress-4\""), BOTH);

        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.headers().firstValue("Content-Type").orElse("")
                .startsWith("application/json"));
        assertFalse(response.body().contains("notifications/progress"), response.body());
    }

    @Test
    void unknownToolWithATokenShouldKeepItsErrorAndStatus() throws Exception {
        HttpResponse<String> withToken = post(callBody("no-such-tool", "\"progress-5\""), BOTH);
        HttpResponse<String> without = post(callBody("no-such-tool", null), BOTH);

        assertEquals(without.statusCode(), withToken.statusCode(), withToken.body());
        assertEquals(JSON.readTree(without.body()), JSON.readTree(withToken.body()));
    }

    @Test
    void stdioShouldWriteTheNotificationsBeforeTheResponse() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String input = callBody("ship-order", "\"progress-6\"") + "\n";

        new StdioJsonRpcHandler(new ProtocolDispatcher(adapter("transport: \"stdio\"")),
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), out).run();

        List<JsonNode> lines = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\\R")) {
            if (!line.isBlank()) {
                lines.add(JSON.readTree(line));
            }
        }
        assertEquals(4, lines.size(), out.toString(StandardCharsets.UTF_8));
        for (int i = 0; i < 3; i++) {
            assertEquals("notifications/progress", lines.get(i).path("method").asString());
            assertEquals(i, lines.get(i).path("params").path("progress").asLong());
        }
        assertEquals(7, lines.get(3).path("id").asInt());
    }

    @Test
    void stdioCallWithoutATokenShouldWriteTheResponseOnly() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String input = callBody("ship-order", null) + "\n";

        new StdioJsonRpcHandler(new ProtocolDispatcher(adapter("transport: \"stdio\"")),
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), out).run();

        String written = out.toString(StandardCharsets.UTF_8).trim();
        assertFalse(written.contains("notifications/progress"), written);
        assertEquals(7, JSON.readTree(written).path("id").asInt());
    }

    private HttpResponse<String> post(String body, String accept) throws Exception {
        if (adapter == null) {
            startAdapter();
        }
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request(body, accept), HttpResponse.BodyHandlers.ofString());
        }
    }

    private HttpRequest request(String body, String accept) throws Exception {
        String name = JSON.readTree(body).path("params").path("name").asString();
        return HttpRequest.newBuilder(URI.create(
                "http://127.0.0.1:" + adapter.getMcpServerSpec().getPort() + "/"))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json")
                .header("Accept", accept)
                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .header("Mcp-Method", "tools/call")
                .header("Mcp-Name", name)
                .build();
    }

    private void startLimitedAdapter() throws Exception {
        adapter = adapter("address: \"127.0.0.1\"\n      port: " + findFreePort()
                + "\n      maxRequestsInProgress: 1");
        adapter.start();
    }

    /** Reads SSE lines until the notification of {@code progress}. */
    private static void readUntilProgress(Iterator<String> lines, long progress) {
        while (lines.hasNext()) {
            String line = lines.next();
            if (line.startsWith("data:") && JSON.readTree(line.substring(5).trim())
                    .path("params").path("progress").asLong(-1) == progress) {
                return;
            }
        }
        throw new AssertionError("no notification of progress " + progress);
    }

    /** Calls order-status until the adapter admits it again, for up to 10 seconds. */
    private HttpResponse<String> awaitAdmitted() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        HttpResponse<String> response;
        do {
            response = post(callBody("order-status", null), BOTH);
            if (response.statusCode() != 503) {
                return response;
            }
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);
        return response;
    }

    private void startAdapter() throws Exception {
        adapter = adapter("address: \"127.0.0.1\"\n      port: " + findFreePort());
        adapter.start();
    }

    /** The JSON messages of an SSE body, in order. */
    private static List<JsonNode> events(String body) {
        List<JsonNode> events = new ArrayList<>();
        for (String line : body.split("\\R")) {
            if (line.startsWith("data:")) {
                events.add(JSON.readTree(line.substring(5).trim()));
            }
        }
        return events;
    }

    /** A {@code tools/call} of {@code tool}, with {@code token} (JSON) when not {@code null}. */
    private static String callBody(String tool, String token) {
        return "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"" + tool + "\",\"arguments\":{},"
                + "\"_meta\":{\"io.modelcontextprotocol/clientCapabilities\":{},"
                + "\"io.modelcontextprotocol/protocolVersion\":\""
                + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\""
                + (token != null ? ",\"progressToken\":" + token : "") + "}}}";
    }

    /** An MCP server with a two-step tool and a single-call tool, on the given transport. */
    private McpServerAdapter adapter(String transportYaml) throws Exception {
        return adapter(transportYaml, builder -> builder);
    }

    /** The same server, built with the step handlers {@code customize} registers. */
    private McpServerAdapter adapter(String transportYaml,
            java.util.function.UnaryOperator<Capability.Builder> customize) throws Exception {
        String yaml = """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: "http"
                      namespace: "shop"
                      baseUri: "http://127.0.0.1:%d"
                      resources:
                        order:
                          path: "/orders/42"
                          operations:
                            get-order:
                              method: "GET"
                  exposes:
                    - type: "mcp"
                      %s
                      namespace: "progress-test-mcp"
                      description: "MCP server for the progress tests"
                      tools:
                        ship-order:
                          description: "Checks order 42, then confirms it"
                          steps:
                            - name: "check-order"
                              type: "call"
                              what: "shop.get-order"
                            - name: "confirm-order"
                              type: "call"
                              what: "shop.get-order"
                          mappings:
                            - target: "status"
                              value: "$.confirm-order.status"
                          outputParameters:
                            status:
                              type: "string"
                        order-status:
                          description: "Status of order 42"
                          call: "shop.get-order"
                          outputParameters:
                            - type: "string"
                              mapping: "$.status"
                """.formatted(VersionHelper.getSchemaVersion(), upstreamPort, transportYaml);
        IkanosSpec spec = YAML.readValue(yaml, IkanosSpec.class);
        return (McpServerAdapter) customize.apply(Capability.builder().spec(spec)).build()
                .getServerAdapters().get(0);
    }

    private static int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
