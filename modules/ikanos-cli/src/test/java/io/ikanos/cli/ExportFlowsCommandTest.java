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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;
import io.ikanos.Cli;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.validation.SubmittedFlowValidator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

class ExportFlowsCommandTest {

    private static final String HASH_A = "a".repeat(63) + "1";
    private static final String HASH_B = "b".repeat(63) + "2";

    /** A parameterized flow, as the engine keeps it. */
    private static final String FLOW = """
            {"mappings":[{"target":"names","value":"$.fleet.ships[?(@.flag == '<value>')].name"}],
             "steps":[{"name":"fleet","type":"call","what":"list-ships",
                       "with":{"status":"<value>"}},
                      {"name":"send","type":"call","what":"notify",
                       "with":{"text":"<value>{{fleet.count}}"}}]}""";

    /** {@link #FLOW} as a log line writes it, and its hash. */
    private static final String LOGGED = FLOW.replace("\n", "");
    private static final String LOGGED_HASH = hashOf(LOGGED);
    /** Another logged flow, and its hash. */
    private static final String OTHER =
            "{\"steps\":[{\"name\":\"fleet\",\"type\":\"call\",\"what\":\"list-ships\"}]}";
    private static final String OTHER_HASH = hashOf(OTHER);

    private static String hashOf(String flow) {
        return SubmittedFlowValidator.hash(IkanosMappers.json().readTree(flow));
    }

    private static final String LIST = """
            {"flows":[
              {"namespace":"fleet","hash":"%s","runs":3,"callers":2,
               "tools":["list-ships","notify"],"lastRun":"2026-12-21T10:15:30.123Z"},
              {"namespace":"fleet","hash":"%s","runs":9,"callers":1,
               "tools":["list-ships"],"lastRun":"2026-12-21T09:00:00Z"}],
             "maxFlows":1000}""".formatted(HASH_A, HASH_B);

    @TempDir
    Path dir;

    private HttpServer server;
    private int port;
    private final PrintStream originalOut = System.out;
    private final PrintStream originalErr = System.err;
    private ByteArrayOutputStream out;
    private ByteArrayOutputStream err;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        port = server.getAddress().getPort();
        out = new ByteArrayOutputStream();
        err = new ByteArrayOutputStream();
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void tearDown() {
        System.setOut(originalOut);
        System.setErr(originalErr);
        server.stop(0);
    }

    private void serve(String path, int status, String body) {
        server.createContext(path, exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
    }

    private int run(String... arguments) {
        String[] all = new String[arguments.length + 4];
        all[0] = "export";
        all[1] = "flows";
        all[2] = "--port";
        all[3] = String.valueOf(port);
        System.arraycopy(arguments, 0, all, 4, arguments.length);
        return new CommandLine(new Cli()).execute(all);
    }

    @Test
    void exportFlowsShouldListTheFlowsOfTheControlPort() {
        serve("/code-mode/flows", 200, LIST);
        server.start();

        assertEquals(0, run());

        String output = out.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("HASH"), output);
        assertTrue(output.contains(HASH_A.substring(0, 12)), output);
        assertTrue(output.contains("2026-12-21 10:15:30"), output);
        assertTrue(output.contains("list-ships, notify"), output);
        assertTrue(output.indexOf(HASH_A.substring(0, 12))
                < output.indexOf(HASH_B.substring(0, 12)), output);
    }

    @Test
    void exportFlowsShouldWriteAFlowMarkedAsAgentWrittenWhenGivenItsHashPrefix()
            throws Exception {
        serve("/code-mode/flows", 200, LIST);
        serve("/code-mode/flows/" + HASH_A, 200,
                "{\"hash\":\"" + HASH_A + "\",\"flow\":" + FLOW + "}");
        server.start();
        Path file = dir.resolve("flow.yaml");

        assertEquals(0, run("aaaaaaa", "-o", file.toString()), err.toString());

        String yaml = Files.readString(file);
        assertTrue(yaml.startsWith("# Agent-written flow " + HASH_A), yaml);
        assertTrue(yaml.contains("what: \"list-ships\"") || yaml.contains("what: list-ships"),
                yaml);
        assertTrue(yaml.contains("<value>"), yaml);
        assertEquals("notify", IkanosMappers.yaml().readTree(yaml).path("steps").path(1)
                .path("what").asString());
    }

    @Test
    void exportFlowsShouldRefuseAFlowThatDoesNotValidateAgain() {
        serve("/code-mode/flows", 200, LIST);
        serve("/code-mode/flows/" + HASH_B, 200, "{\"flow\":{\"steps\":[{\"name\":\"s\","
                + "\"type\":\"script\",\"language\":\"javascript\"}]}}");
        server.start();

        assertEquals(1, run(HASH_B.substring(0, 8)));

        assertTrue(err.toString(StandardCharsets.UTF_8).contains("does not validate again"),
                err.toString());
        assertFalse(out.toString(StandardCharsets.UTF_8).contains("Agent-written"));
    }

    @Test
    void exportFlowsShouldRefuseAHashPrefixThatIsTooShort() {
        serve("/code-mode/flows", 200, LIST);
        server.start();

        assertEquals(1, run("aaa"));

        assertTrue(err.toString(StandardCharsets.UTF_8).contains("at least 6"), err.toString());
    }

    @Test
    void exportFlowsShouldNameTheTokenVariableWhenTheControlPortRefuses() {
        serve("/code-mode/flows", 401, "{}");
        server.start();

        assertEquals(1, run());

        assertTrue(err.toString(StandardCharsets.UTF_8)
                .contains(ControlPortClient.TOKEN_VARIABLE), err.toString());
    }

    @Test
    void exportFlowsShouldReadTheFlowsOfALogFile() throws Exception {
        Path log = dir.resolve("engine.log");
        Files.write(log, List.of(
                "2026-12-21 10:00:00.000 INFO  CodeMode - Code mode run on 'fleet': flow "
                        + OTHER_HASH + " by alice, success (12 ms); flow: " + OTHER,
                "2026-12-21 10:00:01.000 INFO  Other - unrelated line",
                "2026-12-21 10:00:02.000 INFO  CodeMode - Code mode run on 'fleet': flow "
                        + LOGGED_HASH + " by alice, success (9 ms); flow: " + LOGGED,
                "2026-12-21 10:00:03.000 INFO  CodeMode - Code mode run on 'fleet': flow "
                        + LOGGED_HASH + " by bob, error (9 ms); flow: " + LOGGED,
                "2026-12-21 10:00:04.000 INFO  CodeMode - Code mode run on 'cargo': flow "
                        + LOGGED_HASH + " by bob, success (9 ms); flow: " + LOGGED));
        server.start();

        assertEquals(0, run("--from", log.toString(), "--namespace", "fleet"));

        String output = out.toString(StandardCharsets.UTF_8);
        String[] lines = output.split("\\R");
        assertEquals(3, lines.length, output);
        assertTrue(lines[1].startsWith(LOGGED_HASH.substring(0, 12)), output);
        assertTrue(lines[1].contains("2026-12-21 10:00:03"), output);
        assertTrue(lines[1].contains("list-ships, notify"), output);
    }

    @Test
    void yamlShouldAcceptAFlowPastTheDefaultLimitsThatItsEndpointRaised() throws Exception {
        // An endpoint may raise maxSteps to 200: its flows still export
        StringBuilder steps = new StringBuilder();
        for (int i = 0; i < 150; i++) {
            steps.append(i == 0 ? "" : ",").append("{\"name\":\"s").append(i)
                    .append("\",\"type\":\"call\",\"what\":\"list-ships\"}");
        }
        JsonNode tree = IkanosMappers.json().readTree("{\"steps\":[" + steps + "]}");

        String yaml = ExportFlowsCommand.yaml(HASH_A, tree);

        assertTrue(yaml.startsWith("# Agent-written flow"), yaml);
    }

    @Test
    void yamlShouldAcceptAGuardThatItsPlaceholdersMakeLongerThanItsCap() throws Exception {
        // 40 literals like 'CA' (960 characters), now '<value>': past a guard's 1,024
        String guard = String.join(" || ",
                java.util.Collections.nCopies(40, "fleet.status == '<value>'"));
        ObjectNode tree = IkanosMappers.json().createObjectNode();
        tree.putArray("steps").add(IkanosMappers.json().createObjectNode()
                .put("name", "fleet").put("type", "call").put("what", "list-ships"))
                .add(IkanosMappers.json().createObjectNode().put("name", "send")
                        .put("type", "call").put("what", "notify").put("onlyIf", guard));
        assertTrue(guard.length() > 1024);

        String yaml = ExportFlowsCommand.yaml(HASH_A, tree);

        assertTrue(yaml.contains("'<value>'"), yaml);
    }

    @Test
    void exportFlowsShouldReadALogFileWithBytesThatAreNotUtf8() throws Exception {
        Path log = dir.resolve("engine.log");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.write("Caf".getBytes(StandardCharsets.US_ASCII));
        bytes.write(0xE9);
        bytes.write('\n');
        bytes.write(("Code mode run on 'fleet': flow " + LOGGED_HASH
                + " by a, success (1 ms); flow: " + LOGGED + "\n")
                .getBytes(StandardCharsets.UTF_8));
        Files.write(log, bytes.toByteArray());
        server.start();

        assertEquals(0, run("--from", log.toString()), err.toString());

        assertTrue(out.toString(StandardCharsets.UTF_8).contains(LOGGED_HASH.substring(0, 12)));
    }

    @Test
    void exportFlowsShouldSkipALogLineWhoseFlowIsNotTheOneItNames() throws Exception {
        // A caller named like the line's own wording: the flow read would be {}
        Path log = dir.resolve("engine.log");
        Files.write(log, List.of(
                "Code mode run on 'fleet': flow " + LOGGED_HASH + " by a, error (1 ms); flow: {},"
                        + " success (1 ms); flow: " + LOGGED,
                "Code mode run on 'fleet': flow " + LOGGED_HASH + " by b, success (1 ms); flow: "
                        + LOGGED));
        server.start();

        assertEquals(0, run("--from", log.toString(), LOGGED_HASH.substring(0, 6)),
                err.toString());
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("notify"), out.toString());
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("Skipped 1 code mode log line"),
                err.toString());
    }

    @Test
    void exportFlowsShouldAskForANamespaceWhenTwoEndpointsRanTheFlow() throws Exception {
        Path log = dir.resolve("engine.log");
        Files.write(log, List.of(
                "Code mode run on 'fleet': flow " + LOGGED_HASH + " by a, success (1 ms); flow: "
                        + LOGGED,
                "Code mode run on 'cargo': flow " + LOGGED_HASH + " by a, success (1 ms); flow: "
                        + LOGGED));
        server.start();

        assertEquals(1, run("--from", log.toString(), LOGGED_HASH.substring(0, 6)));
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("--namespace"), err.toString());

        assertEquals(0, run("--from", log.toString(), "--namespace", "cargo",
                LOGGED_HASH.substring(0, 6)));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("# Agent-written flow"));
    }

    @Test
    void controlPortClientShouldSendTheTokenAsABearerCredential() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        server.createContext("/status", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.sendResponseHeaders(200, 2);
            exchange.getResponseBody().write("{}".getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        server.start();

        new ControlPortClient("http://localhost:" + port, "s3cr3t-token").get("/status");

        assertEquals("Bearer s3cr3t-token", authorization.get());
    }
}
