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
package io.ikanos.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;
import io.ikanos.Capability;
import io.ikanos.Cli;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * Integration tests of {@code ikanos schedules} (#1565) against the control port of a running
 * capability whose flow has an hourly schedule: nothing fires by itself during a test, so every
 * run of the flow is one a test asked for.
 */
public class SchedulesCommandIntegrationTest {

    private static final String FLOW = "finance.nightly-reconcile";

    private final PrintStream originalOut = System.out;
    private final PrintStream originalErr = System.err;
    /** The days the ledger was asked to reconcile. */
    private final List<String> reconciled = new CopyOnWriteArrayList<>();
    /** What a reconciliation waits for before it answers, when a test holds the run. */
    private final AtomicReference<CountDownLatch> held = new AtomicReference<>();
    private HttpServer upstream;
    private Capability capability;
    private int controlPort;
    private String out;
    private String err;

    @BeforeEach
    void startCapability() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        upstream.createContext("/api/days", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            reconciled.add(query == null ? "" : query);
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
            try (OutputStream response = exchange.getResponseBody()) {
                response.write(body);
            }
        });
        upstream.start();
        controlPort = freePort();
        capability = load(true);
        capability.start();
    }

    @AfterEach
    void stopCapability() throws Exception {
        System.setOut(originalOut);
        System.setErr(originalErr);
        CountDownLatch holding = held.get();
        if (holding != null) {
            holding.countDown();
        }
        if (capability != null) {
            capability.stop();
        }
        upstream.stop(0);
    }

    private Capability load(boolean scheduled) throws Exception {
        String yaml = """
                ikanos: "%s"
                info:
                  title: Finance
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
                  exposes:
                    - type: control
                      address: localhost
                      port: %d
                """.formatted(VersionHelper.getSchemaVersion(), upstream.getAddress().getPort(),
                controlPort);
        if (!scheduled) {
            String on = """
                          on:
                            schedule:
                              everyMs: 3600000
                            with: { day: "$.data.scheduledAt" }
                """;
            assertTrue(yaml.contains(on), yaml);
            yaml = yaml.replace(on, "");
        }
        return new Capability(IkanosMappers.yaml().readValue(yaml, IkanosSpec.class));
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** Runs {@code ikanos schedules <args> --port <control port>}, capturing what it prints. */
    private int schedules(String... args) {
        String[] all = new String[args.length + 3];
        all[0] = "schedules";
        System.arraycopy(args, 0, all, 1, args.length);
        all[args.length + 1] = "--port";
        all[args.length + 2] = String.valueOf(controlPort);
        ByteArrayOutputStream outCapture = new ByteArrayOutputStream();
        ByteArrayOutputStream errCapture = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outCapture, true));
        System.setErr(new PrintStream(errCapture, true));
        try {
            return new CommandLine(new Cli()).execute(all);
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
            out = outCapture.toString();
            err = errCapture.toString();
        }
    }

    /** The cells of the line of the flow in {@code ikanos schedules list}. */
    private List<String> listed() {
        assertEquals(0, schedules("list"), err);
        List<String> lines = out.lines().toList();
        assertEquals(2, lines.size(), out);
        assertEquals(List.of("FLOW", "FORM", "NEXT", "LAST", "LAST STATUS", "PAUSED"),
                List.of(lines.get(0).split(" {2,}")));
        return List.of(lines.get(1).split(" {2,}"));
    }

    private static void await(BooleanSupplier condition, String what) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertTrue(condition.getAsBoolean(), what);
    }

    @Test
    void listShouldShowTheScheduleWithItsNextTime() {
        List<String> cells = listed();

        assertEquals(FLOW, cells.get(0));
        assertEquals("every 3600000 ms", cells.get(1));
        assertTrue(java.time.Instant.parse(cells.get(2)).isAfter(java.time.Instant.now()),
                out);
        assertEquals(List.of("-", "-", "no"), cells.subList(3, 6));
    }

    @Test
    void pauseThenResumeShouldChangeThePausedStateTheListShows() {
        assertEquals(0, schedules("pause", FLOW), err);
        assertEquals("Schedule of " + FLOW + ": PAUSED", out.strip());
        List<String> paused = listed();
        assertEquals("yes", paused.get(5));
        // A paused schedule has no next time
        assertEquals("-", paused.get(2));

        assertEquals(0, schedules("resume", FLOW), err);
        assertTrue(out.startsWith("Schedule of " + FLOW + ": ACTIVE, next at "), out);
        assertEquals("no", listed().get(5));
    }

    @Test
    void runShouldStartTheFlowNowAndTheListShouldShowItsLastFiring() throws Exception {
        assertEquals(0, schedules("run", FLOW), err);

        String ran = out.strip();
        assertTrue(ran.startsWith("Started " + FLOW + " (event " + FLOW + "@"), ran);
        await(() -> reconciled.size() == 1, "the run reaching the ledger");
        List<String> cells = listed();
        assertEquals("started", cells.get(4));
        // Its scheduled time is the time it was asked for, which the event's ID ends with
        assertEquals("Started " + FLOW + " (event " + FLOW + "@" + cells.get(3) + ")", ran);
    }

    @Test
    void runShouldFailWithTheOverlapReasonWhileARunIsStillGoing() throws Exception {
        CountDownLatch holding = new CountDownLatch(1);
        held.set(holding);
        assertEquals(0, schedules("run", FLOW), err);
        await(() -> reconciled.size() == 1, "the first run reaching the ledger");

        int exitCode = schedules("run", FLOW);

        assertEquals(1, exitCode);
        assertTrue(err.contains(FLOW + " was not started: a run of the flow is still going"
                + " (overlap)"), err);
        assertEquals(1, reconciled.size());
        held.set(null);
        holding.countDown();
    }

    @Test
    void commandsShouldFailWithTheControlPortsErrorWhenTheFlowHasNoSchedule() {
        for (String action : List.of("pause", "resume", "run")) {
            assertEquals(1, schedules(action, "finance.unknown"), action);
            assertTrue(err.contains("Error: Flow 'finance.unknown' has no schedule"), err);
        }
    }

    @Test
    void commandsShouldFailWhenTheCapabilityDeclaresNoEvents() throws Exception {
        capability.stop();
        capability = load(false);
        capability.start();

        assertEquals(1, schedules("list"));
        assertTrue(err.contains("The control port does not serve schedules"), err);
        assertEquals(1, schedules("pause", FLOW));
        assertTrue(err.contains("The control port does not serve schedules"), err);
    }

    @Test
    void listShouldFailWhenTheControlPortIsStopped() throws Exception {
        capability.stop();
        capability = null;

        assertEquals(1, schedules("list"));
        assertTrue(err.contains("Cannot connect to control port at http://localhost:"
                + controlPort), err);
    }
}
