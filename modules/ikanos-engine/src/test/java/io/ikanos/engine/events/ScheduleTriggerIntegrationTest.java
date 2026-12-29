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
import static org.junit.jupiter.api.Assertions.assertNull;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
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

/**
 * A flow with {@code on.schedule}, loaded in a capability: the control port lists its schedule,
 * pauses and resumes it, and runs it now, which starts the flow with the firing bound to its
 * inputs. The schedule is hourly, so no scheduled time comes due during a test: every start is
 * one the test asks for, and nothing depends on the time a test takes.
 */
class ScheduleTriggerIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String FLOW = "finance.nightly-reconcile";
    private static final String DONE = "finance.reconciliation-done";
    private static final String SEALING_KEY = java.util.Base64.getEncoder().encodeToString(
            new byte[16]);

    @TempDir
    Path folder;

    private final HttpClient client = HttpClient.newHttpClient();
    private final List<HttpServer> servers = new ArrayList<>();
    /** The days the ledger was asked to reconcile. */
    private final List<String> reconciled = new CopyOnWriteArrayList<>();
    /** What a reconciliation waits for before it answers, when a test holds the run. */
    private final AtomicReference<CountDownLatch> held = new AtomicReference<>();
    private Capability capability;
    /** Whether the capability declares nothing of MCP Events but the schedule. */
    private boolean scheduleOnly;
    /** Whether the capability declares no MCP Events at all: neither the schedule nor an event. */
    private boolean noEvents;
    /** The capability's title, which its schedule state is kept under. */
    private String title = "Finance";
    private int upstreamPort;
    private int controlPort;

    @AfterEach
    void stop() throws Exception {
        CountDownLatch holding = held.get();
        if (holding != null) {
            holding.countDown();
        }
        if (capability != null) {
            capability.stop();
        }
        StaleSchedules.grace = SourceCheckpoints.PRUNE_GRACE;
        servers.forEach(server -> server.stop(0));
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** The ledger: {@code /api/days?day=...} reconciles a day, once the test lets it. */
    private int upstream() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/api/days", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            reconciled.add(query == null ? "" : query.substring("day=".length()));
            CountDownLatch holding = held.get();
            if (holding != null) {
                try {
                    holding.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] body = "{\"status\":\"reconciled\"}".getBytes(StandardCharsets.UTF_8);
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

    private Capability load(String durability) throws Exception {
        String yaml = """
                ikanos: "%s"
                info:
                  title: %s
                  description: Reconciles the ledger on a schedule
                capability:
                  consumes:
                    - type: http
                      namespace: ledger
                      baseUri: "http://127.0.0.1:%d/api"
                      resources:
                        days:
                          path: /days
                          operations:
                            reconcile-day:
                              method: GET
                              inputParameters:
                                day: { in: query }
                  aggregates:
                    - title: Finance
                      namespace: finance
                      events:
                        reconciliation-done:
                          description: A day was reconciled
                          outputParameters:
                            day: { type: string, required: true }
                      flows:
                        nightly-reconcile:
                          description: Reconciles the day's ledger
                          on:
                            schedule:
                              everyMs: 3600000
                            with: { day: "$.data.scheduledAt" }
                          inputParameters:
                            day: { type: string, description: The day, required: true }
                          steps:
                            - name: reconcile
                              type: call
                              what: ledger.reconcile-day
                              with: { day: "{{day}}" }
                            - name: report
                              type: emit
                              event: finance.reconciliation-done
                              with: { day: "{{day}}" }
                  exposes:
                    - type: control
                      address: localhost
                      port: %d
                %s
                """.formatted(VersionHelper.getSchemaVersion(), title, upstreamPort,
                controlPort, durability);
        if (noEvents) {
            String on = """
                          on:
                            schedule:
                              everyMs: 3600000
                            with: { day: "$.data.scheduledAt" }
                """;
            assertTrue(yaml.contains(on), yaml);
            yaml = yaml.replace(on, "");
        }
        if (scheduleOnly || noEvents) {
            String contract = """
                          events:
                            reconciliation-done:
                              description: A day was reconciled
                              outputParameters:
                                day: { type: string, required: true }
                    """;
            String report = """
                                - name: report
                                  type: emit
                                  event: finance.reconciliation-done
                                  with: { day: "{{day}}" }
                    """;
            assertTrue(yaml.contains(contract) && yaml.contains(report), yaml);
            yaml = yaml.replace(contract, "").replace(report, "");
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

    private List<String> done() {
        EventLog log = capability.getEvents().log();
        List<String> days = new ArrayList<>();
        for (LoggedEvent logged : log.read(Set.of(DONE), 0, 100).events()) {
            days.add(EventEnvelope.of(logged).data().path("day").asString());
        }
        return days;
    }

    private static void await(BooleanSupplier condition, String what) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertTrue(condition.getAsBoolean(), what);
    }

    private HttpResponse<String> control(String method, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + controlPort + path))
                .method(method, HttpRequest.BodyPublishers.noBody())
                .header("Accept", "application/json").build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode schedule() {
        try {
            HttpResponse<String> response = control("GET", "/events/schedules");
            assertEquals(200, response.statusCode(), response.body());
            JsonNode schedules = JSON.readTree(response.body()).path("schedules");
            assertEquals(1, schedules.size(), response.body());
            return schedules.get(0);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Waits until the schedule was read once: its cursor is the time it was first loaded. */
    private String awaitCursor() throws Exception {
        await(() -> schedule().has("cursor"), "the schedule's first read");
        return schedule().path("cursor").asString();
    }

    private JsonNode act(String action, int status) throws Exception {
        HttpResponse<String> response = control("POST", "/events/schedules/" + FLOW + "/"
                + action);
        assertEquals(status, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }

    @Test
    void scheduleShouldBeListedWithItsNextTimeAPeriodAfterItsFirstLoad() throws Exception {
        start(local());

        String cursor = awaitCursor();
        JsonNode listed = schedule();

        assertEquals(FLOW, listed.path("flow").asString());
        assertEquals("every 3600000 ms", listed.path("form").asString());
        assertFalse(listed.path("paused").asBoolean(true));
        assertEquals(Instant.parse(cursor).plus(Duration.ofHours(1)).toString(),
                listed.path("next").asString());
        assertEquals(0, listed.path("fired").asInt(-1));
        // Loaded: nothing fires before the next scheduled time
        assertEquals(List.of(), reconciled);
    }

    @Test
    void runNowShouldStartTheFlowOnTheFiringWithoutMovingTheSchedule() throws Exception {
        start(local());
        String cursor = awaitCursor();

        JsonNode started = act("run", 202);

        assertTrue(started.path("started").asBoolean(), started.toString());
        String scheduledAt = started.path("scheduledAt").asString();
        assertEquals(FLOW + "@" + scheduledAt, started.path("eventId").asString());
        await(() -> done().contains(scheduledAt), "the reconciliation of " + scheduledAt);
        // The firing's scheduled time went to the flow's input, and to the upstream call
        assertEquals(List.of(scheduledAt), reconciled);
        JsonNode listed = schedule();
        assertEquals(cursor, listed.path("cursor").asString());
        assertEquals(1, listed.path("fired").asInt());
        assertEquals("started", listed.path("last").path("status").asString());
    }

    @Test
    void pauseAndCursorShouldBeKeptAcrossARestartUnderLocal() throws Exception {
        start(local());
        String cursor = awaitCursor();

        JsonNode paused = act("pause", 200);
        assertTrue(paused.path("paused").asBoolean(), paused.toString());
        assertFalse(paused.has("next"), paused.toString());

        restart(local());
        JsonNode listed = schedule();
        assertTrue(listed.path("paused").asBoolean(), listed.toString());
        assertEquals(cursor, listed.path("cursor").asString());

        JsonNode resumed = act("resume", 200);
        assertFalse(resumed.path("paused").asBoolean(true), resumed.toString());
        assertEquals(Instant.parse(cursor).plus(Duration.ofHours(1)).toString(),
                resumed.path("next").asString());
    }

    @Test
    void runNowShouldBeRefusedWhileAJournaledRunIsGoing() throws Exception {
        assertRunNowIsRefusedWhileARunIsGoing(local());
    }

    @Test
    void runNowShouldBeRefusedWhileAnUnjournaledRunIsGoing() throws Exception {
        assertRunNowIsRefusedWhileARunIsGoing("");
    }

    private void assertRunNowIsRefusedWhileARunIsGoing(String durability) throws Exception {
        start(durability);
        awaitCursor();
        CountDownLatch holding = new CountDownLatch(1);
        held.set(holding);

        act("run", 202);
        await(() -> reconciled.size() == 1, "the run reaching the ledger");
        JsonNode refused = act("run", 409);

        // overlap: skip, the default: a second run does not start beside the first
        assertFalse(refused.path("started").asBoolean(true), refused.toString());
        assertEquals("overlap", refused.path("reason").asString());
        assertEquals(1, reconciled.size());
        assertEquals(1, schedule().path("skipped").path("overlap").asInt());

        held.set(null);
        holding.countDown();
        await(() -> done().size() == 1, "the held run ending");
    }

    @Test
    void scheduleShouldBeOperatedInACapabilityThatDeclaresNoOtherEvent() throws Exception {
        scheduleOnly = true;
        start("");
        awaitCursor();

        act("run", 202);

        await(() -> reconciled.size() == 1, "the run reaching the ledger");
        assertEquals(1, schedule().path("fired").asInt());
    }

    // ── The schedule state of a capability, and of another on the same store (#1566) ──

    /** The schedule entries the store keeps, whatever the capability: read with the store closed. */
    private List<String> storedScheduleEntries() throws Exception {
        try (io.ikanos.durable.store.Stores stores = io.ikanos.durable.store.StoreProvider
                .find("h2").orElseThrow().open(java.util.Map.of("path",
                        folder.resolve("store").toString()))) {
            List<String> ids = new ArrayList<>();
            for (String name : List.of(SourceCheckpoints.NAME, SourceCheckpoints.PAUSED_NAME)) {
                stores.subscriptions().list(name).forEach(entry -> ids.add(entry.id()));
            }
            return ids;
        }
    }

    private void stopCapability() throws Exception {
        capability.stop();
        capability = null;
    }

    @Test
    void capabilityLoadedWithoutEventsShouldRemoveItsScheduleStateSoTheScheduleStartsAgainFromNow()
            throws Exception {
        start(local());
        String cursor = awaitCursor();
        act("pause", 200);
        stopCapability();
        assertEquals(2, storedScheduleEntries().size());

        // The next version declares no MCP Events: no runtime, and still the state is removed,
        // here without waiting to see the lease free for ten minutes
        StaleSchedules.grace = Duration.ZERO;
        noEvents = true;
        start(local());
        assertNull(capability.getEvents());
        stopCapability();
        assertEquals(List.of(), storedScheduleEntries());

        // The schedule is declared again: it starts from now, not paused
        noEvents = false;
        Thread.sleep(5);
        start(local());
        String restarted = awaitCursor();

        assertTrue(Instant.parse(restarted).isAfter(Instant.parse(cursor)),
                restarted + " after " + cursor);
        assertFalse(schedule().path("paused").asBoolean(true));
    }

    @Test
    void anotherCapabilityOnTheSameStoreShouldLeaveTheScheduleStateOfThisOne() throws Exception {
        start(local());
        String cursor = awaitCursor();
        act("pause", 200);
        stopCapability();
        List<String> entries = storedScheduleEntries();

        // Another capability, on the same store, which declares no MCP Events: it would remove
        // at once what it took for its own
        StaleSchedules.grace = Duration.ZERO;
        title = "Treasury";
        noEvents = true;
        start(local());
        stopCapability();
        assertEquals(entries, storedScheduleEntries());

        // And one that declares the same flow's schedule: it has its own state
        noEvents = false;
        start(local());
        awaitCursor();
        assertFalse(schedule().path("paused").asBoolean(true));
        // Its purge removes nothing of the first capability's
        assertEquals(0, capability.getEvents().purge().path("schedules").asInt(-1));
        stopCapability();

        title = "Finance";
        start(local());
        assertEquals(cursor, awaitCursor());
        assertTrue(schedule().path("paused").asBoolean(false));
    }

    @Test
    void controlPortShouldAnswer404ForAFlowWithoutScheduleAndAnUnknownAction()
            throws Exception {
        start("");

        assertEquals(404, control("POST", "/events/schedules/finance.unknown/run")
                .statusCode());
        assertEquals(404, control("POST", "/events/schedules/" + FLOW + "/stop").statusCode());
        assertEquals(405, control("POST", "/events/schedules").statusCode());
    }
}
