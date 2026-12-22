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
import java.util.Set;
import java.util.function.Predicate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;


import io.ikanos.Capability;
import io.ikanos.durable.store.LoggedEvent;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * Stateful triggers on a webhook source (plan items 20 and 21): a correlation and a session
 * window under {@code local}, their state kept in the store across a restart, and refused under
 * {@code none}.
 */
class StatefulTriggersIntegrationTest {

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
                          eventId: "$.body.delivery_id"
                          outputParameters:
                            imo: { type: string, mapping: "$.body.imo_number" }
                            newStatus: { type: string, mapping: "$.body.operational_status" }
                  aggregates:
                    - title: Voyages
                      namespace: voyages
                      events:
                        departures-tallied:
                          description: The status changes of a ship were counted
                          kind: projection
                          outputParameters:
                            imo: { type: string, required: true }
                            count: { type: integer, required: true }
                            last: { type: string, required: true }
                        departure-cleared:
                          description: A ship changed status twice
                          kind: derived
                          outputParameters:
                            imo: { type: string, required: true }
                            count: { type: integer, required: true }
                            last: { type: string, required: true }
                      flows:
                        tally:
                          description: Counts the changes of a ship until its session is full
                          on:
                            event: registry.ship-status-changed
                            window: { kind: session, sizeMs: 600000 }
                            groupBy: "$.data.imo"
                            maxEvents: 2
                            with:
                              imo: "$.window.key"
                              count: "$.window.count"
                              last: "$.window.events[1].data.newStatus"
                          inputParameters:
                            imo: { type: string, description: The ship, required: true }
                            count: { type: integer, description: The changes, required: true }
                            last: { type: string, description: The second status, required: true }
                          steps:
                            - name: publish
                              type: emit
                              event: voyages.departures-tallied
                              with: { imo: "{{imo}}", count: "{{count}}", last: "{{last}}" }
                        clear:
                          description: Clears a ship at its second change
                          on:
                            event: registry.ship-status-changed
                            correlate: "$.data.imo"
                            complete: { count: 2 }
                            withinMs: 600000
                            maxEvents: 10
                            with:
                              imo: "$.correlation.key"
                              count: "$.correlation.count"
                              last: "$.correlation.events[1].data.newStatus"
                          inputParameters:
                            imo: { type: string, description: The ship, required: true }
                            count: { type: integer, description: The changes, required: true }
                            last: { type: string, description: The second status, required: true }
                          steps:
                            - name: publish
                              type: emit
                              event: voyages.departure-cleared
                              with: { imo: "{{imo}}", count: "{{count}}", last: "{{last}}" }
                  exposes:
                    - type: control
                      address: localhost
                      port: 0
                %s
                """.formatted(VersionHelper.getSchemaVersion(), secrets.toUri(), hookPort,
                durability);
        return new Capability(IkanosMappers.yaml().readValue(yaml, IkanosSpec.class));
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

    /**
     * The log once {@code done} holds: the flows run on their own threads after the delivery
     * that started them is answered, so a test waits for every event it asserts on.
     */
    private List<LoggedEvent> awaitEvents(Predicate<List<LoggedEvent>> done) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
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

    private static List<LoggedEvent> named(List<LoggedEvent> events, String name) {
        return events.stream().filter(e -> e.event().name().equals(name)).toList();
    }

    private static String field(LoggedEvent event, String name) {
        return EventEnvelope.of(event).data().path(name).asString();
    }

    // The session closes when full (maxEvents), not when quiet: its gap is the wall clock's,
    // which a loaded machine stretches past any short sizeMs between two deliveries or across
    // a restart. StatefulTriggersTest covers the quiet close with a fixed clock.
    @Test
    void aCorrelationAndASessionShouldStartTheirFlowsOnceUnderLocal() throws Exception {
        int port = freePort();
        capability = load(durability("local", folder.resolve("store")), port);
        capability.start();

        assertEquals(204, deliver(port, "msg-1", departure("d-1", "IMO1", "departed"), true)
                .statusCode());
        assertEquals(204, deliver(port, "msg-1", departure("d-1", "IMO1", "departed"), true)
                .statusCode(), "a redelivery is acknowledged");
        assertEquals(204, deliver(port, "msg-2", departure("d-2", "IMO1", "arrived"), true)
                .statusCode());
        List<LoggedEvent> events = awaitEvents(found ->
                count(found, "voyages.departures-tallied") == 1
                        && count(found, "voyages.departure-cleared") == 1);

        List<LoggedEvent> cleared = named(events, "voyages.departure-cleared");
        assertEquals(1, cleared.size(), events.toString());
        assertEquals("IMO1", field(cleared.get(0), "imo"));
        assertEquals("2", field(cleared.get(0), "count"));
        // A kept redelivery would fill both with d-1 twice: the second event is d-2's
        assertEquals("arrived", field(cleared.get(0), "last"), "the redelivery was dropped");
        List<LoggedEvent> tallied = named(events, "voyages.departures-tallied");
        assertEquals(1, tallied.size(), events.toString());
        assertEquals("2", field(tallied.get(0), "count"));
        assertEquals("arrived", field(tallied.get(0), "last"), "the redelivery was dropped");
    }

    @Test
    void theStateShouldSurviveARestartUnderLocal() throws Exception {
        int port = freePort();
        Path store = folder.resolve("restart");
        capability = load(durability("local", store), port);
        capability.start();
        assertEquals(204, deliver(port, "msg-1", departure("d-1", "IMO7", "departed"), true)
                .statusCode());
        capability.stop();
        capability = null;

        // The open correlation and the open session are the store's: a new process ends them,
        // the session full with the event the first process kept
        capability = load(durability("local", store), port);
        capability.start();
        assertEquals(204, deliver(port, "msg-2", departure("d-2", "IMO7", "arrived"), true)
                .statusCode());
        List<LoggedEvent> events = awaitEvents(found ->
                count(found, "voyages.departures-tallied") == 1
                        && count(found, "voyages.departure-cleared") == 1);
        assertEquals(1, count(events, "voyages.departure-cleared"), events.toString());
        assertEquals("2", field(named(events, "voyages.departures-tallied").get(0), "count"));
    }

    @Test
    void aStatefulTriggerShouldBeRefusedUnderNone() throws Exception {
        Exception refused = org.junit.jupiter.api.Assertions.assertThrows(Exception.class,
                () -> {
                    capability = load(durability(null, null), freePort());
                    capability.start();
                });
        StringBuilder messages = new StringBuilder();
        for (Throwable cause = refused; cause != null; cause = cause.getCause()) {
            messages.append(cause.getMessage()).append('\n');
        }
        assertTrue(messages.toString().contains("durability mode 'none' has no store"),
                messages.toString());
    }
}
