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
package io.ikanos.engine.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

import io.ikanos.Capability;
import io.ikanos.durable.store.StoredSubscription;
import io.ikanos.durable.store.SubscriptionStore;
import io.ikanos.engine.exposes.mcp.ProtocolDispatcher;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * An MCP adapter serves its exposed events (plan items 7, 8, 35): {@code events/list} describes
 * them, {@code events/poll} reads them from the event log, filtered per subscriber, and a
 * webhook subscription delivers them; a direct route's enrichment steps feed its mappings.
 */
class EventsServingIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final byte[] KEY = "a-webhook-key-of-32-bytes-length".getBytes(
            StandardCharsets.UTF_8);
    private static final String SECRET = "whsec_" + Base64.getEncoder().encodeToString(KEY);
    private static final String SEALING_KEY = Base64.getEncoder().encodeToString(new byte[16]);
    private static final String ORIGINS_PROPERTY = "ikanos.events.callbackOrigins";

    @TempDir
    Path folder;

    private final HttpClient client = HttpClient.newHttpClient();
    private final List<HttpServer> servers = new ArrayList<>();
    private final AtomicBoolean upstreamDown = new AtomicBoolean();
    private Capability capability;
    private String mcpUrl;
    private int nextId = 1;

    @AfterEach
    void stop() throws Exception {
        System.clearProperty(ORIGINS_PROPERTY);
        if (capability != null) {
            capability.stop();
        }
        servers.forEach(server -> server.stop(0));
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** The registry upstream: any GET answers the ship's record. */
    private int upstream() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            if (upstreamDown.get()) {
                exchange.sendResponseHeaders(503, -1);
                exchange.close();
                return;
            }
            byte[] body = "{\"vessel_name\":\"Ever Given\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        servers.add(server);
        return server.getAddress().getPort();
    }

    /** A webhook receiver: echoes a verification challenge, records each delivery. */
    private int receiver(List<JsonNode> received) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            JsonNode body = JSON.readTree(exchange.getRequestBody().readAllBytes());
            byte[] answer = new byte[0];
            if (body.has("challenge")) {
                answer = JSON.writeValueAsBytes(Map.of("challenge",
                        body.path("challenge").asString()));
            } else {
                received.add(body);
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, answer.length == 0 ? -1 : answer.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(answer);
            }
        });
        server.start();
        servers.add(server);
        return server.getAddress().getPort();
    }

    private Capability load(String durability, int hookPort, int mcpPort, int upstreamPort)
            throws Exception {
        Path secrets = folder.resolve("hooks.yaml");
        Files.writeString(secrets, "HOOK_SECRET: \"" + SECRET + "\"\n");
        String yaml = """
                ikanos: "%s"
                info:
                  title: Voyages
                  description: Departures reported by the registry
                capability:
                  binds:
                    - namespace: hooks
                      location: "%s"
                      keys:
                        HOOK_SECRET: HOOK_SECRET
                  consumes:
                    - type: http
                      namespace: registry
                      baseUri: "http://127.0.0.1:%d/api"
                      resources:
                        ships:
                          path: /ships
                          operations:
                            get-ship:
                              method: GET
                      webhooks:
                        port: %d
                        path: /registry
                        verification:
                          secrets: ["{{HOOK_SECRET}}"]
                      events:
                        ship-status-changed:
                          description: A ship's status changed
                          delivery:
                            type: webhook
                          eventId: "$.body.delivery_id"
                          timestamp: "$.body.changed_at"
                          outputParameters:
                            imo: { type: string, mapping: "$.body.imo_number" }
                            newStatus: { type: string, mapping: "$.body.operational_status" }
                  aggregates:
                    - title: Voyages
                      namespace: voyages
                      events:
                        ship-departed:
                          description: A ship left its berth
                          outputParameters:
                            imo: { type: string, required: true }
                      flows:
                        record-departure:
                          description: Records a departure
                          on:
                            event: registry.ship-status-changed
                            when: "data.newStatus == 'departed'"
                            with: { imo: "$.data.imo" }
                          inputParameters:
                            imo: { type: string, description: The ship, required: true }
                          steps:
                            - name: publish
                              type: emit
                              event: voyages.ship-departed
                              with: { imo: "{{imo}}" }
                  exposes:
                    - type: mcp
                      namespace: shipyard
                      address: localhost
                      port: %d
                      trust:
                        mode: forwarded
                        agentIdentityHeader: X-Agent-Id
                        trustedNetworks: ["127.0.0.0/8", "::1/128"]
                      events:
                        departures:
                          ref: voyages.ship-departed
                          inputParameters:
                            imo: { type: string, description: Only this ship }
                          filter: "!has(args.imo) || data.imo == args.imo"
                        status-changes:
                          description: A ship's status changed, with its name
                          source: registry.ship-status-changed
                          steps:
                            - name: ship
                              type: call
                              what: registry.get-ship
                          mappings:
                            - { target: vessel, value: "$.ship.vessel_name" }
                            - { target: status, value: "$.data.newStatus" }
                          outputParameters:
                            vessel: { type: string }
                            status: { type: string }
                    - type: control
                      address: localhost
                      port: 0
                %s
                """.formatted(VersionHelper.getSchemaVersion(), secrets.toUri(), upstreamPort,
                hookPort, mcpPort, durability);
        mcpUrl = "http://127.0.0.1:" + mcpPort + "/";
        return new Capability(IkanosMappers.yaml().readValue(yaml, IkanosSpec.class));
    }

    private String local(Path store) {
        return "      durability:\n        mode: local\n        store:\n          path: \""
                + store.toString().replace('\\', '/') + "\"\n        sealingKey: \""
                + SEALING_KEY + "\"\n";
    }

    private void start(String durability) throws Exception {
        capability = load(durability, freePort(), freePort(), upstream());
        capability.start();
    }

    private int hookPort() {
        return capability.getSpec().getCapability().getConsumes().get(0).getWebhooks().getPort();
    }

    /** Sends a JSON-RPC request; answers its whole response. */
    private JsonNode rpc(String method, String name, ObjectNode params, String agent)
            throws Exception {
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities");
        ObjectNode body = JSON.createObjectNode();
        body.put("jsonrpc", "2.0");
        body.put("id", nextId++);
        body.put("method", method);
        body.set("params", params);
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(mcpUrl))
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .header("Mcp-Method", method);
        if (name != null) {
            request.header("Mcp-Name", name);
        }
        if (agent != null) {
            request.header("X-Agent-Id", agent);
        }
        HttpResponse<String> response = client.send(request.build(),
                HttpResponse.BodyHandlers.ofString());
        return JSON.readTree(response.body());
    }

    private JsonNode result(JsonNode response) {
        assertFalse(response.path("result").isMissingNode(), response.toString());
        return response.path("result");
    }

    private JsonNode poll(String name, String cursor, Map<String, Object> arguments)
            throws Exception {
        ObjectNode params = JSON.createObjectNode().put("name", name);
        if (cursor != null) {
            params.put("cursor", cursor);
        }
        params.set("arguments", JSON.valueToTree(arguments));
        return result(rpc("events/poll", name, params, null));
    }

    private HttpResponse<String> deliver(String id, String imo, String status) throws Exception {
        String body = "{\"delivery_id\":\"" + id + "\",\"imo_number\":\"" + imo
                + "\",\"operational_status\":\"" + status
                + "\",\"changed_at\":\"2026-12-21T08:00:00Z\"}";
        String timestamp = Long.toString(Instant.now().getEpochSecond());
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(KEY, "HmacSHA256"));
        String signature = Base64.getEncoder().encodeToString(mac.doFinal(
                (id + "." + timestamp + "." + body).getBytes(StandardCharsets.UTF_8)));
        return client.send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + hookPort() + "/registry"))
                .header("webhook-id", id)
                .header("webhook-timestamp", timestamp)
                .header("webhook-signature", "v1," + signature)
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /** Polls until {@code count} events are read past {@code cursor}. */
    private JsonNode awaitPoll(String name, String cursor, Map<String, Object> arguments,
            int count) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        JsonNode page = poll(name, cursor, arguments);
        while (page.path("events").size() < count && System.nanoTime() < deadline) {
            Thread.sleep(100);
            page = poll(name, cursor, arguments);
        }
        return page;
    }

    private static List<String> delivery(JsonNode type) {
        List<String> modes = new ArrayList<>();
        type.path("delivery").forEach(mode -> modes.add(mode.asString()));
        return modes;
    }

    @Test
    void eventsListShouldDescribeEachExposedEventWithWebhooksOnADurableStore()
            throws Exception {
        start(local(folder.resolve("store")));

        JsonNode discover = result(rpc("server/discover", null, JSON.createObjectNode(), null));
        assertTrue(discover.toString().contains("\"io.modelcontextprotocol/events\""),
                discover.toString());
        // Webhooks are offered to a caller with a principal only
        assertFalse(delivery(result(rpc("events/list", null, JSON.createObjectNode(), null))
                .path("events").get(0)).contains("webhook"));
        JsonNode list = result(rpc("events/list", null, JSON.createObjectNode(), "agent-7"));

        JsonNode departures = list.path("events").get(0);
        assertEquals("shipyard.departures", departures.path("name").asString(), list.toString());
        assertEquals("A ship left its berth", departures.path("description").asString());
        assertEquals("string", departures.path("inputSchema").path("properties").path("imo")
                .path("type").asString(), departures.toString());
        assertEquals(List.of("imo"), JSON.convertValue(departures.path("payloadSchema")
                .path("required"), List.class), departures.toString());
        assertTrue(delivery(departures).contains("webhook"), departures.toString());
        JsonNode changes = list.path("events").get(1);
        assertEquals("shipyard.status-changes", changes.path("name").asString());
        assertTrue(changes.path("payloadSchema").path("properties").has("vessel"),
                changes.toString());
    }

    @Test
    void eventsListShouldOfferNoWebhooksUnderNone() throws Exception {
        start("");

        JsonNode list = result(rpc("events/list", null, JSON.createObjectNode(), "agent-7"));

        List<String> modes = delivery(list.path("events").get(0));
        assertTrue(modes.contains("poll"), modes.toString());
        assertFalse(modes.contains("webhook"), modes.toString());
    }

    @Test
    void pollShouldReadEachSubscribersEventsFromTheLog() throws Exception {
        start(local(folder.resolve("store")));
        String departures = "shipyard.departures";
        String changes = "shipyard.status-changes";
        // From now: nothing yet, and a cursor to read on from
        JsonNode first = poll(departures, null, Map.of());
        assertEquals(0, first.path("events").size(), first.toString());
        String cursor = first.path("cursor").asString();
        String changesCursor = poll(changes, null, Map.of()).path("cursor").asString();

        assertEquals(204, deliver("d-1", "IMO1", "departed").statusCode());

        JsonNode page = awaitPoll(departures, cursor, Map.of(), 1);
        assertEquals(1, page.path("events").size(), page.toString());
        JsonNode event = page.path("events").get(0);
        assertEquals("IMO1", event.path("data").path("imo").asString(), event.toString());
        assertEquals(departures, event.path("name").asString(), event.toString());
        assertFalse(page.path("truncated").asBoolean(), page.toString());
        // Another subscriber's filter drops it
        assertEquals(0, poll(departures, cursor, Map.of("imo", "IMO2")).path("events").size());
        assertEquals(1, poll(departures, cursor, Map.of("imo", "IMO1")).path("events").size());

        // The direct route enriched it with the upstream record
        JsonNode changed = awaitPoll(changes, changesCursor, Map.of(), 1).path("events").get(0);
        assertEquals("Ever Given", changed.path("data").path("vessel").asString(),
                changed.toString());
        assertEquals("departed", changed.path("data").path("status").asString());

        // A cursor this log never gave reads as a gap from its start
        JsonNode foreign = poll(departures, "m0123.1", Map.of());
        assertTrue(foreign.path("truncated").asBoolean(), foreign.toString());
        assertEquals(1, foreign.path("events").size(), foreign.toString());
    }

    @Test
    void streamShouldConfirmTheSubscriptionThenSendEachEvent() throws Exception {
        start(local(folder.resolve("store")));
        String name = "shipyard.departures";
        ObjectNode params = JSON.createObjectNode().put("name", name);
        params.putObject("arguments");
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities");
        ObjectNode body = JSON.createObjectNode();
        body.put("jsonrpc", "2.0");
        body.put("id", nextId++);
        body.put("method", "events/stream");
        body.set("params", params);
        List<String> lines = new CopyOnWriteArrayList<>();
        HttpResponse<java.util.stream.Stream<String>> response = client.send(
                HttpRequest.newBuilder(URI.create(mcpUrl))
                        .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json, text/event-stream")
                        .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                        .header("Mcp-Method", "events/stream")
                        .header("Mcp-Name", name).build(),
                HttpResponse.BodyHandlers.ofLines());
        assertEquals(200, response.statusCode());
        Thread reader = Thread.ofVirtual().start(() -> {
            try (java.util.stream.Stream<String> stream = response.body()) {
                stream.forEach(lines::add);
            } catch (RuntimeException e) {
                // Closed by the test
            }
        });
        try {
            awaitLine(lines, "notifications/events/active");

            assertEquals(204, deliver("d-1", "IMO1", "departed").statusCode());

            String event = awaitLine(lines, "notifications/events/event");
            assertTrue(event.contains("\"IMO1\""), event);
            assertTrue(event.contains(name), event);
            assertTrue(lines.indexOf(awaitLine(lines, "notifications/events/active"))
                    < lines.indexOf(event), lines.toString());
        } finally {
            reader.interrupt();
        }
    }

    /** Waits for a line of the stream that names {@code method}. */
    private static String awaitLine(List<String> lines, String method) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < deadline) {
            for (String line : lines) {
                if (line.contains("\"" + method + "\"")) {
                    return line;
                }
            }
            Thread.sleep(50);
        }
        throw new AssertionError("No " + method + " in " + lines);
    }

    @Test
    void requestWhoseMcpNameDiffersFromItsEventShouldFailWithHeaderMismatch()
            throws Exception {
        start("");
        ObjectNode params = JSON.createObjectNode().put("name", "shipyard.departures");
        params.putObject("arguments");

        JsonNode response = rpc("events/poll", "shipyard.status-changes", params, null);

        assertEquals(-32020, response.path("error").path("code").asInt(), response.toString());
    }

    @Test
    void webhookSubscriptionShouldDeliverToAnAllowedLocalReceiver() throws Exception {
        List<JsonNode> received = new CopyOnWriteArrayList<>();
        int port = receiver(received);
        System.setProperty(ORIGINS_PROPERTY, "http://127.0.0.1:" + port);
        start(local(folder.resolve("store")));
        String name = "shipyard.departures";
        ObjectNode params = JSON.createObjectNode().put("name", name);
        params.putObject("delivery").put("mode", "webhook")
                .put("url", "http://127.0.0.1:" + port + "/hook").put("secret", SECRET);

        // A webhook subscription needs a principal: a caller nobody names is refused
        JsonNode refused = rpc("events/subscribe", name, params.deepCopy(), null);
        assertEquals(-32024, refused.path("error").path("code").asInt(), refused.toString());

        JsonNode subscribed = result(rpc("events/subscribe", name, params, "agent-7"));
        assertFalse(subscribed.path("id").asString().isEmpty(), subscribed.toString());

        assertEquals(204, deliver("d-2", "IMO2", "departed").statusCode());
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (received.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        assertEquals(1, received.size(), received.toString());
        JsonNode delivered = received.get(0);
        assertEquals("IMO2", delivered.path("data").path("imo").asString(),
                delivered.toString());
    }

    @Test
    void deliveryShouldStartItsFlowsThenAnswer500WhenAnEnrichmentStepFails() throws Exception {
        start(local(folder.resolve("store")));
        String departures = "shipyard.departures";
        String changes = "shipyard.status-changes";
        String cursor = poll(departures, null, Map.of()).path("cursor").asString();
        String changesCursor = poll(changes, null, Map.of()).path("cursor").asString();
        upstreamDown.set(true);

        assertEquals(500, deliver("d-3", "IMO3", "departed").statusCode());

        // The flow started: its contract event is served
        assertEquals(1, awaitPoll(departures, cursor, Map.of(), 1).path("events").size());
        assertEquals(0, poll(changes, changesCursor, Map.of()).path("events").size());
        // The redelivery publishes the enriched event, and starts no second flow
        upstreamDown.set(false);
        assertEquals(204, deliver("d-3", "IMO3", "departed").statusCode());
        assertEquals(1, awaitPoll(changes, changesCursor, Map.of(), 1).path("events").size());
        Thread.sleep(700);
        assertEquals(1, poll(departures, cursor, Map.of()).path("events").size());
    }

    @Test
    void pruneShouldDropExpiredWebhookSubscriptions() throws Exception {
        start(local(folder.resolve("store")));
        SubscriptionStore store = capability.getDurability().subscriptions();
        store.put(new StoredSubscription("gone", "shipyard.departures", new byte[] {1},
                Instant.now().minusSeconds(1), Instant.now().minusSeconds(60)));
        store.put(new StoredSubscription("kept", "shipyard.departures", new byte[] {1},
                Instant.now().plusSeconds(600), Instant.now()));

        capability.getEvents().prune();

        assertTrue(store.get("gone").isEmpty());
        assertTrue(store.get("kept").isPresent());
    }
}
