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
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
import io.ikanos.engine.exposes.mcp.handler.ServerDiscoverHandler;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * MCP logging (#73): a request that sets {@code io.modelcontextprotocol/logLevel} in its
 * {@code _meta} gets the log messages of what it runs, at that level and above, before its
 * response: on an SSE response over Streamable HTTP, as lines over stdio. A request without a
 * level, and a client that does not read SSE, get the plain JSON answer they got before. No
 * message carries a secret of the capability.
 */
class McpLoggingIntegrationTest {

    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();
    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String BOTH = "application/json, text/event-stream";
    /** A credential the capability sends upstream: no log message may show it. */
    private static final String SECRET = "s3cr3t-upstream-key";

    private Server upstream;
    private int upstreamPort;
    /** When set, the upstream holds each call until it opens. */
    private volatile CountDownLatch gate;
    private McpServerAdapter adapter;

    @BeforeEach
    void setUp() throws Exception {
        upstreamPort = findFreePort();
        upstream = new Server(Protocol.HTTP, "127.0.0.1", upstreamPort);
        upstream.setNext(new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                CountDownLatch held = gate;
                if (held != null) {
                    try {
                        held.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                if (request.getResourceRef().getPath().endsWith("/broken")) {
                    response.setStatus(Status.SERVER_ERROR_INTERNAL);
                    response.setEntity("{\"error\":\"down\"}", MediaType.APPLICATION_JSON);
                    return;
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
    void stepsToolWithALogLevelShouldStreamItsLogMessagesThenTheResult() throws Exception {
        HttpResponse<String> response = post(callBody("ship-order", "\"debug\""), BOTH);

        assertEquals(200, response.statusCode(), response.body());
        assertTrue(contentType(response).startsWith("text/event-stream"), contentType(response));
        List<JsonNode> events = events(response.body());
        assertEquals(7, events.size(), response.body());
        for (int i = 0; i < 6; i++) {
            assertEquals("notifications/message", events.get(i).path("method").asString());
            assertFalse(events.get(i).has("id"), "a notification has no id");
        }
        assertEquals("Tool 'ship-order' started", data(events.get(0)));
        assertEquals("info", events.get(0).path("params").path("level").asString());
        assertEquals("ikanos.call", events.get(0).path("params").path("logger").asString());
        assertEquals("Step 'check-order' (call shop.get-order) started", data(events.get(1)));
        assertEquals("debug", events.get(1).path("params").path("level").asString());
        assertEquals("ikanos.steps", events.get(1).path("params").path("logger").asString());
        assertTrue(data(events.get(2)).startsWith("Step 'check-order' (call shop.get-order)"
                + " finished in "), data(events.get(2)));
        assertEquals("Step 'confirm-order' (call shop.get-order) started", data(events.get(3)));
        assertTrue(data(events.get(5)).startsWith("Tool 'ship-order' finished in "),
                data(events.get(5)));
        JsonNode result = events.get(6);
        assertEquals(7, result.path("id").asInt());
        assertEquals("shipped", result.path("result").path("structuredContent")
                .path("status").asString(), result.toString());
    }

    @Test
    void logLevelShouldDropTheLessSevereMessages() throws Exception {
        HttpResponse<String> response = post(callBody("ship-order", "\"info\""), BOTH);

        List<JsonNode> events = events(response.body());
        assertEquals(3, events.size(), response.body());
        assertEquals("Tool 'ship-order' started", data(events.get(0)));
        assertTrue(data(events.get(1)).startsWith("Tool 'ship-order' finished in "));
        assertEquals(7, events.get(2).path("id").asInt());
    }

    @Test
    void progressAndLogMessagesShouldShareTheResponseStream() throws Exception {
        // One notification path (McpNotifications) sets both listeners (#73, #1213)
        String body = callBody("ship-order", "\"info\"").replace(
                "\"io.modelcontextprotocol/logLevel\"", "\"progressToken\":\"p-1\","
                        + "\"io.modelcontextprotocol/logLevel\"");

        HttpResponse<String> response = post(body, BOTH);

        assertTrue(contentType(response).startsWith("text/event-stream"), contentType(response));
        List<JsonNode> events = events(response.body());
        List<String> methods = events.stream().map(e -> e.path("method").asString("")).toList();
        assertEquals(List.of("notifications/message", "notifications/progress",
                "notifications/progress", "notifications/progress", "notifications/message", ""),
                methods, response.body());
        assertEquals("p-1", events.get(1).path("params").path("progressToken").asString());
        assertEquals(2, events.get(3).path("params").path("progress").asInt());
        assertEquals(7, events.get(5).path("id").asInt());
    }

    @Test
    void singleCallToolShouldLogTheCallItself() throws Exception {
        HttpResponse<String> response = post(callBody("order-status", "\"debug\""), BOTH);

        List<JsonNode> events = events(response.body());
        assertEquals(3, events.size(), response.body());
        assertEquals("Tool 'order-status' started", data(events.get(0)));
        assertEquals(7, events.get(2).path("id").asInt());
    }

    @Test
    void callWithoutALogLevelShouldGetPlainJson() throws Exception {
        HttpResponse<String> response = post(callBody("ship-order", null), BOTH);

        assertEquals(200, response.statusCode(), response.body());
        assertTrue(contentType(response).startsWith("application/json"), contentType(response));
        assertFalse(response.body().contains("notifications/message"), response.body());
        assertEquals("shipped", JSON.readTree(response.body()).path("result")
                .path("structuredContent").path("status").asString());
    }

    @Test
    void clientThatDoesNotReadSseShouldGetPlainJson() throws Exception {
        HttpResponse<String> response = post(callBody("ship-order", "\"debug\""),
                "application/json");

        assertTrue(contentType(response).startsWith("application/json"), contentType(response));
        assertFalse(response.body().contains("notifications/message"), response.body());
    }

    @Test
    void logLevelThatIsNoLevelShouldBeRefusedWithInvalidParams() throws Exception {
        HttpResponse<String> response = post(callBody("ship-order", "\"verbose\""), BOTH);

        assertEquals(400, response.statusCode(), response.body());
        JsonNode error = JSON.readTree(response.body()).path("error");
        assertEquals(-32602, error.path("code").asInt(), response.body());
        assertTrue(error.path("message").asString().contains("logLevel"), response.body());
    }

    @Test
    void unknownToolWithALogLevelShouldKeepItsErrorAndStatus() throws Exception {
        HttpResponse<String> withLevel = post(callBody("no-such-tool", "\"debug\""), BOTH);
        HttpResponse<String> without = post(callBody("no-such-tool", null), BOTH);

        assertEquals(without.statusCode(), withLevel.statusCode(), withLevel.body());
        assertEquals(JSON.readTree(without.body()), JSON.readTree(withLevel.body()));
    }

    @Test
    void failedUpstreamShouldBeLoggedWithItsStatusAndNoSecret() throws Exception {
        HttpResponse<String> response = post(callBody("broken-order", "\"debug\""), BOTH);

        List<JsonNode> events = events(response.body());
        List<JsonNode> logs = events.subList(0, events.size() - 1);
        assertTrue(logs.stream().anyMatch(log -> data(log)
                .startsWith("Step 'read-broken' (call shop.get-broken) failed after ")
                && data(log).endsWith(" ms: upstream answered HTTP 500")), logs.toString());
        assertTrue(logs.stream().anyMatch(log -> "error".equals(
                log.path("params").path("level").asString())), logs.toString());
        assertFalse(logs.toString().contains(SECRET), logs.toString());
        assertTrue(events.get(events.size() - 1).path("result").path("isError").asBoolean(),
                response.body());
    }

    @Test
    void streamedCallShouldHoldItsSlotUntilTheToolEnds() throws Exception {
        gate = new CountDownLatch(1);
        adapter = adapter("address: \"127.0.0.1\"\n      port: " + findFreePort()
                + "\n      maxRequestsInProgress: 1");
        adapter.start();
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<Stream<String>> response = client.send(
                    request(callBody("ship-order", "\"debug\""), BOTH),
                    HttpResponse.BodyHandlers.ofLines());
            Iterator<String> lines = response.body().iterator();
            // The tool has started and waits on its upstream: the response has started too
            readUntil(lines, "Tool 'ship-order' started");

            HttpResponse<String> refused = post(callBody("order-status", null), BOTH);
            assertEquals(503, refused.statusCode(), refused.body());

            gate.countDown();
            while (lines.hasNext()) {
                lines.next();
            }
        }
        gate = null;
        assertEquals(200, awaitAdmitted().statusCode(), "the slot is given back once the tool ends");
    }

    @Test
    void stdioShouldWriteTheLogMessagesBeforeTheResponse() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String input = callBody("ship-order", "\"info\"") + "\n";

        new StdioJsonRpcHandler(new ProtocolDispatcher(adapter("transport: \"stdio\"")),
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), out).run();

        List<JsonNode> lines = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\\R")) {
            if (!line.isBlank()) {
                lines.add(JSON.readTree(line));
            }
        }
        assertEquals(3, lines.size(), out.toString(StandardCharsets.UTF_8));
        assertEquals("notifications/message", lines.get(0).path("method").asString());
        assertEquals("notifications/message", lines.get(1).path("method").asString());
        assertEquals(7, lines.get(2).path("id").asInt());
    }

    @Test
    void stdioCallWithoutALogLevelShouldWriteTheResponseOnly() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String input = callBody("ship-order", null) + "\n";

        new StdioJsonRpcHandler(new ProtocolDispatcher(adapter("transport: \"stdio\"")),
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), out).run();

        String written = out.toString(StandardCharsets.UTF_8).trim();
        assertFalse(written.contains("notifications/message"), written);
        assertEquals(7, JSON.readTree(written).path("id").asInt());
    }

    @Test
    void discoverShouldAdvertiseLogging() throws Exception {
        ProtocolDispatcher dispatcher = new ProtocolDispatcher(adapter("transport: \"stdio\""));

        JsonNode result = dispatcher.dispatch(JSON.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,"
                + "\"method\":\"" + ServerDiscoverHandler.METHOD_NAME + "\",\"params\":{"
                + "\"_meta\":{\"io.modelcontextprotocol/clientCapabilities\":{},"
                + "\"io.modelcontextprotocol/protocolVersion\":\""
                + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\"}}}")).responseBody();

        assertTrue(result.path("result").path("capabilities").path("logging").isObject(),
                result.toString());
    }

    @Test
    void setLevelShouldStayAMethodThatDoesNotExist() throws Exception {
        // MCP 2026-07-28 removed logging/setLevel: the level is per request. A client written for
        // an earlier revision may send it on seeing the logging capability, and must be told the
        // method does not exist (-32601, HTTP 404), not have it half work
        post(callBody("order-status", null), BOTH);
        HttpRequest setLevel = HttpRequest.newBuilder(URI.create(
                "http://127.0.0.1:" + adapter.getMcpServerSpec().getPort() + "/"))
                .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":3,"
                        + "\"method\":\"logging/setLevel\",\"params\":{\"level\":\"debug\","
                        + "\"_meta\":{\"io.modelcontextprotocol/clientCapabilities\":{},"
                        + "\"io.modelcontextprotocol/protocolVersion\":\""
                        + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\"}}}"))
                .header("Content-Type", "application/json")
                .header("Accept", BOTH)
                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .header("Mcp-Method", "logging/setLevel")
                .build();

        HttpResponse<String> response;
        try (HttpClient client = HttpClient.newHttpClient()) {
            response = client.send(setLevel, HttpResponse.BodyHandlers.ofString());
        }

        assertEquals(404, response.statusCode(), response.body());
        JsonNode body = JSON.readTree(response.body());
        assertEquals(-32601, body.path("error").path("code").asInt(), response.body());
        assertEquals(3, body.path("id").asInt());
    }

    private HttpResponse<String> post(String body, String accept) throws Exception {
        if (adapter == null) {
            adapter = adapter("address: \"127.0.0.1\"\n      port: " + findFreePort());
            adapter.start();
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

    /** Reads SSE lines until the log message {@code text}. */
    private static void readUntil(Iterator<String> lines, String text) {
        while (lines.hasNext()) {
            String line = lines.next();
            if (line.startsWith("data:")
                    && text.equals(data(JSON.readTree(line.substring(5).trim())))) {
                return;
            }
        }
        throw new AssertionError("no log message " + text);
    }

    private static String contentType(HttpResponse<?> response) {
        return response.headers().firstValue("Content-Type").orElse("");
    }

    private static String data(JsonNode notification) {
        return notification.path("params").path("data").asString();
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

    /** A {@code tools/call} of {@code tool}, with {@code level} (JSON) when not {@code null}. */
    private static String callBody(String tool, String level) {
        return "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"" + tool + "\",\"arguments\":{},"
                + "\"_meta\":{\"io.modelcontextprotocol/clientCapabilities\":{},"
                + "\"io.modelcontextprotocol/protocolVersion\":\""
                + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\""
                + (level != null ? ",\"io.modelcontextprotocol/logLevel\":" + level : "")
                + "}}}";
    }

    /**
     * An MCP server with a two-step tool, a single-call tool and a tool whose step fails, on the
     * given transport. The upstream key goes in the query of every call.
     */
    private McpServerAdapter adapter(String transportYaml) throws Exception {
        String yaml = """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: "http"
                      namespace: "shop"
                      baseUri: "http://127.0.0.1:%d"
                      inputParameters:
                        api_key:
                          in: "query"
                          value: "%s"
                      resources:
                        order:
                          path: "/orders/42"
                          operations:
                            get-order:
                              method: "GET"
                        broken:
                          path: "/orders/broken"
                          operations:
                            get-broken:
                              method: "GET"
                  exposes:
                    - type: "mcp"
                      %s
                      namespace: "logging-test-mcp"
                      description: "MCP server for the logging tests"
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
                        broken-order:
                          description: "Reads an order whose upstream fails"
                          steps:
                            - name: "read-broken"
                              type: "call"
                              what: "shop.get-broken"
                          mappings:
                            - target: "status"
                              value: "$.read-broken.status"
                          outputParameters:
                            status:
                              type: "string"
                """.formatted(VersionHelper.getSchemaVersion(), upstreamPort, SECRET,
                transportYaml);
        IkanosSpec spec = YAML.readValue(yaml, IkanosSpec.class);
        return (McpServerAdapter) Capability.builder().spec(spec).build()
                .getServerAdapters().get(0);
    }

    private static int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
