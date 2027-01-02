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
import java.util.Base64;
import java.util.List;
import java.util.function.BooleanSupplier;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.ikanos.Capability;
import io.ikanos.durable.store.ExecutionStatus;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The operator surface of MCP Events (plan item 25) on a capability under {@code local}: the
 * control port's views of sources, subscriptions, waits and buffers, and the purge of ended
 * waits and of buffers no trigger keeps any more.
 */
class EventOperationsIntegrationTest {

    private static final byte[] KEY = "a-webhook-key-of-32-bytes-length".getBytes(
            StandardCharsets.UTF_8);
    private static final String SECRET = "whsec_" + Base64.getEncoder().encodeToString(KEY);
    private static final String SEALING_KEY = Base64.getEncoder().encodeToString(new byte[16]);
    private static final ObjectMapper JSON = IkanosMappers.json();

    /** The flow that waits for a departed ship's arrival. */
    private static final String FOLLOW_VOYAGE = """
                        follow-voyage:
                          description: Follows a departed ship until it arrives
                          on:
                            event: registry.ship-status-changed
                            when: "data.newStatus == 'departed'"
                            with: { imo: "$.data.imo" }
                          inputParameters:
                            imo: { type: string, description: The ship, required: true }
                          steps:
                            - name: wait-arrival
                              type: await
                              event: registry.ship-status-changed
                              match: "event.data.imo == imo && event.data.newStatus == 'arrived'"
                              timeoutMs: 600000
                              onTimeout: continue
                            - name: completed
                              type: emit
                              onlyIf: "!wait_arrival.timedOut"
                              event: voyages.voyage-completed
                              with: { imo: "{{imo}}" }
                """;

    /** An exposed event routed straight from the source, with no flow. */
    private static final String STATUS_CHANGES = """
                        status-changes:
                          description: A ship's status changed
                          source: registry.ship-status-changed
                          mappings:
                            - { target: status, value: "$.data.newStatus" }
                          outputParameters:
                            status: { type: string }
                """;

    /** A flow the completion of a voyage starts, read from the event log. */
    private static final String RECORD_COMPLETION = """
                        record-completion:
                          description: Records a completed voyage
                          on:
                            event: voyages.voyage-completed
                            with: { imo: "$.data.imo" }
                          inputParameters:
                            imo: { type: string, description: The ship, required: true }
                          steps:
                            - name: cleared
                              type: emit
                              event: voyages.ship-cleared
                              with: { imo: "{{imo}}" }
                """;

    @TempDir
    Path folder;

    /** Flows added to every load, such as {@link #RECORD_COMPLETION}. */
    private String extraFlows = "";

    private final HttpClient client = HttpClient.newHttpClient();
    private Capability capability;
    private int hookPort;
    private int controlPort;

    @AfterEach
    void stop() throws Exception {
        if (capability != null) {
            capability.stop();
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /**
     * A capability with a webhook source, a flow that waits for a ship's arrival, a correlation
     * of two changes per ship, and an exposed event.
     *
     * @param correlated whether the correlating flow is declared
     * @param routeOnly whether no flow starts on the source, only an exposed event routes it
     */
    private Capability load(boolean correlated, boolean routeOnly) throws Exception {
        Path secrets = folder.resolve("hooks.yaml");
        Files.writeString(secrets, "HOOK_SECRET: \"" + SECRET + "\"\n");
        String correlation = !correlated ? "" : """
                        clear-ship:
                          description: Clears a ship at its second change
                          on:
                            event: registry.ship-status-changed
                            correlate: "$.data.imo"
                            complete: { count: 2 }
                            withinMs: 600000
                            maxEvents: 10
                            with: { imo: "$.correlation.key" }
                          inputParameters:
                            imo: { type: string, description: The ship, required: true }
                          steps:
                            - name: cleared
                              type: emit
                              event: voyages.ship-cleared
                              with: { imo: "{{imo}}" }
                """;
        String flows = routeOnly && !correlated ? ""
                : "      flows:\n" + (routeOnly ? "" : FOLLOW_VOYAGE) + correlation + extraFlows;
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
                      baseUri: "http://localhost:1/api"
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
                          outputParameters:
                            imo: { type: string, mapping: "$.body.imo_number" }
                            newStatus: { type: string, mapping: "$.body.operational_status" }
                  aggregates:
                    - title: Voyages
                      namespace: voyages
                      events:
                        voyage-completed:
                          description: A ship that departed arrived
                          kind: derived
                          outputParameters:
                            imo: { type: string, required: true }
                        ship-cleared:
                          description: A ship changed twice
                          kind: derived
                          outputParameters:
                            imo: { type: string, required: true }
                %s
                  exposes:
                    - type: mcp
                      namespace: shipyard
                      address: localhost
                      port: %d
                      events:
                        completions:
                          ref: voyages.voyage-completed
                %s
                    - type: control
                      address: localhost
                      port: %d
                      durability:
                        mode: local
                        store:
                          path: "%s"
                        sealingKey: "%s"
                """.formatted(VersionHelper.getSchemaVersion(), secrets.toUri(), hookPort,
                flows, freePort(),
                routeOnly ? STATUS_CHANGES : "", controlPort,
                folder.resolve("store").toString().replace('\\', '/'), SEALING_KEY);
        return new Capability(IkanosMappers.yaml().readValue(yaml, IkanosSpec.class));
    }

    private void start(boolean correlated) throws Exception {
        start(correlated, false);
    }

    private void start(boolean correlated, boolean routeOnly) throws Exception {
        if (hookPort == 0) {
            hookPort = freePort();
            controlPort = freePort();
        }
        capability = load(correlated, routeOnly);
        capability.start();
    }

    private HttpResponse<String> deliver(String id, String imo, String status) throws Exception {
        String body = "{\"delivery_id\":\"" + id + "\",\"imo_number\":\"" + imo
                + "\",\"operational_status\":\"" + status + "\"}";
        String timestamp = Long.toString(Instant.now().getEpochSecond());
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(KEY, "HmacSHA256"));
        String signature = Base64.getEncoder().encodeToString(mac.doFinal(
                ("msg-" + id + "." + timestamp + "." + body).getBytes(StandardCharsets.UTF_8)));
        return client.send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + hookPort + "/registry"))
                .header("webhook-id", "msg-" + id)
                .header("webhook-timestamp", timestamp)
                .header("webhook-signature", "v1," + signature)
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode control(String method, String path) throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + controlPort + path))
                .method(method, HttpRequest.BodyPublishers.noBody())
                .header("Accept", "application/json").build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), path + ": " + response.body());
        return JSON.readTree(response.body());
    }

    private static void await(BooleanSupplier condition, String what) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Timed out waiting for " + what);
            }
            Thread.sleep(50);
        }
    }

    private long waits(ExecutionStatus status) {
        return capability.getDurability().runner().listLabelled(status, AwaitedEvents.LABEL,
                null, null, 100).size();
    }

    @Test
    void controlPortShouldListAnOpenWaitAndTheSourceCounts() throws Exception {
        start(false);
        assertEquals(204, deliver("d-1", "IMO1", "departed").statusCode());
        await(() -> waits(ExecutionStatus.RUNNING) == 1, "the wait");

        JsonNode waits = control("GET", "/events/waits").path("waits");
        assertEquals(1, waits.size(), waits.toString());
        assertEquals("voyages.follow-voyage", waits.get(0).path("flow").asString());
        assertEquals("wait-arrival", waits.get(0).path("step").asString());
        assertFalse(waits.get(0).has("parameters"), "the run's values are not shown");
        // The run is counted once its worker sees it parked, just after the wait is registered
        await(() -> capability.getEvents().sourcesView().path("flows").get(0).path("runs")
                .path("parked").asLong() == 1, "the parked run");

        JsonNode sources = control("GET", "/events/sources");
        JsonNode source = sources.path("sources").get(0);
        assertEquals("registry.ship-status-changed", source.path("name").asString());
        assertEquals("webhook", source.path("delivery").asString());
        assertEquals("emit", source.path("kind").asString());
        assertTrue(source.path("awaited").asBoolean());
        assertEquals(1, source.path("received").path("started").asLong(), source.toString());
        assertEquals(List.of("voyages.ship-cleared", "voyages.voyage-completed"),
                sources.path("contracts").valueStream()
                        .map(contract -> contract.path("name").asString()).toList(),
                "sorted by name");
        JsonNode flow = sources.path("flows").get(0);
        assertEquals(1, flow.path("runs").path("parked").asLong(), flow.toString());

        JsonNode subscriptions = control("GET", "/events/subscriptions");
        assertTrue(subscriptions.path("stored").asBoolean());
        assertEquals("shipyard.completions",
                subscriptions.path("events").get(0).path("name").asString());
    }

    @Test
    void purgeShouldRemoveAWaitOnceItEnded() throws Exception {
        start(false);
        assertEquals(204, deliver("d-1", "IMO1", "departed").statusCode());
        await(() -> waits(ExecutionStatus.RUNNING) == 1, "the wait");
        assertEquals(204, deliver("d-2", "IMO1", "arrived").statusCode());
        await(() -> waits(ExecutionStatus.COMPLETED) == 1, "the wait to end");

        assertEquals(0, control("POST", "/events/purge").path("waits").asInt(),
                "kept for a day after it was registered");
        Instant later = Instant.now().plus(Duration.ofDays(2));
        assertEquals(1, capability.getEvents().purge(later, later).path("waits").asInt());

        assertEquals(0, waits(ExecutionStatus.COMPLETED));
        assertEquals(0, control("GET", "/events/waits").path("waits").size());
    }

    @Test
    void purgeShouldRemoveTheKeyGenerationsALaterOneReplaced() throws Exception {
        start(false);
        KeyGenerations generations = new KeyGenerations(
                capability.getDurability().runner().inbox(), java.time.Clock.systemUTC());
        generations.record("on:voyages.clear-ship:key", 2);
        generations.record("on:voyages.clear-ship:key", 3);
        // Purged when delivered before the purge, on the store's clock
        Thread.sleep(20);

        control("POST", "/events/purge");

        assertEquals(0, generations.purge(Instant.now()), "the replaced one is gone already");
        assertEquals(3, generations.latest("on:voyages.clear-ship:key"));
    }

    @Test
    void purgeShouldRemoveABufferNoTriggerKeepsAnyMore() throws Exception {
        start(true);
        assertEquals(204, deliver("d-1", "IMO9", "inspected").statusCode());
        await(() -> capability.getEvents().buffersView(null, 10).path("buffers").size() == 1,
                "the buffer");
        JsonNode buffer = control("GET", "/events/buffers").path("buffers").get(0);
        assertEquals("voyages.clear-ship", buffer.path("flow").asString());
        assertEquals(1, buffer.path("pending").asLong());
        capability.stop();

        // The flow is gone from the spec: its buffer is stale
        capability = null;
        start(false);
        JsonNode stale = control("GET", "/events/buffers").path("buffers").get(0);
        assertTrue(stale.path("stale").asBoolean(), stale.toString());
        Instant now = Instant.now();
        assertEquals(0, capability.getEvents().purge(now, now.minus(Duration.ofHours(1)))
                .path("bufferedEvents").asLong(), "not quiet long enough yet");
        Instant later = now.plus(Duration.ofDays(8));
        assertEquals(1, capability.getEvents().purge(later, later).path("bufferedEvents")
                .asLong());
        assertEquals(0, control("GET", "/events/buffers").path("buffers").size());
    }

    @Test
    void sourceCountsShouldCountAnEventNoTriggerNamesAsRouted() throws Exception {
        start(false, true);
        assertEquals(204, deliver("d-1", "IMO1", "departed").statusCode());

        JsonNode source = control("GET", "/events/sources").path("sources").get(0);
        assertEquals(List.of("shipyard.status-changes"), source.path("routes").valueStream()
                .map(JsonNode::asString).toList(), source.toString());
        assertEquals(1, source.path("received").path("routed").asLong(), source.toString());
        assertFalse(source.path("received").has("ignored"), source.toString());
    }

    @Test
    void sourceCountsShouldCountAnEventAWaitTookAsRouted() throws Exception {
        start(false);
        assertEquals(204, deliver("d-1", "IMO1", "departed").statusCode());
        await(() -> waits(ExecutionStatus.RUNNING) == 1, "the wait");

        // No trigger lets an arrival in, but it ends the wait
        assertEquals(204, deliver("d-2", "IMO1", "arrived").statusCode());

        JsonNode received = control("GET", "/events/sources").path("sources").get(0)
                .path("received");
        assertEquals(1, received.path("started").asLong(), received.toString());
        assertEquals(1, received.path("routed").asLong(), received.toString());
        assertFalse(received.has("ignored"), received.toString());
    }

    private long received(String name, String outcome) {
        return capability.getEvents().operations().receivedOf(name).path(outcome).asLong();
    }

    @Test
    void receivedShouldNotCountAgainTheLogEventsAnEarlierProcessReadAfterARestart()
            throws Exception {
        extraFlows = RECORD_COMPLETION;
        start(false);
        assertEquals(204, deliver("d-1", "IMO1", "departed").statusCode());
        await(() -> waits(ExecutionStatus.RUNNING) == 1, "the wait");
        assertEquals(204, deliver("d-2", "IMO1", "arrived").statusCode());
        await(() -> received("voyages.voyage-completed", "started") == 1, "the first record");
        capability.stop();

        capability = null;
        start(false);
        assertEquals(204, deliver("d-3", "IMO2", "departed").statusCode());
        await(() -> waits(ExecutionStatus.RUNNING) == 1, "the second wait");
        assertEquals(204, deliver("d-4", "IMO2", "arrived").statusCode());
        // The log is read in order: the first completion was read again before this one
        await(() -> received("voyages.voyage-completed", "started") == 1, "the second record");

        JsonNode counts = capability.getEvents().operations()
                .receivedOf("voyages.voyage-completed");
        assertFalse(counts.has("repeated"), counts.toString());
        assertFalse(counts.has("ignored"), counts.toString());
    }

    @Test
    void purgeShouldRemoveAnEndedWaitOnceNoFlowAwaitsAnyMore() throws Exception {
        start(false);
        assertEquals(204, deliver("d-1", "IMO1", "departed").statusCode());
        await(() -> waits(ExecutionStatus.RUNNING) == 1, "the wait");
        assertEquals(204, deliver("d-2", "IMO1", "arrived").statusCode());
        await(() -> waits(ExecutionStatus.COMPLETED) == 1, "the wait to end");
        capability.stop();

        // The awaiting flow is gone from the spec
        capability = null;
        start(false, true);
        Instant later = Instant.now().plus(Duration.ofDays(2));

        assertEquals(1, capability.getEvents().purge(later, later).path("waits").asInt());
        assertEquals(0, waits(ExecutionStatus.COMPLETED));
    }

    @Test
    void controlPortShouldServeTheAsyncApiDocumentOfTheExposedEvents() throws Exception {
        start(false);

        JsonNode document = control("GET", "/events/asyncapi");

        assertEquals("3.1.0", document.path("asyncapi").asString());
        assertEquals(List.of("poll", "push", "webhook"), document.path("operations")
                .path("shipyard.completions").path("bindings").path("mcp").path("deliveryModes")
                .valueStream().map(JsonNode::asString).toList(), document.toString());
    }
}
