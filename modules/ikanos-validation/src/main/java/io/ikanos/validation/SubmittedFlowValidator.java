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
package io.ikanos.validation;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import com.networknt.schema.Schema;
import com.networknt.schema.SpecificationVersion;
import com.samskivert.mustache.Mustache;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.yaml.YAMLMapper;
import tools.jackson.dataformat.yaml.YAMLParser;
import io.ikanos.spec.exposes.mcp.McpCodeModeSpec;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.IkanosMetaSchemaFactory;
import io.ikanos.spec.util.OperationStepChoiceSpec;
import io.ikanos.spec.util.OperationStepForEachSpec;
import io.ikanos.spec.util.OperationStepSpec;
import io.ikanos.spec.util.SpecDocuments;

/**
 * Validates a flow submitted through declarative code mode ({@code run-flow}), which is untrusted
 * input: every check is an allowlist, and the first stage that fails ends the validation. The
 * stages, in order: size (before parsing), parse (YAML with no alias, anchor or tag, no duplicate
 * key and a bounded depth), allowlist ({@code schemas/submitted-flow-schema.json} of
 * {@code ikanos-spec}), references (unique step names; every {@code call} names a tool the
 * {@link ToolCatalog} offers this caller), expressions (guards, JSONPaths and templates compile,
 * read only names the flow declares: its inputs, its steps and its loop items, wherever they
 * are, and use none of the features refused to submitted flows; a name read before its step
 * runs, or outside its loop, renders empty), cost (steps, depth, tracks and worst-case tool calls within the
 * {@link Limits}), then the plan: the tools that need approval and the source-to-sink paths.
 *
 * <p>The gate before these stages (the flag, the mode, the caller's identity) and the caller's
 * authorization belong to the engine, which offers only the tools the caller may call through
 * the catalog: a tool it does not offer is refused with the same code as an unknown tool.</p>
 */
public final class SubmittedFlowValidator {

    /** The flow text is longer than {@code maxFlowSize}. */
    public static final String FLOW_TOO_LARGE = "flow-too-large";
    /** The flow text is not a YAML or JSON document the parser accepts. */
    public static final String INVALID_DOCUMENT = "invalid-document";
    /** A step type or field the allowlist does not list. */
    public static final String NOT_ALLOWED = "not-allowed";
    /** Two steps, or a step and an input, have the same name. */
    public static final String DUPLICATE_NAME = "duplicate-name";
    /** A call names a tool that does not exist or that the caller may not call. */
    public static final String UNKNOWN_TOOL = "unknown-tool";
    /** A lookup names an index that is not a step of the flow. */
    public static final String UNKNOWN_STEP = "unknown-step";
    /** A step is placed where it cannot run. */
    public static final String MISPLACED_STEP = "misplaced-step";
    /** A guard that does not compile, or is too long. */
    public static final String INVALID_GUARD = "invalid-guard";
    /** A JSONPath that does not compile, or uses a refused feature. */
    public static final String INVALID_MAPPING = "invalid-mapping";
    /** A template that does not compile, or uses a refused tag. */
    public static final String INVALID_TEMPLATE = "invalid-template";
    /** An expression reads a name that is neither an input nor a step of the flow. */
    public static final String UNKNOWN_VARIABLE = "unknown-variable";
    /** The flow goes past one of its {@link Limits}. */
    public static final String TOO_COSTLY = "too-costly";

    /** Longest guard a submitted flow may write, in characters. */
    public static final int MAX_EXPRESSION_LENGTH = 1024;

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final YAMLMapper YAML = IkanosMappers.yaml();

    private static final Set<String> CONTAINERS =
            Set.of("sequence", "choice", "forEach", "parallel");

    /**
     * The step types of the Ikanos Specification a submitted flow may use. Every type of the
     * specification is in this set or in {@link #REFUSED_STEP_TYPES}: a test fails when the
     * specification gains a type neither classifies.
     */
    public static final Set<String> ALLOWED_STEP_TYPES =
            Set.of("call", "lookup", "choice", "sequence", "end", "forEach", "parallel");

    /**
     * The step types a submitted flow may not use: {@code script} (no code), {@code elicit} (an
     * agent-written question could phish the user; only the engine asks), {@code sample} and
     * {@code roots} (they make the client's model or file roots part of an agent-written flow).
     */
    public static final Set<String> REFUSED_STEP_TYPES =
            Set.of("script", "elicit", "sample", "roots");

    /**
     * A Mustache tag other than an escaped variable: an unescaped tag, a section, an inverted
     * section, a block, a parent, a partial, a comment or a delimiter change. A variable starts
     * with a letter or {@code _}; nothing else is accepted in a submitted flow, so each name a
     * template reads is a root the validator checks against the flow's own names.
     */
    private static final Pattern REFUSED_TAG =
            Pattern.compile("\\{\\{\\s*[^\\sA-Za-z_]");

    /**
     * Names the engine gives a run itself: the caller's identity ({@code auth}, which carries
     * the token's claims) and the outcomes guards read ({@code outcome}). A submitted flow may
     * not declare them, as an input, a step or a loop item, so they never become names its
     * templates and guards may read. {@code this} is reserved too: Mustache reads it as the
     * whole context, the caller's identity included.
     */
    static final Set<String> RESERVED_NAMES = Set.of("auth", "outcome", "this");

    private static final Schema SCHEMA = loadSchema();

    private SubmittedFlowValidator() {
    }

    /**
     * The limits a flow is checked against, from the adapter's {@code codeMode} block.
     *
     * @param maxFlowSize most characters of the flow text
     * @param maxSteps most steps, nested ones included
     * @param maxDepth most levels of nesting
     * @param maxParallelTracks most tracks of one parallel step
     * @param maxLoopItems most items a forEach runs
     * @param maxToolCalls most tool calls of a run, in the worst case
     */
    public record Limits(int maxFlowSize, int maxSteps, int maxDepth, int maxParallelTracks,
            int maxLoopItems, int maxToolCalls) {

        /** @return the limits of {@code spec}, its defaults where it declares none */
        public static Limits of(McpCodeModeSpec spec) {
            McpCodeModeSpec s = spec != null ? spec : new McpCodeModeSpec();
            return new Limits(s.maxFlowSizeOrDefault(), s.maxStepsOrDefault(),
                    s.maxDepthOrDefault(), s.maxParallelTracksOrDefault(),
                    s.maxLoopItemsOrDefault(), s.maxToolCallsOrDefault());
        }
    }

    /**
     * A tool a submitted flow may call, as the engine describes it to the validator.
     *
     * @param name the tool's name
     * @param source whether its output is data a flow should not move to a sink unchecked
     * @param sink whether it sends its input outside
     * @param needsApproval whether a call of it from a flow needs the caller's approval
     */
    public record Tool(String name, boolean source, boolean sink, boolean needsApproval) {
    }

    /** The tools a submitted flow may call, as the engine offers them to one caller. */
    @FunctionalInterface
    public interface ToolCatalog {

        /**
         * @param name a tool name, as the flow writes it
         * @return the tool, or {@code null} when it is unknown, is a meta-tool, may not be called
         *         from a flow, or may not be called by this caller: all the same to the flow
         */
        Tool find(String name);
    }

    /**
     * One reason a flow is refused, which an agent can act on.
     *
     * @param path where in the flow, such as {@code steps[1].with.id}, or {@code flow}
     * @param code one of the constants of this class
     * @param message what is wrong, in a sentence
     */
    public record Problem(String path, String code, String message) {
    }

    /**
     * What validation found: the accepted flow, or the problems of the first failing stage.
     *
     * @param flow the accepted flow, or {@code null}
     * @param problems the problems, empty when the flow is accepted
     */
    public record Result(SubmittedFlow flow, List<Problem> problems) {

        /** @return whether the flow was accepted */
        public boolean accepted() {
            return flow != null;
        }

        static Result refused(String path, String code, String message) {
            return new Result(null, List.of(new Problem(path, code, message)));
        }
    }

    /**
     * Validates a submitted flow.
     *
     * @param text the flow, as the agent wrote it (YAML, or JSON)
     * @param limits the limits of the endpoint
     * @param tools the tools the caller may call from a flow
     * @return the accepted flow, or the problems of the first failing stage
     */
    public static Result validate(String text, Limits limits, ToolCatalog tools) {
        if (text == null || text.isBlank()) {
            return Result.refused("flow", INVALID_DOCUMENT, "flow is required: a YAML document"
                    + " with steps, and optionally inputParameters and mappings");
        }
        // Size, before anything reads the text, within the limit of every Ikanos document,
        // counted in characters, as the YAML parser counts its own limit in code points
        int maxFlowSize = Math.min(limits.maxFlowSize(), SpecDocuments.MAX_DOCUMENT_BYTES);
        if (text.length() > maxFlowSize) {
            return Result.refused("flow", FLOW_TOO_LARGE, "flow is " + text.length()
                    + " characters long; at most " + maxFlowSize + " are accepted");
        }
        // Parse, within the nesting limit of every Ikanos document
        JsonNode tree;
        try {
            tree = parse(text, Math.min(limits.maxDepth() * 4 + 8,
                    SpecDocuments.MAX_NESTING_DEPTH));
        } catch (IllegalArgumentException e) {
            return Result.refused("flow", INVALID_DOCUMENT, e.getMessage());
        }
        // Allowlist
        List<Problem> problems = allowlist(tree);
        if (!problems.isEmpty()) {
            return new Result(null, problems);
        }
        Walk walk = new Walk(tree, limits, tools);
        // References
        walk.references();
        if (!walk.problems.isEmpty()) {
            return new Result(null, walk.problems);
        }
        // Expressions
        walk.expressions();
        if (!walk.problems.isEmpty()) {
            return new Result(null, walk.problems);
        }
        // Cost
        walk.cost();
        if (!walk.problems.isEmpty()) {
            return new Result(null, walk.problems);
        }
        // Plan: the unit the runner executes is read from the validated tree
        McpServerToolSpec unit;
        try {
            unit = JSON.treeToValue(tree, McpServerToolSpec.class);
        } catch (JacksonException e) {
            return Result.refused("flow", INVALID_DOCUMENT,
                    "flow cannot be read: " + e.getOriginalMessage());
        }
        capLoops(unit.getSteps(), limits.maxLoopItems());
        return new Result(new SubmittedFlow(tree, hash(tree), unit,
                java.util.Collections.unmodifiableMap(walk.called), walk.approvals(),
                walk.worstCase, walk.stepCount), List.of());
    }

    // ── Parse ──

    /**
     * Reads the flow text as a tree, refusing aliases, anchors, tags, duplicate keys and a nesting
     * deeper than {@code maxNesting} before any tree is built.
     */
    static JsonNode parse(String text, int maxNesting) {
        try (JsonParser parser = YAML.createParser(text)) {
            Deque<Set<String>> keys = new ArrayDeque<>();
            JsonToken token;
            while ((token = parser.nextToken()) != null) {
                if (parser instanceof YAMLParser yaml) {
                    if (yaml.isCurrentAlias()) {
                        throw new IllegalArgumentException("YAML aliases are not accepted");
                    }
                    if (yaml.getObjectId() != null) {
                        throw new IllegalArgumentException("YAML anchors are not accepted");
                    }
                    if (yaml.getTypeId() != null) {
                        throw new IllegalArgumentException("YAML tags are not accepted");
                    }
                }
                switch (token) {
                    case START_OBJECT, START_ARRAY -> {
                        keys.push(token == JsonToken.START_OBJECT ? new HashSet<>() : Set.of());
                        if (keys.size() > maxNesting) {
                            throw new IllegalArgumentException("flow nests more than "
                                    + maxNesting + " levels");
                        }
                    }
                    case END_OBJECT, END_ARRAY -> keys.pop();
                    case PROPERTY_NAME -> {
                        if (!keys.peek().add(parser.currentName())) {
                            throw new IllegalArgumentException("duplicate key '"
                                    + parser.currentName() + "' at line "
                                    + parser.currentTokenLocation().getLineNr());
                        }
                    }
                    default -> {
                        // scalars
                    }
                }
            }
        } catch (JacksonException e) {
            throw new IllegalArgumentException("flow is not a valid YAML document: "
                    + e.getOriginalMessage());
        }
        JsonNode tree;
        try {
            tree = YAML.readTree(text);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("flow is not a valid YAML document: "
                    + e.getOriginalMessage());
        }
        if (tree == null || !tree.isObject()) {
            throw new IllegalArgumentException("flow must be a YAML mapping with steps");
        }
        return tree;
    }

    // ── Allowlist ──

    private static Schema loadSchema() {
        try (InputStream in = SubmittedFlowValidator.class.getClassLoader()
                .getResourceAsStream("schemas/submitted-flow-schema.json")) {
            if (in == null) {
                throw new IllegalStateException("schemas/submitted-flow-schema.json is missing");
            }
            return IkanosMetaSchemaFactory.getInstance(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(JSON.readTree(in));
        } catch (IOException e) {
            throw new IllegalStateException("The submitted flow schema cannot be read", e);
        }
    }

    /**
     * The tree against the allowlist schema. A refused step type is named with its reason, rather
     * than the schema's mismatch against every allowed type.
     */
    static List<Problem> allowlist(JsonNode tree) {
        List<Problem> problems = new ArrayList<>();
        JsonNode steps = tree.path("steps");
        for (int i = 0; i < steps.size(); i++) {
            refusedStepTypes(steps.get(i), "steps[" + i + "]", problems);
        }
        if (!problems.isEmpty()) {
            return problems;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (com.networknt.schema.Error error : SCHEMA.validate(tree)) {
            String path = pathOf(error.getInstanceLocation().toString());
            if (seen.add(path + error.getMessage())) {
                problems.add(new Problem(path, NOT_ALLOWED, error.getMessage()));
            }
            if (problems.size() == 10) {
                break;
            }
        }
        return problems;
    }

    /**
     * Refuses a step whose type is refused, at each step position only (steps, tracks,
     * {@code then}, {@code else}, {@code do}): a tool argument named {@code type} is data.
     */
    private static void refusedStepTypes(JsonNode step, String path, List<Problem> problems) {
        if (!(step instanceof ObjectNode object)) {
            return;
        }
        JsonNode type = object.get("type");
        if (type != null && type.isString() && REFUSED_STEP_TYPES.contains(type.asString())) {
            problems.add(new Problem(path, NOT_ALLOWED,
                    "a submitted flow cannot use a " + type.asString() + " step: "
                            + refusal(type.asString())));
        }
        Walk.children(object, path, (child, childPath) ->
                refusedStepTypes(child, childPath, problems));
    }

    private static String refusal(String type) {
        return switch (type) {
            case "script" -> "it would run code the agent wrote";
            case "elicit" -> "only the engine asks the user, for approvals";
            default -> "it would make the client's model or file roots part of the flow";
        };
    }

    /** A JSON pointer ({@code /steps/0/with}) as {@code steps[0].with}. */
    static String pathOf(String pointer) {
        String p = pointer.startsWith("$") ? pointer.substring(1) : pointer;
        StringBuilder out = new StringBuilder();
        for (String segment : p.split("[/.]")) {
            if (segment.isEmpty()) {
                continue;
            }
            if (segment.chars().allMatch(Character::isDigit)) {
                out.append('[').append(segment).append(']');
            } else {
                if (!out.isEmpty()) {
                    out.append('.');
                }
                out.append(segment);
            }
        }
        return out.isEmpty() ? "flow" : out.toString();
    }

    // ── References, expressions and cost, over the validated tree ──

    /** One pass of a stage over the steps of the tree. */
    private static final class Walk {

        private final JsonNode tree;
        private final Limits limits;
        private final ToolCatalog catalog;
        private final List<Problem> problems = new ArrayList<>();
        private final Set<String> inputs = new LinkedHashSet<>();
        private final Set<String> stepNames = new LinkedHashSet<>();
        /** The item name of each forEach, by where it is declared. */
        private final Map<String, String> loopItems = new LinkedHashMap<>();
        private final Map<String, Tool> called = new LinkedHashMap<>();
        private final List<CallSite> callSites = new ArrayList<>();
        private int stepCount;
        private int worstCase;

        Walk(JsonNode tree, Limits limits, ToolCatalog catalog) {
            this.tree = tree;
            this.limits = limits;
            this.catalog = catalog;
            for (JsonNode input : tree.path("inputParameters")) {
                inputs.add(input.path("name").asString());
            }
        }

        // References

        void references() {
            Set<String> inputNames = new HashSet<>();
            JsonNode declared = tree.path("inputParameters");
            for (int i = 0; i < declared.size(); i++) {
                String name = declared.get(i).path("name").asString();
                if (RESERVED_NAMES.contains(name)) {
                    problems.add(new Problem("inputParameters[" + i + "].name", DUPLICATE_NAME,
                            "'" + name + "' is a name the engine reserves; name the input"
                                    + " otherwise"));
                } else if (!inputNames.add(name)) {
                    problems.add(new Problem("inputParameters[" + i + "].name", DUPLICATE_NAME,
                            "input '" + name + "' is declared twice"));
                }
            }
            names(tree.path("steps"), "steps");
            // Checked once every step name is known, so the order of the steps does not matter.
            // Two loops may share an item name: each item lives in its own loop only
            loopItems.forEach((at, item) -> {
                if (inputs.contains(item) || stepNames.contains(item)) {
                    problems.add(new Problem(at, DUPLICATE_NAME, "the loop item '" + item
                            + "' has the name of an input or a step; give it a name of its own"
                            + " with 'as'"));
                }
            });
            stepNames.addAll(loopItems.values());
            JsonNode steps = tree.path("steps");
            for (int i = 0; i < steps.size(); i++) {
                callsOf(steps.get(i), "steps[" + i + "]", false, false);
            }
        }

        private void names(JsonNode steps, String path) {
            for (int i = 0; i < steps.size(); i++) {
                namesOf(steps.get(i), path + "[" + i + "]");
            }
        }

        private void namesOf(JsonNode step, String path) {
            JsonNode name = step.get("name");
            // An unnamed then, else or do step runs under the name of its key, as the spec
            // classes name it: two of them, or one beside a step of that name, would collide
            String n = name != null ? name.asString() : defaultName(path);
            if (n != null) {
                String at = name != null ? path + ".name" : path;
                String unnamed = name != null ? "" : " (an unnamed step runs as '" + n
                        + "': give it a name)";
                if (RESERVED_NAMES.contains(n)) {
                    problems.add(new Problem(at, DUPLICATE_NAME, "'" + n
                            + "' is a name the engine reserves; name the step otherwise"));
                } else if (inputs.contains(n)) {
                    problems.add(new Problem(at, DUPLICATE_NAME, "step '" + n
                            + "' has the name of an input" + unnamed));
                } else if (!stepNames.add(n)) {
                    problems.add(new Problem(at, DUPLICATE_NAME,
                            "step name '" + n + "' is used twice; every step of a submitted"
                                    + " flow needs a name of its own" + unnamed));
                }
            }
            if ("forEach".equals(step.path("type").asString())) {
                // The item's name, read in the loop's steps like a step output: it may not hide
                // an input, a step or another loop's item, whatever their order
                String item = step.has("as") ? step.get("as").asString()
                        : OperationStepForEachSpec.DEFAULT_ITEM;
                String at = step.has("as") ? path + ".as" : path;
                if (RESERVED_NAMES.contains(item)) {
                    problems.add(new Problem(at, DUPLICATE_NAME, "'" + item
                            + "' is a name the engine reserves; give the loop item another"
                            + " name with 'as'"));
                } else {
                    loopItems.put(at, item);
                }
            }
            children(step, path, this::namesOf);
        }

        /**
         * The name the spec classes give an unnamed step at {@code path}: the key of a
         * {@code then}, {@code else} or {@code do} step, none for a step of a list, which the
         * allowlist requires to carry a name.
         */
        static String defaultName(String path) {
            for (String key : List.of(OperationStepChoiceSpec.DEFAULT_THEN,
                    OperationStepChoiceSpec.DEFAULT_ELSE, OperationStepForEachSpec.DEFAULT_DO)) {
                if (path.endsWith("." + key)) {
                    return key;
                }
            }
            return null;
        }

        /** Checks each call, lookup and end step, and records the call sites. */
        private void callsOf(JsonNode step, String path, boolean inLoop, boolean inTrackOrLoop) {
            String type = step.path("type").asString();
            switch (type) {
                case "call" -> {
                    String what = step.path("what").asString();
                    Tool tool = catalog.find(what);
                    if (tool == null) {
                        problems.add(new Problem(path + ".what", UNKNOWN_TOOL, "unknown tool '"
                                + what + "': use search-tools to find the tools you may call"));
                    } else {
                        called.putIfAbsent(what, tool);
                        callSites.add(new CallSite(tool, inLoop));
                    }
                }
                case "lookup" -> {
                    String index = step.path("index").asString();
                    if (!stepNames.contains(index)) {
                        problems.add(new Problem(path + ".index", UNKNOWN_STEP,
                                "lookup index '" + index + "' is not a step of the flow"));
                    }
                }
                case "end" -> {
                    if (inTrackOrLoop) {
                        problems.add(new Problem(path, MISPLACED_STEP, "an end step cannot be"
                                + " inside a parallel track or a forEach"));
                    }
                }
                case "forEach" -> callsOf(step.get("do"), path + ".do", true, true);
                case "parallel" -> {
                    JsonNode tracks = step.path("tracks");
                    for (int i = 0; i < tracks.size(); i++) {
                        callsOf(tracks.get(i), path + ".tracks[" + i + "]", inLoop, true);
                    }
                }
                case "sequence" -> {
                    JsonNode steps = step.path("steps");
                    for (int i = 0; i < steps.size(); i++) {
                        callsOf(steps.get(i), path + ".steps[" + i + "]", inLoop, inTrackOrLoop);
                    }
                }
                case "choice" -> {
                    callsOf(step.get("then"), path + ".then", inLoop, inTrackOrLoop);
                    if (step.has("else")) {
                        callsOf(step.get("else"), path + ".else", inLoop, inTrackOrLoop);
                    }
                }
                default -> {
                    // nothing to resolve
                }
            }
        }

        // Expressions

        void expressions() {
            Set<String> known = new HashSet<>(inputs);
            known.addAll(stepNames);
            Set<String> knownGuardNames = new HashSet<>();
            for (String name : known) {
                knownGuardNames.add(GuardNames.snake(name));
            }
            knownGuardNames.add("outcome");
            JsonNode steps = tree.path("steps");
            for (int i = 0; i < steps.size(); i++) {
                expressionsOf(steps.get(i), "steps[" + i + "]", known, knownGuardNames);
            }
            JsonNode mappings = tree.path("mappings");
            for (int i = 0; i < mappings.size(); i++) {
                jsonPath(mappings.get(i).path("value").asString(),
                        "mappings[" + i + "].value");
            }
        }

        private void expressionsOf(JsonNode step, String path, Set<String> known,
                Set<String> guardNames) {
            guard(step.get("onlyIf"), path + ".onlyIf", guardNames);
            guard(step.get("if"), path + ".if", guardNames);
            guard(step.get("items"), path + ".items", guardNames);
            JsonNode criteria = step.get("successCriteria");
            if (criteria != null) {
                for (int i = 0; i < criteria.size(); i++) {
                    guard(criteria.get(i), path + ".successCriteria[" + i + "]", guardNames);
                }
            }
            if (step.get("with") instanceof ObjectNode with) {
                for (String key : with.propertyNames()) {
                    JsonNode value = with.get(key);
                    if (value.isString()) {
                        template(value.asString(), path + ".with." + key, known);
                    }
                }
            }
            if (step.has("lookupValue")) {
                // The engine reads it as a template, then as a JSONPath when it starts with $:
                // a literal or a placeholder is a value, not a path
                String lookupValue = step.get("lookupValue").asString();
                template(lookupValue, path + ".lookupValue", known);
                if (lookupValue.startsWith("$")) {
                    jsonPath(lookupValue, path + ".lookupValue");
                }
            }
            children(step, path, (child, childPath) ->
                    expressionsOf(child, childPath, known, guardNames));
        }

        private void guard(JsonNode node, String path, Set<String> known) {
            if (node == null) {
                return;
            }
            String expression = node.asString();
            if (expression.length() > MAX_EXPRESSION_LENGTH) {
                problems.add(new Problem(path, INVALID_GUARD, "expression is longer than "
                        + MAX_EXPRESSION_LENGTH + " characters"));
                return;
            }
            if (SubmittedFlow.QUOTED.matcher(expression).replaceAll("''").contains("//")) {
                // A comment is free text that the parameterized flow would keep in logs
                problems.add(new Problem(path, INVALID_GUARD,
                        "comments (//) are not accepted in a submitted flow's guard"));
                return;
            }
            String error = StepGuard.parseError(expression);
            if (error != null) {
                problems.add(new Problem(path, INVALID_GUARD, error));
                return;
            }
            for (String name : StepGuard.referencedNames(expression)) {
                if (!known.contains(GuardNames.snake(name))) {
                    problems.add(new Problem(path, UNKNOWN_VARIABLE, "'" + name
                            + "' is neither an input nor a step of the flow"));
                }
            }
        }

        private void template(String text, String path, Set<String> known) {
            if (!text.contains("{{")) {
                return;
            }
            if (REFUSED_TAG.matcher(text).find()) {
                problems.add(new Problem(path, INVALID_TEMPLATE, "only escaped variables such as"
                        + " {{name}} or {{step.field}} are accepted: no {{{...}}}, {{&...}},"
                        + " section, block, partial, comment or delimiter change"));
                return;
            }
            List<String> roots = new ArrayList<>();
            try {
                Templates.compileTemplate(text).visit(new Mustache.Visitor() {
                    @Override
                    public void visitText(String text) {
                    }

                    @Override
                    public void visitVariable(String name) {
                        roots.add(name);
                    }

                    @Override
                    public boolean visitInclude(String name) {
                        roots.add(">" + name);
                        return false;
                    }

                    @Override
                    public boolean visitSection(String name) {
                        // Refused by REFUSED_TAG before: recorded as unknown if one gets here
                        roots.add("#" + name);
                        return false;
                    }

                    @Override
                    public boolean visitInvertedSection(String name) {
                        return visitSection(name);
                    }
                });
            } catch (RuntimeException e) {
                problems.add(new Problem(path, INVALID_TEMPLATE, "template does not compile"));
                return;
            }
            for (String name : roots) {
                String root = name.split("\\.", 2)[0];
                if (hasContextSegment(name)) {
                    problems.add(new Problem(path, INVALID_TEMPLATE, "'" + name
                            + "' reads the whole context: name an input or a step field"));
                    continue;
                }
                if (!FIELD_PATH.matcher(name.trim()).matches()) {
                    // Only names: free text in a tag would reach logs and exports as written
                    problems.add(new Problem(path, INVALID_TEMPLATE, "a placeholder names an"
                            + " input or a step, then fields, each of letters, digits, _, - or $"));
                    continue;
                }
                if (!known.contains(root)) {
                    problems.add(new Problem(path, UNKNOWN_VARIABLE, "'" + root
                            + "' is neither an input nor a step of the flow"));
                }
            }
        }

        /** A placeholder's path: a name, then fields, each of letters, digits, _, - or $. */
        static final Pattern FIELD_PATH =
                Pattern.compile("[A-Za-z0-9_$-]+(?:\\.[A-Za-z0-9_$-]+)*");

        /**
         * Whether a variable has a segment Mustache reads as the context itself rather than a
         * field of it: {@code this}, or an empty one, as in {@code a..b}.
         */
        static boolean hasContextSegment(String name) {
            for (String segment : name.split("\\.", -1)) {
                if (segment.isEmpty() || "this".equals(segment.trim())) {
                    return true;
                }
            }
            return false;
        }

        private void jsonPath(String mapping, String path) {
            String error = JsonPaths.findSubmittedError(mapping);
            if (error != null) {
                problems.add(new Problem(path, INVALID_MAPPING, error));
            }
        }

        // Cost

        void cost() {
            JsonNode steps = tree.path("steps");
            int calls = 0;
            for (int i = 0; i < steps.size(); i++) {
                calls = add(calls, costOf(steps.get(i), "steps[" + i + "]", 1));
            }
            worstCase = calls;
            if (stepCount > limits.maxSteps()) {
                problems.add(new Problem("steps", TOO_COSTLY, "flow declares " + stepCount
                        + " steps; at most " + limits.maxSteps() + " are accepted"));
            }
            if (calls > limits.maxToolCalls()) {
                problems.add(new Problem("steps", TOO_COSTLY, "flow may make "
                        + (calls == Integer.MAX_VALUE ? "too many" : String.valueOf(calls))
                        + " tool calls, counting every branch and every loop at its limit; at"
                        + " most " + limits.maxToolCalls() + " are accepted"));
            }
        }

        /** @return the worst-case tool calls of {@code step} */
        private int costOf(JsonNode step, String path, int depth) {
            stepCount++;
            String type = step.path("type").asString();
            if (CONTAINERS.contains(type) && depth > limits.maxDepth()) {
                problems.add(new Problem(path, TOO_COSTLY, "steps nest more than "
                        + limits.maxDepth() + " levels"));
                return 0;
            }
            return switch (type) {
                case "call" -> 1;
                case "sequence" -> {
                    int sum = 0;
                    JsonNode steps = step.path("steps");
                    for (int i = 0; i < steps.size(); i++) {
                        sum = add(sum, costOf(steps.get(i), path + ".steps[" + i + "]",
                                depth + 1));
                    }
                    yield sum;
                }
                case "choice" -> {
                    int then = costOf(step.get("then"), path + ".then", depth + 1);
                    int otherwise = step.has("else")
                            ? costOf(step.get("else"), path + ".else", depth + 1) : 0;
                    yield Math.max(then, otherwise);
                }
                case "forEach" -> {
                    int items = loopItems(step, limits.maxLoopItems());
                    int each = costOf(step.get("do"), path + ".do", depth + 1);
                    yield multiply(items, each);
                }
                case "parallel" -> {
                    JsonNode tracks = step.path("tracks");
                    if (tracks.size() > limits.maxParallelTracks()) {
                        problems.add(new Problem(path + ".tracks", TOO_COSTLY, "parallel step"
                                + " has " + tracks.size() + " tracks; at most "
                                + limits.maxParallelTracks() + " are accepted"));
                    }
                    int sum = 0;
                    for (int i = 0; i < tracks.size(); i++) {
                        sum = add(sum, costOf(tracks.get(i), path + ".tracks[" + i + "]",
                                depth + 1));
                    }
                    yield sum;
                }
                default -> 0;
            };
        }

        // Plan

        /** The reasons the flow needs approval, in a stable order. */
        List<String> approvals() {
            List<String> reasons = new ArrayList<>();
            for (Tool tool : called.values()) {
                if (tool.needsApproval()) {
                    reasons.add("calls " + tool.name() + ", which needs your approval");
                }
            }
            Set<String> paths = new LinkedHashSet<>();
            for (int i = 0; i < callSites.size(); i++) {
                CallSite from = callSites.get(i);
                if (!from.tool().source()) {
                    continue;
                }
                for (int j = 0; j < callSites.size(); j++) {
                    CallSite to = callSites.get(j);
                    boolean distinct = i != j;
                    if (to.tool().sink() && (distinct || from.inLoop())) {
                        paths.add("data read by " + from.tool().name() + " can reach "
                                + to.tool().name() + ", which sends it outside");
                    }
                }
            }
            reasons.addAll(paths);
            return List.copyOf(reasons);
        }

        // Shared

        private interface Visit {
            void accept(JsonNode step, String path);
        }

        /** Visits the steps directly inside {@code step}. */
        private static void children(JsonNode step, String path, Visit visit) {
            JsonNode steps = step.get("steps");
            if (steps != null) {
                for (int i = 0; i < steps.size(); i++) {
                    visit.accept(steps.get(i), path + ".steps[" + i + "]");
                }
            }
            JsonNode tracks = step.get("tracks");
            if (tracks != null) {
                for (int i = 0; i < tracks.size(); i++) {
                    visit.accept(tracks.get(i), path + ".tracks[" + i + "]");
                }
            }
            for (String key : List.of("then", "else", "do")) {
                if (step.get(key) instanceof ObjectNode child) {
                    visit.accept(child, path + "." + key);
                }
            }
        }
    }

    /** A call of a tool, and whether it runs inside a loop. */
    private record CallSite(Tool tool, boolean inLoop) {
    }

    private static int loopItems(JsonNode forEach, int maxLoopItems) {
        JsonNode limit = forEach.get("limit");
        return limit != null && limit.canConvertToInt()
                ? Math.min(limit.intValue(), maxLoopItems) : maxLoopItems;
    }

    private static int add(int a, int b) {
        long sum = (long) a + b;
        return sum > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) sum;
    }

    private static int multiply(int a, int b) {
        long product = (long) a * b;
        return product > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) product;
    }

    /** Sets each forEach's limit to what a run may do: its own, capped by maxLoopItems. */
    static void capLoops(Map<String, OperationStepSpec> steps, int maxLoopItems) {
        for (OperationStepSpec step : steps.values()) {
            capLoop(step, maxLoopItems);
        }
    }

    private static void capLoop(OperationStepSpec step, int maxLoopItems) {
        if (step instanceof OperationStepForEachSpec forEach) {
            Object limit = forEach.getLimit();
            // Clamped as a long: an int conversion of a large limit wraps to a small one, and a
            // limit past a long (a BigInteger) counts as the cap, as the cost stage counts it
            long declared = !(limit instanceof Number n) ? maxLoopItems
                    : n instanceof java.math.BigInteger big && big.bitLength() > 63
                            ? maxLoopItems : n.longValue();
            forEach.setLimit((int) Math.max(0, Math.min(declared, maxLoopItems)));
        }
        if (step instanceof io.ikanos.spec.util.NestedSteps nested) {
            for (OperationStepSpec child : nested.nestedSteps().values()) {
                capLoop(child, maxLoopItems);
            }
        }
    }

    // ── Hash ──

    /** A copy of {@code node} with every object's keys in sorted order. */
    static JsonNode canonical(JsonNode node) {
        if (node instanceof ObjectNode object) {
            ObjectNode sorted = JSON.createObjectNode();
            Map<String, JsonNode> entries = new TreeMap<>();
            for (String key : object.propertyNames()) {
                entries.put(key, object.get(key));
            }
            entries.forEach((key, value) -> sorted.set(key, canonical(value)));
            return sorted;
        }
        if (node instanceof ArrayNode array) {
            ArrayNode copy = JSON.createArrayNode();
            for (JsonNode child : array) {
                copy.add(canonical(child));
            }
            return copy;
        }
        return node;
    }

    /**
     * @return the SHA-256, in lowercase hexadecimal, of the canonical JSON of {@code tree}:
     *         two flows that differ only in formatting, comments or key order have the same hash
     */
    public static String hash(JsonNode tree) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                    JSON.writeValueAsString(canonical(tree)).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
