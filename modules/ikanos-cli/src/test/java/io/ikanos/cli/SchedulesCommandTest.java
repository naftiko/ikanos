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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;
import io.ikanos.Cli;
import io.ikanos.spec.util.IkanosMappers;

/** Unit tests of {@code ikanos schedules}, against a stub of the control port. */
public class SchedulesCommandTest {

    private static final String FLOW = "sales.nightly-reconcile";

    private HttpServer server;
    private int port;
    private final PrintStream originalOut = System.out;
    private final PrintStream originalErr = System.err;
    private ByteArrayOutputStream outCapture;
    private ByteArrayOutputStream errCapture;
    /** The requests the stub received, as {@code METHOD path}. */
    private final List<String> requests = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        port = server.getAddress().getPort();
        outCapture = new ByteArrayOutputStream();
        errCapture = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outCapture));
        System.setErr(new PrintStream(errCapture));
    }

    @AfterEach
    void tearDown() {
        System.setOut(originalOut);
        System.setErr(originalErr);
        server.stop(0);
    }

    private void answer(String path, int status, String body) {
        server.createContext(path, exchange -> {
            requests.add(exchange.getRequestMethod() + " "
                    + exchange.getRequestURI().getRawPath());
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                exchange.getResponseBody().write(bytes);
            }
            exchange.close();
        });
        server.start();
    }

    private int schedules(String... args) {
        String[] all = new String[args.length + 3];
        all[0] = "schedules";
        System.arraycopy(args, 0, all, 1, args.length);
        all[args.length + 1] = "--port";
        all[args.length + 2] = String.valueOf(port);
        return new CommandLine(new Cli()).execute(all);
    }

    @Test
    void listShouldShowNextTimeLastFiringAndPausedStateOfEachSchedule() {
        answer("/events/schedules", 200, """
                {"schedules":[
                  {"flow":"sales.nightly-reconcile","name":"sales.nightly-reconcile.schedule",
                   "form":"cron 0 2 * * * (Europe/Paris)","overlap":"skip","catchUp":"one",
                   "paused":false,"cursor":"2026-12-23T01:00:00Z","next":"2999-12-24T01:00:00Z",
                   "last":{"scheduledAt":"2026-12-23T01:00:00Z","at":"2026-12-23T01:00:00.120Z",
                           "status":"started"},
                   "fired":3,"skipped":{}},
                  {"flow":"sales.hourly-sync","name":"sales.hourly-sync.schedule",
                   "form":"every 3600000 ms","overlap":"skip","catchUp":"one",
                   "paused":true,"cursor":"2026-12-23T09:00:00Z","fired":0,"skipped":{}}
                ]}""");

        int exitCode = schedules("list");

        assertEquals(0, exitCode);
        List<String> lines = outCapture.toString().lines().toList();
        assertEquals(3, lines.size(), outCapture.toString());
        assertEquals(List.of("FLOW", "FORM", "NEXT", "LAST", "LAST STATUS", "PAUSED"),
                List.of(lines.get(0).split(" {2,}")));
        assertEquals(List.of(FLOW, "cron 0 2 * * * (Europe/Paris)", "2999-12-24T01:00:00Z",
                "2026-12-23T01:00:00Z", "started", "no"),
                List.of(lines.get(1).split(" {2,}")));
        assertEquals(List.of("sales.hourly-sync", "every 3600000 ms", "-", "-", "-", "yes"),
                List.of(lines.get(2).split(" {2,}")));
        assertEquals(List.of("GET /events/schedules"), requests);
    }

    @Test
    void listShouldAlignTheColumnsOfEveryLine() {
        answer("/events/schedules", 200, """
                {"schedules":[
                  {"flow":"a.b","form":"every 60000 ms","paused":false,
                   "next":"2999-12-24T01:00:00Z"},
                  {"flow":"sales.nightly-reconcile","form":"cron 0 2 * * * (UTC)",
                   "paused":false,"next":"2999-12-24T02:00:00Z"}
                ]}""");

        schedules("list");

        List<String> lines = outCapture.toString().lines().toList();
        assertEquals(lines.get(0).indexOf("NEXT"), lines.get(1).indexOf("2999-12-24T01"));
        assertEquals(lines.get(0).indexOf("NEXT"), lines.get(2).indexOf("2999-12-24T02"));
    }

    @Test
    void listShouldShowTheIdAndNextTimeOfASchedulesCreatedAtRunTime() throws Exception {
        List<String> lines = SchedulesListCommand.table(IkanosMappers.json().readTree("""
                [{"flow":"sales.nightly-reconcile","form":"every 3600000 ms","paused":false,
                  "next":"2999-12-24T01:00:00Z"},
                 {"scheduleId":"sch_1","kind":"agent","flow":"sales.remind","form":"at",
                  "nextAt":"2999-12-25T08:00:00Z"}]"""));

        assertEquals(List.of("ID", "FLOW", "FORM", "NEXT", "LAST", "LAST STATUS", "PAUSED"),
                List.of(lines.get(0).split(" {2,}")));
        assertEquals(List.of("-", FLOW, "every 3600000 ms", "2999-12-24T01:00:00Z", "-", "-",
                "no"), List.of(lines.get(1).split(" {2,}")));
        assertEquals(List.of("sch_1", "sales.remind", "at", "2999-12-25T08:00:00Z", "-", "-",
                "no"), List.of(lines.get(2).split(" {2,}")));
    }

    @Test
    void listShouldSayWhenTheCapabilityHasNoSchedule() {
        answer("/events/schedules", 200, "{\"schedules\":[]}");

        int exitCode = schedules("list");

        assertEquals(0, exitCode);
        assertTrue(outCapture.toString().contains("No schedules found."));
    }

    @Test
    void listShouldFailWhenTheControlPortDoesNotServeSchedules() {
        // What a capability that declares no MCP Events answers: no route, so no JSON
        answer("/events/schedules", 404, "<html><body>Not Found</body></html>");

        int exitCode = schedules("list");

        assertEquals(1, exitCode);
        assertTrue(errCapture.toString().contains("The control port does not serve schedules"
                + " (/events/schedules returned HTTP 404)"), errCapture.toString());
        assertTrue(errCapture.toString().contains("on a schedule"), errCapture.toString());
        assertTrue(errCapture.toString().contains("check --address and --port"),
                errCapture.toString());
    }

    @Test
    void resumeShouldNotPrintAsNextATimeMissedDuringThePause() {
        // Right after a resume the schedule has not read the clock yet: its next time is the
        // first one it missed
        answer("/events/schedules/" + FLOW + "/resume", 200,
                "{\"flow\":\"" + FLOW + "\",\"paused\":false,"
                        + "\"next\":\"2020-01-01T02:00:00Z\"}");

        int exitCode = schedules("resume", FLOW);

        assertEquals(0, exitCode);
        assertEquals("Schedule of " + FLOW + ": ACTIVE, a scheduled time is due",
                outCapture.toString().strip());
    }

    @Test
    void resumeShouldSayThatTimesMissedDuringAPauseAreSkippedWhenTheScheduleCatchesNothingUp() {
        answer("/events/schedules/" + FLOW + "/resume", 200,
                "{\"flow\":\"" + FLOW + "\",\"paused\":false,\"catchUp\":\"none\","
                        + "\"next\":\"2020-01-01T02:00:00Z\"}");

        int exitCode = schedules("resume", FLOW);

        assertEquals(0, exitCode);
        assertEquals("Schedule of " + FLOW + ": ACTIVE, a scheduled time has come; those missed"
                + " during a pause are skipped (catchUp: none)", outCapture.toString().strip());
    }

    @Test
    void listShouldShowAsDueANextTimeThatHasCome() throws Exception {
        List<String> lines = SchedulesListCommand.table(IkanosMappers.json().readTree("""
                [{"flow":"sales.nightly-reconcile","form":"every 3600000 ms","paused":false,
                  "next":"2020-01-01T02:00:00Z"}]"""));

        assertEquals(List.of(FLOW, "every 3600000 ms", "due", "-", "-", "no"),
                List.of(lines.get(1).split(" {2,}")));
    }

    @Test
    void listShouldFailWhenTheControlPortRequiresACredential() {
        answer("/events/schedules", 401, "");

        int exitCode = schedules("list");

        assertEquals(1, exitCode);
        assertTrue(errCapture.toString().contains("The control port refused the request"
                + " (HTTP 401)"), errCapture.toString());
    }

    @Test
    void listShouldReportAnUnexpectedStatusWithItsError() {
        answer("/events/schedules", 500, "{\"error\":\"boom\"}");

        int exitCode = schedules("list");

        assertEquals(1, exitCode);
        assertTrue(errCapture.toString().contains("/events/schedules returned HTTP 500: boom"),
                errCapture.toString());
    }

    @Test
    void listShouldFailWhenASuccessAnswerIsNotTheControlPorts() {
        // Another server at this address, which answers 200 to any path
        answer("/", 200, "<html><body>Welcome</body></html>");

        int exitCode = schedules("list");

        assertEquals(1, exitCode);
        assertEquals("", outCapture.toString());
        assertTrue(errCapture.toString().contains("/events/schedules did not answer as the"
                + " control port of Ikanos does"), errCapture.toString());
    }

    @Test
    void pauseShouldFailWhenASuccessAnswerIsNotTheControlPorts() {
        answer("/", 200, "{\"ok\":true}");

        int exitCode = schedules("pause", FLOW);

        assertEquals(1, exitCode);
        assertEquals("", outCapture.toString());
        assertTrue(errCapture.toString().contains("/events/schedules/" + FLOW
                + "/pause did not answer as the control port of Ikanos does"),
                errCapture.toString());
    }

    @Test
    void runShouldFailWhenASuccessAnswerIsNotTheControlPorts() {
        answer("/", 200, "");

        int exitCode = schedules("run", FLOW);

        assertEquals(1, exitCode);
        assertEquals("", outCapture.toString());
        assertTrue(errCapture.toString().contains("/run did not answer as the control port of"
                + " Ikanos does"), errCapture.toString());
    }

    @Test
    void pauseShouldReportAnUnexpectedStatusWithThePathThatWasAsked() {
        answer("/events/schedules/" + FLOW + "/pause", 500, "{\"error\":\"boom\"}");

        int exitCode = schedules("pause", FLOW);

        assertEquals(1, exitCode);
        assertTrue(errCapture.toString().contains("/events/schedules/" + FLOW
                + "/pause returned HTTP 500: boom"), errCapture.toString());
    }

    @Test
    void listShouldReturnOneWhenUnreachable() {
        int exitCode = new CommandLine(new Cli()).execute("schedules", "list", "--port", "1");

        assertEquals(1, exitCode);
        assertTrue(errCapture.toString().contains("Cannot connect to control port"));
    }

    @Test
    void pauseShouldPostThePauseAndPrintThePausedSchedule() {
        answer("/events/schedules/" + FLOW + "/pause", 200,
                "{\"flow\":\"" + FLOW + "\",\"paused\":true}");

        int exitCode = schedules("pause", FLOW);

        assertEquals(0, exitCode);
        assertEquals(List.of("POST /events/schedules/" + FLOW + "/pause"), requests);
        assertEquals("Schedule of " + FLOW + ": PAUSED", outCapture.toString().strip());
    }

    @Test
    void resumeShouldPostTheResumeAndPrintTheNextTime() {
        answer("/events/schedules/" + FLOW + "/resume", 200,
                "{\"flow\":\"" + FLOW + "\",\"paused\":false,\"next\":\"2999-12-24T01:00:00Z\"}");

        int exitCode = schedules("resume", FLOW);

        assertEquals(0, exitCode);
        assertEquals(List.of("POST /events/schedules/" + FLOW + "/resume"), requests);
        assertEquals("Schedule of " + FLOW + ": ACTIVE, next at 2999-12-24T01:00:00Z",
                outCapture.toString().strip());
    }

    @Test
    void pauseShouldFailWithTheControlPortsErrorWhenTheFlowHasNoSchedule() {
        answer("/events/schedules/sales.unknown/pause", 404,
                "{\"error\":\"Flow 'sales.unknown' has no schedule\"}");

        int exitCode = schedules("pause", "sales.unknown");

        assertEquals(1, exitCode);
        assertTrue(errCapture.toString().contains("Error: Flow 'sales.unknown' has no schedule"),
                errCapture.toString());
        assertTrue(errCapture.toString().contains("ikanos schedules list"),
                errCapture.toString());
    }

    @Test
    void pauseShouldFailWhenThePauseCannotBeRecorded() {
        answer("/events/schedules/" + FLOW + "/pause", 503,
                "{\"error\":\"The store is not available\"}");

        int exitCode = schedules("pause", FLOW);

        assertEquals(1, exitCode);
        assertTrue(errCapture.toString().contains("Error: The store is not available"),
                errCapture.toString());
    }

    @Test
    void pauseShouldRequireAFlow() {
        int exitCode = new CommandLine(new Cli()).execute("schedules", "pause");

        assertEquals(2, exitCode);
        assertTrue(errCapture.toString().contains("<flow>"), errCapture.toString());
    }

    @Test
    void runShouldPostTheRunAndPrintTheEventThatStartedTheFlow() {
        answer("/events/schedules/" + FLOW + "/run", 202, "{\"flow\":\"" + FLOW
                + "\",\"started\":true,\"eventId\":\"" + FLOW + "@2026-12-24T10:00:00Z\","
                + "\"scheduledAt\":\"2026-12-24T10:00:00Z\"}");

        int exitCode = schedules("run", FLOW);

        assertEquals(0, exitCode);
        assertEquals(List.of("POST /events/schedules/" + FLOW + "/run"), requests);
        assertEquals("Started " + FLOW + " (event " + FLOW + "@2026-12-24T10:00:00Z)",
                outCapture.toString().strip());
    }

    @Test
    void runShouldFailWithTheReasonWhenARunIsStillGoing() {
        answer("/events/schedules/" + FLOW + "/run", 409,
                "{\"flow\":\"" + FLOW + "\",\"started\":false,\"reason\":\"overlap\"}");

        int exitCode = schedules("run", FLOW);

        assertEquals(1, exitCode);
        assertFalse(outCapture.toString().contains("Started"));
        assertTrue(errCapture.toString().contains(FLOW + " was not started: a run of the flow"
                + " is still going (overlap)"), errCapture.toString());
    }

    @Test
    void runShouldFailWithTheReasonWhenTheGuardDoesNotHold() {
        answer("/events/schedules/" + FLOW + "/run", 409, "{\"flow\":\"" + FLOW
                + "\",\"started\":false,\"reason\":\"guard\",\"eventId\":\"e\"}");

        int exitCode = schedules("run", FLOW);

        assertEquals(1, exitCode);
        assertTrue(errCapture.toString().contains("on.when does not hold (guard)"),
                errCapture.toString());
    }

    @Test
    void runShouldFailWhenTheFlowHasNoSchedule() {
        answer("/events/schedules/sales.unknown/run", 404,
                "{\"error\":\"Flow 'sales.unknown' has no schedule\"}");

        int exitCode = schedules("run", "sales.unknown");

        assertEquals(1, exitCode);
        assertTrue(errCapture.toString().contains("Error: Flow 'sales.unknown' has no schedule"),
                errCapture.toString());
    }

    @Test
    void actionPathShouldEncodeTheFlowName() {
        assertEquals("/events/schedules/a%2Fb%20c/run",
                SchedulesCommand.actionPath("a/b c", "run"));
    }

    @Test
    void schedulesCommandShouldPrintHelpHintWhenRun() {
        new SchedulesCommand().run();

        assertTrue(outCapture.toString().contains("ikanos schedules --help"));
    }
}
