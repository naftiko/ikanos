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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.Map;

import io.ikanos.Capability;
import io.ikanos.durable.Command;
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.ExecutionRequest;
import io.ikanos.durable.Failure;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.EventRecord;
import io.ikanos.durable.store.ExecutionRecord;
import io.ikanos.durable.store.ExecutionStatus;
import io.ikanos.durable.store.Stores;
import io.ikanos.durable.store.jdbc.H2StoreProvider;
import io.ikanos.engine.execution.Durability;
import io.ikanos.engine.execution.JsonPayloadCodec;
import io.ikanos.durable.EventIds;
import io.ikanos.durable.store.LoggedEvent;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * A webhook delivery starts a flow, whose {@code emit} step publishes a contract that starts a
 * second flow (plan items 10, 11, 12, 28): under {@code none}, {@code memory} and {@code local},
 * once per delivery, whatever the redeliveries.
 */
class EventsIntegrationTest {

    private static final byte[] KEY = "a-webhook-key-of-32-bytes-length".getBytes(
            StandardCharsets.UTF_8);
    private static final String SECRET = "whsec_" + Base64.getEncoder().encodeToString(KEY);
    private static final String SEALING_KEY = Base64.getEncoder().encodeToString(new byte[16]);

    @TempDir
    Path folder;

    private final HttpClient client = HttpClient.newHttpClient();
    private Capability capability;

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

    private Capability load(String durability, int hookPort) throws Exception {
        return load(durability, hookPort, yaml -> yaml);
    }

    private Capability load(String durability, int hookPort, UnaryOperator<String> edit)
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
                            match: "headers['x-registry-event'] == 'ship.status-changed'"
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
                        departure-cleared:
                          description: A departure was cleared
                          outputParameters:
                            imo: { type: string, required: true }
                        departure-audited:
                          description: A departure was audited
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
                        audit-departure:
                          description: Audits a departure, keyed by nothing for a departure
                          on:
                            event: registry.ship-status-changed
                            key: "data.newStatus == 'departed' ? '' : data.imo"
                            with: { imo: "$.data.imo" }
                          inputParameters:
                            imo: { type: string, description: The ship, required: true }
                          steps:
                            - name: publish
                              type: emit
                              event: voyages.departure-audited
                              with: { imo: "{{imo}}" }
                        clear-departure:
                          description: Clears a departure
                          on:
                            event: voyages.ship-departed
                            with: { imo: "$.data.imo" }
                          inputParameters:
                            imo: { type: string, description: The ship, required: true }
                          steps:
                            - name: publish
                              type: emit
                              event: voyages.departure-cleared
                              with: { imo: "{{imo}}" }
                  exposes:
                    - type: control
                      address: localhost
                      port: 0
                %s
                """.formatted(VersionHelper.getSchemaVersion(), secrets.toUri(), hookPort,
                durability);
        return new Capability(IkanosMappers.yaml().readValue(edit.apply(yaml),
                IkanosSpec.class));
    }

    private static String durability(String mode, Path store) {
        if (mode == null) {
            return "";
        }
        String block = "      durability:\n        mode: " + mode + "\n";
        if ("local".equals(mode)) {
            block += "        store:\n          path: \"" + store.toString().replace('\\', '/')
                    + "\"\n        sealingKey: \"" + SEALING_KEY + "\"\n";
        }
        return block;
    }

    private HttpResponse<String> deliver(int port, String id, String body, boolean signed)
            throws Exception {
        String timestamp = Long.toString(Instant.now().getEpochSecond());
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(signed ? KEY : new byte[32], "HmacSHA256"));
        String signature = Base64.getEncoder().encodeToString(mac.doFinal(
                (id + "." + timestamp + "." + body).getBytes(StandardCharsets.UTF_8)));
        HttpRequest request = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/registry"))
                .header("webhook-id", id)
                .header("webhook-timestamp", timestamp)
                .header("webhook-signature", "v1," + signature)
                .header("x-registry-event", "ship.status-changed")
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static String departure(String deliveryId, String imo, String status) {
        return "{\"delivery_id\":\"" + deliveryId + "\",\"imo_number\":\"" + imo
                + "\",\"operational_status\":\"" + status
                + "\",\"changed_at\":\"2026-12-21T08:00:00Z\"}";
    }

    private List<LoggedEvent> events() {
        return capability.getEvents().log().read(Set.of(), 0, 1000).events();
    }

    private List<LoggedEvent> awaitEvents(Predicate<List<LoggedEvent>> done) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        List<LoggedEvent> events = events();
        while (!done.test(events) && System.nanoTime() < deadline) {
            Thread.sleep(50);
            events = events();
        }
        return events;
    }

    private static long count(List<LoggedEvent> events, String name) {
        return events.stream().filter(e -> e.event().name().equals(name)).count();
    }

    private void runChain(String mode) throws Exception {
        int port = freePort();
        capability = load(durability(mode, folder.resolve("store")), port);
        capability.start();

        String body = departure("d-1", "IMO9321483", "departed");
        assertEquals(204, deliver(port, "msg-1", body, true).statusCode());
        List<LoggedEvent> events = awaitEvents(found ->
                count(found, "voyages.departure-cleared") == 1);
        assertEquals(1, count(events, "voyages.ship-departed"), events.toString());
        assertEquals(1, count(events, "voyages.departure-cleared"), events.toString());
        // The audit flow's key gives nothing for a departure: skipped, the others still start
        assertEquals(0, count(events, "voyages.departure-audited"), events.toString());

        EventEnvelope departed = EventEnvelope.of(events.stream()
                .filter(e -> e.event().name().equals("voyages.ship-departed")).findFirst()
                .orElseThrow());
        assertEquals("IMO9321483", departed.data().path("imo").asString());
        assertTrue(departed.eventId().startsWith(EventIds.PREFIX), departed.eventId());

        // A redelivery is acknowledged and starts nothing
        assertEquals(204, deliver(port, "msg-1", body, true).statusCode());
        Thread.sleep(700);
        assertEquals(1, count(events(), "voyages.ship-departed"));
        assertEquals(1, count(events(), "voyages.departure-cleared"));
    }

    @Test
    void webhookShouldAnswer500WhileAnotherStartOfTheSameKeyIsInProgress() throws Exception {
        int port = freePort();
        capability = load(durability("memory", null), port);
        capability.start();
        Field field = Durability.class.getDeclaredField("stores");
        field.setAccessible(true);
        Stores stores = (Stores) field.get(capability.getDurability());
        // Indexed, its envelope not yet journaled: a start cut short, or still in progress
        stores.index().create(new ExecutionRecord(new ExecutionId(TriggeredExecutions.baseId(
                "voyages.record-departure", "d-9")), "sha256:any", "event:voyages.record-departure",
                ExecutionStatus.RUNNING, Instant.now(), null, Map.of()));

        assertEquals(500, deliver(port, "msg-9", departure("d-9", "IMO9", "departed"), true)
                .statusCode());
        Thread.sleep(700);
        assertEquals(0, count(events(), "voyages.ship-departed"));
    }

    @Test
    void webhookShouldDropARedeliveryWhileTheFlowStillRuns() throws Exception {
        int port = freePort();
        capability = load(durability("memory", null), port);
        capability.start();
        JournaledRunner runner = capability.getDurability().runner();
        ExecutionId id = new ExecutionId(TriggeredExecutions.baseId(
                "voyages.record-departure", "d-7"));
        assertTrue(runner.start(ExecutionRequest.of(id, Map.of()),
                "event:voyages.record-departure", Map.of("trigger", "voyages.record-departure")));
        // The flow of the first delivery runs: its run holds the execution's lock
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread flow = Thread.ofVirtual().start(() -> runner.run(ExecutionRequest.of(id, null),
                view -> view.outcome(TriggeredExecutions.FLOW).isEmpty()
                        ? List.of(new Command.ScheduleAction(TriggeredExecutions.FLOW, "flow",
                                null))
                        : List.of(new Command.Complete(null)),
                request -> {
                    running.countDown();
                    release.await();
                    return null;
                }));
        try {
            assertTrue(running.await(10, TimeUnit.SECONDS));
            CompletableFuture<HttpResponse<String>> answer = CompletableFuture.supplyAsync(() -> {
                try {
                    return deliver(port, "msg-7", departure("d-7", "IMO7", "departed"), true);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            // Acknowledged as a repeat at once, not held until the flow ends
            assertEquals(204, answer.get(10, TimeUnit.SECONDS).statusCode());
        } finally {
            release.countDown();
            flow.join(Duration.ofSeconds(10));
        }
        assertEquals(0, count(events(), "voyages.ship-departed"));
    }

    @Test
    void webhookShouldStartTheFlowChainOnceUnderMemory() throws Exception {
        runChain("memory");
    }

    @Test
    void webhookShouldStartTheFlowChainOnceUnderNone() throws Exception {
        runChain(null);
    }

    @Test
    void webhookShouldStartTheFlowChainOnceUnderLocal() throws Exception {
        runChain("local");
    }

    @Test
    void theLogReadAgainShouldNotStartAFlowOnAnEventDroppedAsARepeat() throws Exception {
        Path store = folder.resolve("store");
        // An earlier process: the key started the flow 70 minutes ago, for an hour, and dropped
        // an event as a repeat 30 minutes ago. Another came 5 minutes ago, the hour over
        seed(store, Duration.ofMinutes(70), stores -> {
            JournaledRunner runner = new JournaledRunner(stores, new JsonPayloadCodec(),
                    Clock.offset(Clock.systemUTC(), Duration.ofMinutes(-70)), "earlier");
            ExecutionId first = new ExecutionId(TriggeredExecutions.baseId(
                    "voyages.clear-departure", "departures"));
            assertTrue(runner.start(ExecutionRequest.of(first, Map.of()),
                    "event:voyages.clear-departure",
                    Map.of("trigger", "voyages.clear-departure")));
            runner.fail(first, new Failure("ended", ""));
        });
        seed(store, Duration.ofMinutes(30), stores -> stores.events().append(
                List.of(departed("dropped"))));
        seed(store, Duration.ofMinutes(5), stores -> stores.events().append(
                List.of(departed("new"))));

        capability = load(durability("local", store), freePort(), yaml -> yaml.replace(
                "event: voyages.ship-departed\n            with: { imo: \"$",
                "event: voyages.ship-departed\n            key: \"'departures'\"\n"
                        + "            keyTtlMs: 3600000\n            with: { imo: \"$"));
        capability.start();

        List<LoggedEvent> events = awaitEvents(found ->
                count(found, "voyages.departure-cleared") > 0);
        assertEquals(List.of("new"), events.stream()
                .filter(e -> e.event().name().equals("voyages.departure-cleared"))
                .map(e -> EventEnvelope.of(e).data().path("imo").asString()).toList());
    }

    /** Writes to the {@code local} store as a process did {@code ago}. */
    private static void seed(Path store, Duration ago, java.util.function.Consumer<Stores> write) {
        try (Stores stores = H2StoreProvider.openStores(store,
                Clock.offset(Clock.systemUTC(), ago.negated()))) {
            write.accept(stores);
        }
    }

    private static EventRecord departed(String imo) {
        return new EventEnvelope("e-" + imo, "voyages.ship-departed", Instant.now(),
                IkanosMappers.json().createObjectNode().put("imo", imo), Map.of()).toRecord();
    }

    @Test
    void webhookShouldRefuseAnUnsignedDeliveryAndDropAnUnmatchedOne() throws Exception {
        int port = freePort();
        capability = load(durability("memory", null), port);
        capability.start();

        assertEquals(401, deliver(port, "msg-2", departure("d-2", "IMO1", "departed"), false)
                .statusCode());
        assertEquals(400, deliver(port, "msg-3", "not json", true).statusCode());
        assertEquals(422, deliver(port, "msg-4",
                "{\"delivery_id\":\"d-4\",\"imo_number\":{\"a\":1}}", true).statusCode());
        // Passes no 'when' of record-departure: only the audit flow starts
        assertEquals(204, deliver(port, "msg-5", departure("d-5", "IMO1", "docked"), true)
                .statusCode());
        List<LoggedEvent> events = awaitEvents(found ->
                count(found, "voyages.departure-audited") == 1);
        Thread.sleep(700);
        assertEquals(1, count(events, "voyages.departure-audited"), events.toString());
        assertEquals(0, count(events(), "voyages.ship-departed"));
    }

    @Test
    void webhookShouldGiveTheSameEventIdToTheSameEmitAfterARestart() throws Exception {
        int port = freePort();
        Path store = folder.resolve("restart");
        capability = load(durability("local", store), port);
        capability.start();
        assertEquals(204, deliver(port, "msg-6", departure("d-6", "IMO6", "departed"), true)
                .statusCode());
        List<LoggedEvent> first = awaitEvents(found ->
                count(found, "voyages.departure-cleared") == 1);
        capability.stop();

        // The log and the started keys survive: a redelivery after a restart starts nothing
        capability = load(durability("local", store), port);
        capability.start();
        assertNotNull(capability.getEvents());
        assertEquals(204, deliver(port, "msg-6", departure("d-6", "IMO6", "departed"), true)
                .statusCode());
        Thread.sleep(700);
        List<LoggedEvent> after = events();
        assertEquals(first.size(), after.size(), after.toString());
        assertNotEquals(0, after.size());
    }
}
