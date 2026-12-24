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
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.NodePath;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.ExecutionRecord;
import io.ikanos.durable.store.ExecutionStatus;
import io.ikanos.durable.store.LoggedEvent;
import io.ikanos.engine.execution.StepInterpreter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The {@code await} step (plan item 22) on a webhook source: a flow parked until its event
 * arrives, a timeout under {@code onTimeout: continue} and {@code fail}, a wait kept across a
 * restart under {@code local}, and refused under {@code none}.
 */
class AwaitStepIntegrationTest {

    private static final byte[] KEY = "a-webhook-key-of-32-bytes-length".getBytes(
            StandardCharsets.UTF_8);
    private static final String SECRET = "whsec_" + Base64.getEncoder().encodeToString(KEY);
    private static final String SEALING_KEY = Base64.getEncoder().encodeToString(new byte[16]);

    @TempDir
    Path folder;

    private final HttpClient client = HttpClient.newHttpClient();
    private Capability capability;

    /** The {@code on} block of the flow, in place of the one that starts at a departure. */
    private String trigger;

    /** Steps added before the {@code completed} step. */
    private String before;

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

    private Capability load(String durability, int hookPort, long timeoutMs, String onTimeout)
            throws Exception {
        return load(durability, hookPort, timeoutMs, onTimeout,
                "event.data.imo == imo && event.data.newStatus == 'arrived'");
    }

    private Capability load(String durability, int hookPort, long timeoutMs, String onTimeout,
            String match) throws Exception {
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
                        voyage-completed:
                          description: A ship that departed arrived
                          kind: derived
                          outputParameters:
                            imo: { type: string, required: true }
                            status: { type: string, required: true }
                        voyage-overdue:
                          description: A ship that departed did not arrive in time
                          outputParameters:
                            imo: { type: string, required: true }
                      flows:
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
                              match: "%s"
                              timeoutMs: %d
                              onTimeout: %s
                            - name: completed
                              type: emit
                              onlyIf: "!wait_arrival.timedOut"
                              event: voyages.voyage-completed
                              with: { imo: "{{imo}}", status: "$.wait-arrival.event.data.newStatus" }
                            - name: overdue
                              type: emit
                              onlyIf: "wait_arrival.timedOut"
                              event: voyages.voyage-overdue
                              with: { imo: "{{imo}}" }
                  exposes:
                    - type: control
                      address: localhost
                      port: 0
                %s
                """.formatted(VersionHelper.getSchemaVersion(), secrets.toUri(), hookPort,
                match, timeoutMs, onTimeout, durability);
        if (before != null) {
            String completed = """
                            - name: completed
                """;
            assertTrue(yaml.contains(completed), yaml);
            yaml = yaml.replace(completed, before + completed);
        }
        if (trigger != null) {
            String declared = """
                          on:
                            event: registry.ship-status-changed
                            when: "data.newStatus == 'departed'"
                            with: { imo: "$.data.imo" }
                """;
            assertTrue(yaml.contains(declared), yaml);
            yaml = yaml.replace(declared, trigger);
        }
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

    private static List<LoggedEvent> named(List<LoggedEvent> events, String name) {
        return events.stream().filter(e -> e.event().name().equals(name)).toList();
    }

    private static String field(LoggedEvent event, String name) {
        return EventEnvelope.of(event).data().path(name).asString();
    }

    @Test
    void aWaitShouldResumeTheFlowWhenItsEventArrivesUnderLocal() throws Exception {
        int port = freePort();
        capability = load(durability("local", folder.resolve("store")), port, 600_000,
                "continue");
        capability.start();

        assertEquals(204, deliver(port, "msg-1", departure("d-1", "IMO1", "departed"), true)
                .statusCode());
        assertEquals(204, deliver(port, "msg-2", departure("d-2", "IMO2", "arrived"), true)
                .statusCode(), "another ship: no wait matches");
        Thread.sleep(300);
        assertEquals(0, count(events(), "voyages.voyage-completed"));

        assertEquals(204, deliver(port, "msg-3", departure("d-3", "IMO1", "arrived"), true)
                .statusCode());
        List<LoggedEvent> events = awaitEvents(found ->
                count(found, "voyages.voyage-completed") == 1);
        List<LoggedEvent> completed = named(events, "voyages.voyage-completed");
        assertEquals(1, completed.size(), events.toString());
        assertEquals("IMO1", field(completed.get(0), "imo"));
        assertEquals("arrived", field(completed.get(0), "status"));
        assertEquals(0, count(events, "voyages.voyage-overdue"));
    }

    @Test
    void aWaitShouldGoOnTimedOutWithOnTimeoutContinue() throws Exception {
        int port = freePort();
        capability = load(durability("local", folder.resolve("store")), port, 300,
                "continue");
        capability.start();

        assertEquals(204, deliver(port, "msg-1", departure("d-1", "IMO3", "departed"), true)
                .statusCode());
        List<LoggedEvent> events = awaitEvents(found ->
                count(found, "voyages.voyage-overdue") == 1);
        assertEquals(1, count(events, "voyages.voyage-overdue"), events.toString());

        // Too late: the wait ended, the arrival starts and wakes nothing
        assertEquals(204, deliver(port, "msg-2", departure("d-2", "IMO3", "arrived"), true)
                .statusCode());
        Thread.sleep(300);
        assertEquals(0, count(events(), "voyages.voyage-completed"));
    }

    @Test
    void aWaitShouldFailTheFlowWhenItTimesOutByDefault() throws Exception {
        int port = freePort();
        capability = load(durability("local", folder.resolve("store")), port, 300, "fail");
        capability.start();

        assertEquals(204, deliver(port, "msg-1", departure("d-1", "IMO4", "departed"), true)
                .statusCode());
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        List<io.ikanos.durable.store.ExecutionRecord> failed = List.of();
        while (failed.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(50);
            failed = capability.getDurability().runner().listLabelled(
                    io.ikanos.durable.store.ExecutionStatus.FAILED, TriggeredExecutions.TRIGGER,
                    null, null, 10);
        }
        assertEquals(1, failed.size(), "the flow failed at its timeout");
        assertEquals(0, count(events(), "voyages.voyage-overdue"));
    }

    @Test
    void theWaitShouldSurviveARestartUnderLocal() throws Exception {
        int port = freePort();
        Path store = folder.resolve("restart");
        capability = load(durability("local", store), port, 600_000, "continue");
        capability.start();
        assertEquals(204, deliver(port, "msg-1", departure("d-1", "IMO7", "departed"), true)
                .statusCode());
        Thread.sleep(500);
        capability.stop();
        capability = null;

        // The parked execution and its wait are the store's: a new process resumes it
        capability = load(durability("local", store), port, 600_000, "continue");
        capability.start();
        assertEquals(204, deliver(port, "msg-2", departure("d-2", "IMO7", "arrived"), true)
                .statusCode());
        List<LoggedEvent> events = awaitEvents(found ->
                count(found, "voyages.voyage-completed") == 1);
        assertEquals(1, count(events, "voyages.voyage-completed"), events.toString());
    }

    @Test
    void aParkedFlowShouldBeWokenByTheSweepWhenItsWakeWasLost() throws Exception {
        int port = freePort();
        capability = load(durability("local", folder.resolve("lost-wake")), port, 600_000,
                "continue");
        capability.start();
        assertEquals(204, deliver(port, "msg-1", departure("d-1", "IMO9", "departed"), true)
                .statusCode());
        JournaledRunner runner = capability.getDurability().runner();
        List<ExecutionRecord> waits = List.of();
        for (int i = 0; i < 50 && waits.isEmpty(); i++) {
            Thread.sleep(100);
            waits = runner.listLabelled(ExecutionStatus.RUNNING, AwaitedEvents.LABEL, null, null,
                    10);
        }
        assertEquals(1, waits.size(), waits.toString());
        TriggeredExecutions executions = capability.getEvents().executions();
        assertEquals(0, executions.wakeArrived(), "nothing arrived yet");

        // What AwaitedEvents#resolve does, short of the wake: as a process that stopped there
        ExecutionId wait = waits.get(0).executionId();
        JsonNode input = IkanosMappers.json().valueToTree(runner.input(wait).orElseThrow());
        ObjectNode arrived = IkanosMappers.json().createObjectNode();
        arrived.put(StepInterpreter.TIMED_OUT, false);
        arrived.putObject("event").putObject("data").put("imo", "IMO9")
                .put("newStatus", "arrived");
        runner.deliver(new ExecutionId(input.path("root").asString()), AwaitedEvents.mark(wait),
                Boolean.TRUE);
        runner.deliver(new ExecutionId(input.path("execution").asString()),
                new NodePath(input.path("path").asString()), arrived);
        runner.compareAndSetStatus(wait, ExecutionStatus.RUNNING, ExecutionStatus.COMPLETED);

        assertEquals(1, executions.wakeArrived());
        List<LoggedEvent> events = awaitEvents(found ->
                count(found, "voyages.voyage-completed") == 1);
        assertEquals(1, count(events, "voyages.voyage-completed"), events.toString());
        assertEquals(0, executions.wakeArrived(), "the mark is read by the run it started");
    }

    @Test
    void theEventThatStartedTheFlowShouldNotEndItsWait() throws Exception {
        int port = freePort();
        // The match holds for the departure that starts the flow too
        capability = load(durability("local", folder.resolve("own-event")), port, 600_000,
                "continue", "event.data.imo == imo");
        capability.start();
        assertEquals(204, deliver(port, "msg-1", departure("d-1", "IMO5", "departed"), true)
                .statusCode());
        Thread.sleep(500);
        // The same departure delivered again: a repeat of the trigger, not an arrival
        assertEquals(204, deliver(port, "msg-1b", departure("d-1", "IMO5", "departed"), true)
                .statusCode());
        Thread.sleep(500);
        assertEquals(0, count(events(), "voyages.voyage-completed"));

        assertEquals(204, deliver(port, "msg-2", departure("d-2", "IMO5", "arrived"), true)
                .statusCode());
        List<LoggedEvent> events = awaitEvents(found ->
                count(found, "voyages.voyage-completed") == 1);
        List<LoggedEvent> completed = named(events, "voyages.voyage-completed");
        assertEquals(1, completed.size(), events.toString());
        assertEquals("arrived", field(completed.get(0), "status"));
    }

    @Test
    void theEventsACorrelationCollectedShouldNotEndItsWait() throws Exception {
        trigger = """
                          on:
                            event: registry.ship-status-changed
                            when: "data.newStatus == 'departed'"
                            correlate: "$.data.imo"
                            complete: { count: 2 }
                            withinMs: 600000
                            maxEvents: 10
                            with: { imo: "$.correlation.key" }
                """;
        int port = freePort();
        capability = load(durability("local", folder.resolve("correlated")), port, 600_000,
                "continue", "event.data.imo == imo");
        capability.start();
        assertEquals(204, deliver(port, "msg-1", departure("d-1", "IMO6", "departed"), true)
                .statusCode());
        assertEquals(204, deliver(port, "msg-2", departure("d-2", "IMO6", "departed"), true)
                .statusCode());
        Thread.sleep(800);
        // A departure the correlation collected, delivered again
        assertEquals(204, deliver(port, "msg-1b", departure("d-1", "IMO6", "departed"), true)
                .statusCode());
        Thread.sleep(500);
        assertEquals(0, count(events(), "voyages.voyage-completed"));

        assertEquals(204, deliver(port, "msg-3", departure("d-3", "IMO6", "arrived"), true)
                .statusCode());
        List<LoggedEvent> events = awaitEvents(found ->
                count(found, "voyages.voyage-completed") == 1);
        List<LoggedEvent> completed = named(events, "voyages.voyage-completed");
        assertEquals(1, completed.size(), events.toString());
        assertEquals("arrived", field(completed.get(0), "status"));
    }

    @Test
    void anEventAnEarlierAwaitGotShouldNotEndTheNextOne() throws Exception {
        before = """
                            - name: wait-again
                              type: await
                              event: registry.ship-status-changed
                              match: "event.data.imo == imo"
                              timeoutMs: 600000
                              onTimeout: continue
                """;
        int port = freePort();
        capability = load(durability("local", folder.resolve("two-waits")), port, 600_000,
                "continue");
        capability.start();
        assertEquals(204, deliver(port, "msg-1", departure("d-1", "IMO4", "departed"), true)
                .statusCode());
        Thread.sleep(500);
        assertEquals(204, deliver(port, "msg-2", departure("d-2", "IMO4", "arrived"), true)
                .statusCode());
        Thread.sleep(800);
        // The arrival the first await got, delivered again while the second waits
        assertEquals(204, deliver(port, "msg-2b", departure("d-2", "IMO4", "arrived"), true)
                .statusCode());
        Thread.sleep(500);
        assertEquals(0, count(events(), "voyages.voyage-completed"));

        assertEquals(204, deliver(port, "msg-3", departure("d-3", "IMO4", "moored"), true)
                .statusCode());
        List<LoggedEvent> events = awaitEvents(found ->
                count(found, "voyages.voyage-completed") == 1);
        assertEquals(1, count(events, "voyages.voyage-completed"), events.toString());
    }

    @Test
    void anAwaitShouldBeRefusedUnderNone() throws Exception {
        Exception refused = org.junit.jupiter.api.Assertions.assertThrows(Exception.class,
                () -> {
                    capability = load(durability(null, null), freePort(), 1000, "fail");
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
