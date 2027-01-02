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
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

import io.ikanos.Capability;
import io.ikanos.durable.store.EventLog;
import io.ikanos.durable.store.LoggedEvent;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A polled source starts flows from the items an upstream lists after its checkpointed cursor
 * (plan item 17), a failed flow is tried again and then kept as a dead letter, which the control
 * port lists and replays (plan item 30).
 */
class CheckSourcesIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String DEPARTED = "voyages.ship-departed";
    private static final String SEALING_KEY = java.util.Base64.getEncoder().encodeToString(
            new byte[16]);

    @TempDir
    Path folder;

    private final HttpClient client = HttpClient.newHttpClient();
    private final List<HttpServer> servers = new ArrayList<>();
    /** The changes the registry lists, each {@code {"id": "cN", "imo": ...}}. */
    private final List<ObjectNode> changes = new CopyOnWriteArrayList<>();
    private final AtomicBoolean shipsDown = new AtomicBoolean();
    private final AtomicInteger shipCalls = new AtomicInteger();
    private final AtomicInteger changesCalls = new AtomicInteger();
    private Capability capability;
    /** A second capability, reading the first one's events as an upstream MCP source. */
    private Capability consumer;
    private int upstreamPort;
    private int controlPort;

    @AfterEach
    void stop() throws Exception {
        if (consumer != null) {
            consumer.stop();
        }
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

    /**
     * The registry: {@code /api/changes?since=cN} lists the changes after {@code cN} and the
     * last one's ID as {@code next}; {@code /api/ships} answers a record, or 503 while down.
     */
    private int upstream() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/changes", exchange -> {
            changesCalls.incrementAndGet();
            String query = exchange.getRequestURI().getQuery();
            String since = query == null || !query.startsWith("since=") ? ""
                    : query.substring("since=".length());
            ObjectNode answer = JSON.createObjectNode();
            ArrayNode listed = answer.putArray("changes");
            boolean after = since.isEmpty();
            String next = since;
            for (ObjectNode change : changes) {
                if (after) {
                    listed.add(change);
                    next = change.path("id").asString();
                } else if (change.path("id").asString().equals(since)) {
                    after = true;
                }
            }
            answer.put("next", next);
            send(exchange, 200, JSON.writeValueAsBytes(answer));
        });
        server.createContext("/api/ships", exchange -> {
            shipCalls.incrementAndGet();
            if (shipsDown.get()) {
                send(exchange, 503, new byte[0]);
                return;
            }
            send(exchange, 200, "{\"vessel_name\":\"Ever Given\"}".getBytes(
                    StandardCharsets.UTF_8));
        });
        server.start();
        servers.add(server);
        return server.getAddress().getPort();
    }

    private static void send(com.sun.net.httpserver.HttpExchange exchange, int status,
            byte[] body) throws IOException {
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private void change(String id, String imo) {
        ObjectNode change = JSON.createObjectNode();
        change.put("id", id);
        if (imo != null) {
            change.put("imo", imo);
        }
        changes.add(change);
    }

    /** Whether the flow is a single {@code call}, with no steps. */
    private boolean singleCall;

    /** An MCP adapter serving the departures, when a test reads them upstream. */
    private String exposedMcp = "";

    private Capability load(String durability) throws Exception {
        String yaml = """
                ikanos: "%s"
                info:
                  title: Voyages
                  description: Departures read from the registry's change feed
                capability:
                  consumes:
                    - type: http
                      namespace: registry
                      baseUri: "http://127.0.0.1:%d/api"
                      resources:
                        changes:
                          path: /changes
                          operations:
                            list-changes:
                              method: GET
                              inputParameters:
                                since: { in: query }
                        ships:
                          path: /ships
                          operations:
                            get-ship:
                              method: GET
                      events:
                        ship-changed:
                          description: A ship's record changed
                          delivery:
                            type: poll
                            call: registry.list-changes
                            with: { since: "{{cursor}}" }
                            items: "$.changes"
                            cursor: "$.next"
                            intervalMs: 1000
                          eventId: "$.item.id"
                          outputParameters:
                            imo: { type: string, required: true, mapping: "$.item.imo" }
                          onFailure:
                            retry: { maxAttempts: 2, initialDelayMs: 10 }
                            deadLetter: store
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
                            event: registry.ship-changed
                            with: { imo: "$.data.imo" }
                          inputParameters:
                            imo: { type: string, description: The ship, required: true }
                          steps:
                            - name: ship
                              type: call
                              what: registry.get-ship
                            - name: publish
                              type: emit
                              event: voyages.ship-departed
                              with: { imo: "{{imo}}" }
                  exposes:
                %s    - type: control
                      address: localhost
                      port: %d
                %s
                """.formatted(VersionHelper.getSchemaVersion(), upstreamPort, exposedMcp,
                controlPort, durability);
        if (singleCall) {
            String steps = """
                          steps:
                            - name: ship
                              type: call
                              what: registry.get-ship
                            - name: publish
                              type: emit
                              event: voyages.ship-departed
                              with: { imo: "{{imo}}" }
                    """.indent(4);
            assertTrue(yaml.contains(steps), yaml);
            yaml = yaml.replace(steps, "          call: registry.get-ship\n");
        }
        return new Capability(IkanosMappers.yaml().readValue(yaml, IkanosSpec.class));
    }

    private String local() {
        return "      durability:\n        mode: local\n        store:\n          path: \""
                + folder.resolve("store").toString().replace('\\', '/')
                + "\"\n        sealingKey: \"" + SEALING_KEY + "\"\n";
    }

    private void start(String durability) throws Exception {
        if (upstreamPort == 0) {
            upstreamPort = upstream();
            controlPort = freePort();
        }
        capability = load(durability);
        capability.start();
    }

    private void restart(String durability) throws Exception {
        capability.stop();
        capability = null;
        start(durability);
    }

    private List<String> departed() {
        EventLog log = capability.getEvents().log();
        List<String> imos = new ArrayList<>();
        for (LoggedEvent logged : log.read(Set.of(DEPARTED), 0, 100).events()) {
            imos.add(EventEnvelope.of(logged).data().path("imo").asString());
        }
        return imos;
    }

    private static void await(BooleanSupplier condition, String what) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        assertTrue(condition.getAsBoolean(), what);
    }

    /** Waits until the source's first poll is over: its second call has come. */
    private void awaitFirstPoll() throws Exception {
        int before = changesCalls.get();
        await(() -> changesCalls.get() >= before + 2, "the first poll");
    }

    private HttpResponse<String> control(String method, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + controlPort + path))
                .method(method, HttpRequest.BodyPublishers.noBody())
                .header("Accept", "application/json").build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode deadLetters() throws Exception {
        HttpResponse<String> response = control("GET", "/events/dead-letters");
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body()).path("deadLetters");
    }

    @Test
    void pollSourceShouldStartFlowsFromTheItemsAfterItsCursorAcrossARestart()
            throws Exception {
        change("c1", "IMO1");
        start(local());
        // From latest: what the registry listed before the first poll starts nothing
        awaitFirstPoll();
        assertEquals(0, shipCalls.get());

        change("c2", "IMO2");
        await(() -> departed().contains("IMO2"), "IMO2 departed");
        assertEquals(List.of("IMO2"), departed());

        restart(local());
        change("c3", "IMO3");
        await(() -> departed().contains("IMO3"), "IMO3 departed");
        Thread.sleep(1_500);
        // The checkpoint survived: c2 did not start its flow again
        assertEquals(List.of("IMO2", "IMO3"), departed());
    }

    @Test
    void failedFlowShouldBeTriedAgainThenKeptAsADeadLetterAndReplayed() throws Exception {
        start(local());
        awaitFirstPoll();
        shipsDown.set(true);

        change("c1", "IMO1");
        await(() -> shipCalls.get() >= 2, "two attempts");
        JsonNode letters = null;
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < deadline) {
            letters = deadLetters();
            if (letters.size() == 1) {
                break;
            }
            Thread.sleep(100);
        }
        assertEquals(1, letters.size(), String.valueOf(letters));
        JsonNode letter = letters.get(0);
        assertEquals("flow", letter.path("kind").asString(), letter.toString());
        assertEquals("voyages.record-departure", letter.path("flow").asString());
        assertTrue(letter.path("failure").path("message").asString()
                .startsWith("After 2 attempts"), letter.toString());
        assertEquals(2, shipCalls.get());
        assertTrue(departed().isEmpty());

        shipsDown.set(false);
        String id = letter.path("id").asString();
        HttpResponse<String> replayed = control("POST", "/events/dead-letters/"
                + java.net.URLEncoder.encode(id, StandardCharsets.UTF_8));
        assertEquals(202, replayed.statusCode(), replayed.body());
        await(() -> departed().contains("IMO1"), "IMO1 departed after the replay");
        // Replayed once: no longer listed, and not replayed again
        assertEquals(0, deadLetters().size());
        assertEquals(404, control("POST", "/events/dead-letters/"
                + java.net.URLEncoder.encode(id, StandardCharsets.UTF_8)).statusCode());
    }

    @Test
    void failedSingleCallShouldBeTriedAgainThenKeptAsADeadLetterAndReplayed() throws Exception {
        singleCall = true;
        start(local());
        awaitFirstPoll();
        shipsDown.set(true);

        change("c1", "IMO1");
        await(() -> !deadLettersNow().isEmpty(), "a dead letter");

        assertEquals(2, shipCalls.get());
        JsonNode letter = deadLetters().get(0);
        assertEquals("voyages.record-departure", letter.path("flow").asString());
        assertEquals("After 2 attempts: Call to 'registry.get-ship' failed with HTTP 503",
                letter.path("failure").path("message").asString());

        shipsDown.set(false);
        assertEquals(202, control("POST", "/events/dead-letters/" + java.net.URLEncoder.encode(
                letter.path("id").asString(), StandardCharsets.UTF_8)).statusCode());
        await(() -> shipCalls.get() == 3, "the replayed call");
        assertEquals(0, deadLetters().size());
    }

    private JsonNode deadLettersNow() {
        try {
            return deadLetters();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void itemThatDoesNotFitShouldBeKeptAsADeadLetterAndRefusedOnReplay() throws Exception {
        start(local());
        awaitFirstPoll();

        change("c1", null);
        change("c2", "IMO2");
        await(() -> departed().contains("IMO2"), "IMO2 departed");
        JsonNode letters = deadLetters();
        assertEquals(1, letters.size(), letters.toString());
        JsonNode letter = letters.get(0);
        assertEquals("payload", letter.path("kind").asString(), letter.toString());
        assertEquals("registry.ship-changed", letter.path("source").asString());
        assertEquals("c1", letter.path("delivery").path("item").path("id").asString());

        String id = java.net.URLEncoder.encode(letter.path("id").asString(),
                StandardCharsets.UTF_8);
        assertEquals(200, control("GET", "/events/dead-letters/" + id).statusCode());
        // Still missing its required field: it cannot be replayed
        assertEquals(409, control("POST", "/events/dead-letters/" + id).statusCode());
        assertEquals(404, control("POST", "/events/dead-letters/unknown").statusCode());
    }

    @Test
    void pollSourceUnderNoneShouldKeepDeadLettersInMemory() throws Exception {
        start("");
        awaitFirstPoll();
        shipsDown.set(true);

        change("c1", "IMO1");
        await(() -> {
            try {
                return deadLetters().size() == 1;
            } catch (Exception e) {
                return false;
            }
        }, "a dead letter");
        assertEquals(2, shipCalls.get());
    }

    /**
     * The fleet: reads the voyages capability's departures as an upstream MCP source, over
     * {@code events/stream} (plan items 16 and 18), and records each as a sighting.
     */
    private Capability fleet(int mcpPort) throws Exception {
        String yaml = """
                ikanos: "%s"
                info:
                  title: Fleet
                  description: Sightings of the departures the voyages capability serves
                capability:
                  consumes:
                    - type: mcp
                      namespace: shipyard
                      endpoint: "http://127.0.0.1:%d/"
                      discovery: off
                      tools:
                        unused: { description: Never called }
                      events:
                        departures:
                          description: A ship left its berth, upstream
                          delivery:
                            type: mcp
                            event: shipyard.departures
                  aggregates:
                    - title: Fleet
                      namespace: fleet
                      events:
                        ship-seen:
                          description: A ship was seen leaving
                          outputParameters:
                            imo: { type: string, required: true }
                      flows:
                        record-sighting:
                          description: Records a sighting
                          on:
                            event: shipyard.departures
                            with: { imo: "$.data.imo" }
                          inputParameters:
                            imo: { type: string, description: The ship, required: true }
                          steps:
                            - name: publish
                              type: emit
                              event: fleet.ship-seen
                              with: { imo: "{{imo}}" }
                  exposes:
                    - type: control
                      address: localhost
                      port: 0
                      durability:
                        mode: memory
                """.formatted(VersionHelper.getSchemaVersion(), mcpPort);
        return new Capability(IkanosMappers.yaml().readValue(yaml, IkanosSpec.class));
    }

    private List<String> seen() {
        List<String> imos = new ArrayList<>();
        for (LoggedEvent logged : consumer.getEvents().log().read(Set.of("fleet.ship-seen"), 0,
                100).events()) {
            imos.add(EventEnvelope.of(logged).data().path("imo").asString());
        }
        return imos;
    }

    @Test
    void upstreamMcpSourceShouldStartFlowsFromTheEventsAnotherCapabilityServes()
            throws Exception {
        int mcpPort = freePort();
        exposedMcp = """
                    - type: mcp
                      namespace: shipyard
                      address: localhost
                      port: %d
                      events:
                        departures:
                          ref: voyages.ship-departed
                """.formatted(mcpPort);
        start("      durability:\n        mode: memory\n");
        // Both read from now: a change before the first poll departs nowhere, and a departure
        // before the fleet's first checkpoint, that of its subscription, is never seen
        awaitFirstPoll();
        consumer = fleet(mcpPort);
        consumer.start();
        await(() -> consumer.getEvents().checkpoints().read("shipyard.departures").isPresent(),
                "the fleet subscribed");

        change("c1", "IMO1");
        await(() -> departed().contains("IMO1"), "IMO1 departed");
        await(() -> seen().contains("IMO1"), "IMO1 seen upstream");
        change("c2", "IMO2");
        await(() -> seen().contains("IMO2"), "IMO2 seen upstream");
        assertEquals(List.of("IMO1", "IMO2"), seen());
    }
}
