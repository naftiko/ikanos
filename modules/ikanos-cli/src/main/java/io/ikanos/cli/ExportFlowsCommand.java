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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.validation.SubmittedFlowValidator;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * CLI command that exports the flows agents ran through declarative code mode, so that a flow
 * agents keep running can become an authored tool. It lists the distinct flows, or writes one as
 * YAML, from the control port ({@code GET /code-mode/flows}) or from the engine's log lines.
 *
 * <p>The flows are parameterized: every literal an agent wrote is {@code "<value>"}, and no input
 * value is kept. An exported flow is validated again before it is written.</p>
 */
@Command(
    name = "flows",
    mixinStandardHelpOptions = true,
    description = "Export the flows agents ran through code mode."
)
public class ExportFlowsCommand implements Callable<Integer> {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final Logger logger = LoggerFactory.getLogger(ExportFlowsCommand.class);

    /**
     * The limits an exported flow validates again under: the largest the schema allows, as the
     * endpoint that ran it may have raised its own, with no size limit, as {@code "<value>"} may
     * be longer than the literal it replaces, and one item per loop, as a loop's worst case is
     * the endpoint's to bound.
     */
    static final SubmittedFlowValidator.Limits EXPORT_LIMITS = new SubmittedFlowValidator.Limits(
            Integer.MAX_VALUE, 200, 10, 16, 1, Integer.MAX_VALUE);

    /** The line {@code CodeMode} logs for each run. */
    static final Pattern LOG_LINE = Pattern.compile("Code mode run on '(?<namespace>[^']*)': flow"
            + " (?<hash>[0-9a-f]{64}) by (?<caller>.*?), (?<outcome>success|stopped|error)"
            + " \\(\\d+ ms\\); flow: (?<flow>\\{.*})\\s*$");
    /** A leading timestamp of a log line, when its layout has one. */
    private static final Pattern TIMESTAMP =
            Pattern.compile("^(\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}:\\d{2})");
    /** The shortest hash prefix accepted. */
    static final int MIN_PREFIX = 6;

    @Mixin
    ControlPortMixin controlPort;

    @Parameters(index = "0", arity = "0..1",
            description = "Hash, or unique hash prefix, of the flow to write as YAML")
    String hash;

    @Option(names = {"-o", "--output"},
            description = "File to write the flow to (default: standard output)")
    Path output;

    @Option(names = "--namespace", description = "Only the flows of this MCP endpoint")
    String namespace;

    @Option(names = "--from",
            description = "Read the engine's log file instead of the control port")
    Path from;

    /** One distinct flow, as the control port or the log gives it. */
    record Flow(String namespace, String hash, long runs, int callers, List<String> tools,
            String lastRun, JsonNode flow) {
    }

    @Override
    public Integer call() {
        try {
            List<Flow> flows = from != null ? fromLog(from) : fromControlPort();
            if (namespace != null) {
                flows = flows.stream().filter(f -> f.namespace().equals(namespace)).toList();
            }
            return hash == null ? list(flows) : export(flows);
        } catch (ControlPortClient.ControlPortUnreachableException e) {
            ControlPortMixin.printUnreachableError(controlPort.baseUrl());
            return 1;
        } catch (CommandException e) {
            System.err.println("Error: " + e.getMessage());
            return 1;
        } catch (Exception e) {
            System.err.println("Error: " + e.getMessage());
            logger.debug("Export flows command failed", e);
            return 1;
        }
    }

    private int list(List<Flow> flows) {
        if (flows.isEmpty()) {
            System.out.println("No code mode flow found.");
            return 0;
        }
        System.out.println(String.format("%-12s  %-5s  %-7s  %-19s  %s", "HASH", "RUNS",
                "CALLERS", "LAST RUN", "TOOLS"));
        for (Flow flow : flows) {
            System.out.println(String.format("%-12s  %-5d  %-7d  %-19s  %s",
                    flow.hash().substring(0, 12), flow.runs(), flow.callers(),
                    shortTime(flow.lastRun()), String.join(", ", flow.tools())));
        }
        return 0;
    }

    private int export(List<Flow> flows) throws Exception {
        if (hash.length() < MIN_PREFIX) {
            throw new CommandException("Give at least " + MIN_PREFIX + " characters of the hash");
        }
        List<Flow> matches = flows.stream().filter(f -> f.hash().startsWith(hash)).toList();
        if (matches.isEmpty()) {
            throw new CommandException("No code mode flow has a hash starting with " + hash);
        }
        if (matches.stream().map(Flow::hash).distinct().count() > 1) {
            throw new CommandException("Several flows have a hash starting with " + hash
                    + ": give more characters");
        }
        if (matches.size() > 1) {
            throw new CommandException("Several endpoints ran flow " + hash
                    + ": choose one with --namespace");
        }
        Flow flow = matches.get(0);
        JsonNode tree = flow.flow();
        if (tree == null) {
            // The control port lists flows without their tree
            tree = fromControlPort(flow.hash());
        }
        String yaml = yaml(flow.hash(), tree);
        if (output != null) {
            Files.writeString(output, yaml, StandardCharsets.UTF_8);
            System.out.println("Wrote flow " + flow.hash().substring(0, 12) + " to " + output);
        } else {
            System.out.print(yaml);
        }
        return 0;
    }

    /**
     * Writes a parameterized flow as YAML, marked as written by an agent, once it validates again
     * as a submitted flow: whatever tool it names, since the tools are the endpoint's.
     */
    static String yaml(String hash, JsonNode tree) throws CommandException {
        // The endpoint's own limits accepted the flow; these check its form only
        String body = IkanosMappers.yaml().writeValueAsString(tree);
        if (body.startsWith("---\n")) {
            body = body.substring(4);
        }
        // Checked with each "<value>" as short as the literal it hides can be, so that no
        // field's length cap refuses what the endpoint accepted
        String checked = IkanosMappers.yaml().writeValueAsString(shortest(tree.deepCopy()));
        SubmittedFlowValidator.Result validation = SubmittedFlowValidator.validate(checked,
                EXPORT_LIMITS,
                name -> new SubmittedFlowValidator.Tool(name, false, false, false));
        if (!validation.accepted()) {
            StringBuilder message = new StringBuilder("Flow " + hash.substring(0, 12)
                    + " does not validate again:");
            for (SubmittedFlowValidator.Problem problem : validation.problems()) {
                message.append("\n  ").append(problem.path()).append(": ")
                        .append(problem.message());
            }
            throw new CommandException(message.toString());
        }
        return "# Agent-written flow " + hash + ", exported by ikanos export flows.\n"
                + "# Each literal the agent wrote reads \"<value>\": write the values before"
                + " use.\n" + body;
    }

    /**
     * The tree with each {@code "<value>"} as short as the literal it hides can be: an empty
     * quoted string in an expression, and one character elsewhere, where it hides some text.
     */
    static JsonNode shortest(JsonNode node) {
        if (node instanceof ObjectNode object) {
            for (String key : new ArrayList<>(object.propertyNames())) {
                JsonNode child = object.get(key);
                if (child.isString()) {
                    object.put(key, shortest(child.asString()));
                } else {
                    shortest(child);
                }
            }
        } else if (node instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                JsonNode child = array.get(i);
                if (child.isString()) {
                    array.set(i, JSON.getNodeFactory().stringNode(shortest(child.asString())));
                } else {
                    shortest(child);
                }
            }
        }
        return node;
    }

    private static String shortest(String value) {
        return value.replace("'<value>'", "''").replace("\"<value>\"", "\"\"")
                .replace("<value>", "v");
    }

    private List<Flow> fromControlPort() throws Exception {
        JsonNode root = get("/code-mode/flows");
        List<Flow> flows = new ArrayList<>();
        for (JsonNode node : root.path("flows")) {
            List<String> tools = new ArrayList<>();
            node.path("tools").forEach(tool -> tools.add(tool.asString()));
            flows.add(new Flow(node.path("namespace").asString(), node.path("hash").asString(),
                    node.path("runs").asLong(), node.path("callers").asInt(), tools,
                    node.path("lastRun").asString(""), null));
        }
        return flows;
    }

    private JsonNode fromControlPort(String fullHash) throws Exception {
        return get("/code-mode/flows/" + fullHash).path("flow");
    }

    private JsonNode get(String path) throws Exception {
        ControlPortClient client = new ControlPortClient(controlPort.baseUrl());
        ControlPortClient.ControlPortResponse response = client.get(path);
        if (response.statusCode() == 401 || response.statusCode() == 403) {
            throw new CommandException("The control port refused the request (HTTP "
                    + response.statusCode() + "): set " + ControlPortClient.TOKEN_VARIABLE
                    + " to a token it accepts, sent as a bearer token; a control port with"
                    + " basic or API key authentication cannot be read this way");
        }
        if (response.statusCode() == 404) {
            throw new CommandException("The control port does not serve " + path
                    + ": its capability declares no management.codeMode, or the flow is gone");
        }
        if (response.statusCode() != 200) {
            throw new CommandException(path + " returned HTTP " + response.statusCode());
        }
        return JSON.readTree(response.body());
    }

    /** Reads the distinct flows of the lines {@code CodeMode} logged. */
    static List<Flow> fromLog(Path log) throws IOException {
        Map<String, Tally> tallies = new LinkedHashMap<>();
        int[] skipped = {0};
        // A byte that is not UTF-8, from another tool writing the log, spoils its line only
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(Files.newInputStream(log), decoder));
                Stream<String> lines = reader.lines()) {
            lines.forEach(line -> {
                Matcher matcher = LOG_LINE.matcher(line);
                if (!matcher.find()) {
                    return;
                }
                JsonNode tree;
                try {
                    tree = JSON.readTree(matcher.group("flow"));
                } catch (RuntimeException e) {
                    // A line cut or mangled by the log layout
                    skipped[0]++;
                    return;
                }
                if (!SubmittedFlowValidator.hash(tree).equals(matcher.group("hash"))) {
                    // Not the flow the line names: a caller name that reads like the line's
                    // own wording split it in the wrong place, or text the log's charset changed
                    skipped[0]++;
                    return;
                }
                String key = matcher.group("namespace") + '\n' + matcher.group("hash");
                Tally tally = tallies.computeIfAbsent(key,
                        k -> new Tally(matcher.group("namespace"), matcher.group("hash"), tree));
                tally.runs++;
                tally.callers.add(matcher.group("caller"));
                Matcher time = TIMESTAMP.matcher(line);
                if (time.find()) {
                    tally.lastRun = time.group(1);
                }
            });
        }
        if (skipped[0] > 0) {
            System.err.println("Skipped " + skipped[0] + " code mode log line"
                    + (skipped[0] == 1 ? "" : "s") + " whose flow did not read back as logged"
                    + " (a cut line, or a log not written as UTF-8).");
        }
        List<Flow> flows = new ArrayList<>();
        for (Tally tally : tallies.values()) {
            flows.add(new Flow(tally.namespace, tally.hash, tally.runs, tally.callers.size(),
                    tools(tally.flow), tally.lastRun, tally.flow));
        }
        // As the control port ranks them: one caller cannot put a flow first by running it often
        flows.sort(Comparator.comparingInt(Flow::callers).reversed()
                .thenComparing(Comparator.comparingLong(Flow::runs).reversed())
                .thenComparing(Flow::hash));
        return flows;
    }

    private static final class Tally {
        private final String namespace;
        private final String hash;
        private final JsonNode flow;
        private final Set<String> callers = new HashSet<>();
        private long runs;
        private String lastRun = "";

        private Tally(String namespace, String hash, JsonNode flow) {
            this.namespace = namespace;
            this.hash = hash;
            this.flow = flow;
        }
    }

    /** The tools a flow calls, in the order it names them. */
    static List<String> tools(JsonNode flow) {
        Set<String> tools = new LinkedHashSet<>();
        collectTools(flow, tools);
        return List.copyOf(tools);
    }

    private static void collectTools(JsonNode node, Set<String> tools) {
        if (node == null) {
            return;
        }
        if (node.isObject()) {
            if ("call".equals(node.path("type").asString(null)) && node.path("what").isString()) {
                tools.add(node.path("what").asString());
            }
            for (JsonNode child : node) {
                collectTools(child, tools);
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                collectTools(child, tools);
            }
        }
    }

    private static String shortTime(String time) {
        if (time == null || time.isEmpty()) {
            return "-";
        }
        String shown = time.replace('T', ' ');
        return shown.length() > 19 ? shown.substring(0, 19) : shown;
    }

    /** A failure the command reports in one sentence. */
    static final class CommandException extends Exception {

        private static final long serialVersionUID = 1L;

        CommandException(String message) {
            super(message);
        }
    }
}
