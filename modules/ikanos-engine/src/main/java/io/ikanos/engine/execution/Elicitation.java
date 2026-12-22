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
package io.ikanos.engine.execution;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.durable.NodePath;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.Capability;
import io.ikanos.engine.aggregates.AggregateFlow;
import io.ikanos.engine.consumes.http.PathSegmentEncoder;
import io.ikanos.engine.util.Resolver;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientToolSpec;
import io.ikanos.spec.exposes.ServerCallSpec;
import io.ikanos.spec.util.OperationStepCallSpec;
import io.ikanos.spec.util.OperationStepElicitSpec;
import io.ikanos.spec.util.NestedSteps;
import io.ikanos.spec.util.OperationStepRootsSpec;
import io.ikanos.spec.util.OperationStepSampleSpec;
import io.ikanos.spec.util.OperationStepSpec;

/**
 * Whether an exposed entry may ask its caller for input: its steps, the flow it references, or
 * the target of its singleton {@code call:}, hold an {@code elicit}, {@code sample} or
 * {@code roots} step, or call a consumed MCP tool declared {@code mayElicit},
 * {@code maySample} or {@code mayListRoots}, whose requests pass through, directly or through flows
 * they call, at any depth. Only such an entry needs the machinery of input requests; one that
 * cannot ask runs as before. Also renders the message an {@code elicit} step asks with and,
 * in URL mode, the URL it sends its caller to, with the question's id.
 */
public final class Elicitation {

    private static final ObjectMapper JSON = IkanosMappers.json();

    /** The variable a URL mode step's {@code url} and {@code check} read the question's id in. */
    static final String ELICITATION = "elicitation";

    /** Key prefix, in the state a replay carries, of the value a URL question's id derives from. */
    static final String CARRY_PREFIX = "elicitation/";

    /** Key prefix, in the state a replay carries, of the output of a finished URL mode step. */
    static final String DONE_PREFIX = "elicitation-done/";

    /**
     * Key prefix, in the state a replay carries, of how many first visits of a URL mode step
     * asked again no longer carry their answer: only the latest answered visit is kept.
     */
    static final String DROPPED_PREFIX = "elicitation-dropped/";

    private static final int NONCE_BYTES = 16;
    private static final int ID_LENGTH = 32;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]");

    private Elicitation() {
    }

    /**
     * The text an {@code elicit} step shows its caller: its {@code message} rendered as a
     * Mustache template against the run's parameters (the inputs, then the outputs of the steps
     * that ran before it), or its name when it declares no message. A variable that nothing
     * provides fails the step rather than reach the caller blank; a part that may be missing goes
     * in a section, such as {@code {{#post.title}} '{{post.title}}'{{/post.title}}}.
     *
     * @param step the elicit step
     * @param parameters what the message renders against, see {@link #parameters(StepRun)};
     *        may be {@code null}
     * @throws IllegalStateException naming the variables nothing provides
     * @throws IllegalArgumentException when the message reads the caller's claims in a way
     *         {@link Resolver#requireCallerValues} refuses, such as
     *         {@link io.ikanos.validation.CallerClaimMissingException} for a claim the token
     *         lacks, checked first as for every other template
     */
    static String message(OperationStepElicitSpec step, Map<String, Object> parameters) {
        String template = step.getMessage();
        if (template == null) {
            return step.getName();
        }
        return render(step, template, "message", parameters);
    }

    /**
     * What an {@code elicit} message renders against: the run's parameters (the inputs, and the
     * outputs of call, script and elicit steps), plus the outputs kept only in the step context,
     * such as a {@code lookup} step's. A run parameter wins over a step output of the same name.
     */
    public static Map<String, Object> parameters(StepRun run) {
        Map<String, Object> parameters = new HashMap<>(run.runtimeParameters());
        run.stepContext().getAllStepOutputs().forEach((name, output) -> {
            if (!parameters.containsKey(name) && output != null && !output.isNull()) {
                parameters.put(name, JSON.convertValue(output, Object.class));
            }
        });
        return parameters;
    }

    /**
     * The {@code {{elicitation.id}}} of the URL mode question asked under {@code key}, the full
     * key of its first visit: an opaque value, the same on every retry of the call, that the
     * page behind the URL and the step's {@code check} use to correlate the interaction.
     *
     * <p>In a journaled call it is derived from the call's execution, which is bound to its
     * caller. In a call that replays, it is derived from a random value generated when the
     * question is first asked and carried in the caller's sealed {@code requestState}, which
     * binds it to the principal, the request and an expiry.</p>
     *
     * @param newCarry where to put a value generated for the sealed state, when asking;
     *        {@code null} when answering, where the value must already be carried
     * @throws IllegalStateException when answering a call whose state carries no value
     */
    static String id(String key, Map<String, JsonNode> newCarry) {
        DurableScope scope = DurableScope.current();
        String base;
        if (scope != null) {
            base = "execution:" + scope.root().value();
        } else {
            String carryKey = CARRY_PREFIX + key;
            Object carried = ExecutionInputs.carried().get(new NodePath(carryKey));
            if (carried instanceof JsonNode node && node.isString()) {
                base = node.asString();
            } else if (carried instanceof String text) {
                base = text;
            } else if (newCarry != null) {
                byte[] nonce = new byte[NONCE_BYTES];
                RANDOM.nextBytes(nonce);
                base = Base64.getUrlEncoder().withoutPadding().encodeToString(nonce);
                newCarry.put(carryKey, JSON.getNodeFactory().stringNode(base));
            } else {
                throw new IllegalStateException("The URL question '" + key
                        + "' was answered without the state it was asked with; call again");
            }
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((base + "\n" + key).getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
                    .substring(0, ID_LENGTH);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required of every Java platform", e);
        }
    }

    /**
     * Whether the state a replay carries holds the value the id of the URL mode question at
     * {@code node} derives from ({@link #id}): only a call that asked it does.
     */
    static boolean idCarried(StepNode node) {
        Object carried = ExecutionInputs.carried().get(
                new NodePath(CARRY_PREFIX + ExecutionInputs.qualify(node.path()).value()));
        return carried instanceof String
                || carried instanceof JsonNode json && json.isString();
    }

    /**
     * What a URL mode step's {@code url} and {@code check} render against: the run's parameters
     * ({@link #parameters(StepRun)}), plus {@code elicitation.id}.
     */
    static Map<String, Object> urlParameters(StepRun run, String id) {
        Map<String, Object> parameters = parameters(run);
        parameters.put(ELICITATION, Map.of("id", id));
        return parameters;
    }

    /**
     * What the {@code check} of the URL mode step at {@code node} renders against when the
     * caller answered it: the run's parameters, plus the {@code elicitation.id} its question was
     * asked with.
     *
     * @throws IllegalStateException when the call's state no longer carries the question's id
     */
    public static Map<String, Object> checkParameters(StepNode node, StepRun run) {
        return urlParameters(run, id(ExecutionInputs.qualify(node.path()).value(), null));
    }

    /**
     * The output of the URL mode step at {@code node} when an earlier round of the call found
     * it done, or {@code null}: it is restored, not decided again, so a check whose answer
     * changed since never asks the caller again nor gives later steps another output than the
     * one earlier rounds used.
     */
    public static JsonNode finishedOutput(StepNode node) {
        Object done = ExecutionInputs.carried()
                .get(new NodePath(DONE_PREFIX + ExecutionInputs.qualify(node.path()).value()));
        return done instanceof JsonNode json && json.isObject() ? json : null;
    }

    /**
     * How many first visits of the URL mode step at {@code node} a replay no longer carries the
     * answer of: the step's visits are counted from there. 0 in a journaled call, whose journal
     * keeps every visit, and until the step is asked a third time.
     */
    static int droppedVisits(StepNode node) {
        if (DurableScope.current() != null) {
            return 0;
        }
        Object dropped = ExecutionInputs.carried()
                .get(new NodePath(DROPPED_PREFIX + ExecutionInputs.qualify(node.path()).value()));
        if (dropped instanceof JsonNode json && json.isIntegralNumber()) {
            return json.asInt();
        }
        return dropped instanceof Number number ? number.intValue() : 0;
    }

    /**
     * Notes in {@code carry}, for a replay that asks the URL mode step at {@code node} again
     * under its visit {@code visit}, that the answers of every visit before the latest answered
     * one, {@code visit - 1}, are dropped: the state then carries one answer and one count,
     * whatever the number of rounds, instead of growing with each one.
     */
    static void dropEarlierVisits(StepNode node, int visit, Map<String, JsonNode> carry) {
        // A step with a requestKey is asked every visit under that one key, so asking it again
        // drops its latest answer too: the replay counts from the visit it awaits.
        int kept = ExecutionInputs.requestKeyOf(node) != null ? 0 : 1;
        if (visit > 1 + kept && DurableScope.current() == null) {
            carry.put(DROPPED_PREFIX + ExecutionInputs.qualify(node.path()).value(),
                    JSON.getNodeFactory().numberNode(visit - 1 - kept));
        }
    }

    /**
     * The keys of the answers a replay no longer needs, from the counts
     * {@link #dropEarlierVisits} put in {@code carry}: for each URL mode step asked again, its
     * visits before the latest answered one.
     */
    static List<String> droppedAnswers(Map<String, JsonNode> carry) {
        List<String> keys = new java.util.ArrayList<>();
        carry.forEach((key, value) -> {
            if (key.startsWith(DROPPED_PREFIX) && value != null && value.isIntegralNumber()) {
                NodePath first = new NodePath(key.substring(DROPPED_PREFIX.length()));
                for (int visit = 1; visit <= value.asInt(); visit++) {
                    keys.add(first.visit(visit).value());
                }
            }
        });
        return keys;
    }

    /**
     * Records that the URL mode step at {@code node} is done with {@code output}, to be kept in
     * the state the call carries to its next round.
     */
    public static void recordFinished(StepNode node, StepRun run, JsonNode output) {
        String key = DONE_PREFIX + ExecutionInputs.qualify(node.path()).value();
        run.recordFinished(key, output);
        // Kept for the whole request too: a step of a called flow is done before its caller
        // asks, and that flow's run is gone by then.
        ExecutionInputs.recordFinished(key, output);
    }

    /**
     * The URL a URL mode step sends its caller to: its {@code url} rendered as a Mustache
     * template against {@code parameters}, as the message is.
     *
     * <p>The scheme and the authority (host and port) must be literal text of the template: a
     * value there could send the user to a page of an attacker's choice, since tool arguments
     * may be steered by prompt injection and step outputs come from upstreams. After them, each
     * value is percent-encoded by position, as in a consumed URI (GHSA-rvg4-2rxw-mc64): it stays
     * one path segment or one query value, so it can add no parameter and change no path.</p>
     *
     * @throws IllegalStateException naming the variables nothing provides, when a value is
     *         substituted in the scheme or the authority, or when the URL is not an absolute
     *         {@code https} URL; plain {@code http} is accepted for a local host
     *         ({@code localhost}, {@code 127.0.0.1}, {@code [::1]}), which is meant for
     *         development
     */
    static String url(OperationStepElicitSpec step, Map<String, Object> parameters) {
        String url;
        try {
            String marked = render(step, step.getUrl(), "URL", parameters,
                    PathSegmentEncoder::mark);
            requireLiteralOrigin(step, marked);
            url = PathSegmentEncoder.encodeMarkedValues(marked);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Step '" + step.getName() + "': " + e.getMessage());
        }
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            throw new IllegalStateException("Step '" + step.getName()
                    + "': the URL is not a valid URI");
        }
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
        boolean secure = "https".equals(scheme) && uri.getHost() != null;
        boolean local = "http".equals(scheme) && uri.getHost() != null
                && LOCAL_HOSTS.contains(uri.getHost().toLowerCase(Locale.ROOT));
        if (!secure && !local) {
            throw new IllegalStateException("Step '" + step.getName()
                    + "': the URL must be an absolute https:// URL");
        }
        return url;
    }

    /**
     * Refuses a rendered URL whose scheme or authority holds a substituted value: the literal
     * text before the first value must hold {@code ://} and, after it, the {@code /},
     * {@code ?} or {@code #} that ends the authority.
     */
    private static void requireLiteralOrigin(OperationStepElicitSpec step, String marked) {
        int value = marked.indexOf(PathSegmentEncoder.VALUE_START);
        if (value < 0) {
            return;
        }
        String literal = marked.substring(0, value);
        int authority = literal.indexOf("://");
        if (authority >= 0) {
            for (int i = authority + 3; i < literal.length(); i++) {
                char c = literal.charAt(i);
                if (c == '/' || c == '?' || c == '#') {
                    return;
                }
            }
        }
        throw new IllegalStateException("Step '" + step.getName() + "': the URL's scheme and "
                + "host must be written in the template, not read from a value");
    }

    private static String render(OperationStepElicitSpec step, String template, String what,
            Map<String, Object> parameters) {
        return render(step.getName(), template, what, parameters, null);
    }

    private static String render(OperationStepElicitSpec step, String template, String what,
            Map<String, Object> parameters, java.util.function.UnaryOperator<String> encoder) {
        return render(step.getName(), template, what, parameters, encoder);
    }

    /**
     * Renders a template a step sends its caller against {@code parameters}, failing the step
     * named {@code stepName} rather than send a variable nothing provides blank.
     */
    static String render(String stepName, String template, String what,
            Map<String, Object> parameters, java.util.function.UnaryOperator<String> encoder) {
        Resolver.requireCallerValues(template, parameters);
        List<String> unresolved = Resolver.unresolvedVariables(template, parameters);
        if (!unresolved.isEmpty()) {
            throw new IllegalStateException("Step '" + stepName + "': the " + what
                    + " reads " + String.join(", ", unresolved)
                    + ", which no input or earlier step provides");
        }
        return encoder == null ? Resolver.resolveMustacheTemplate(template, parameters)
                : Resolver.resolveMustacheTemplate(template, parameters, encoder);
    }

    /**
     * The top-level names a step that asks its caller reads when it is asked or answered: an
     * {@code elicit} step's ({@link #reads(OperationStepElicitSpec)}); those of a {@code sample}
     * step's message texts and system prompt, the templates its request renders; none for a
     * {@code roots} step, whose request is always the same. A step that reads none of the steps
     * a round already asks is asked in that round too ({@link StepInterpreter}).
     */
    static Set<String> reads(OperationStepSpec step) {
        if (step instanceof OperationStepElicitSpec elicit) {
            return reads(elicit);
        }
        Set<String> names = new HashSet<>();
        if (step instanceof OperationStepSampleSpec sample) {
            if (sample.getMessages() != null) {
                for (OperationStepSampleSpec.Message message : sample.getMessages()) {
                    names.addAll(Resolver.referencedNames(message.getText()));
                }
            }
            names.addAll(Resolver.referencedNames(sample.getSystemPrompt()));
        }
        return names;
    }

    /**
     * The top-level names an {@code elicit} step reads when it is asked or answered: those of
     * its message, its URL and its check's {@code with} values.
     */
    static Set<String> reads(OperationStepElicitSpec step) {
        Set<String> names = new HashSet<>(Resolver.referencedNames(step.getMessage()));
        names.addAll(Resolver.referencedNames(step.getUrl()));
        if (step.getCheck() != null) {
            collectReads(step.getCheck().getWith(), names);
        }
        return names;
    }

    private static void collectReads(Object value, Set<String> names) {
        if (value instanceof String template) {
            names.addAll(Resolver.referencedNames(template));
        } else if (value instanceof Map<?, ?> map) {
            map.values().forEach(nested -> collectReads(nested, names));
        } else if (value instanceof java.util.Collection<?> items) {
            items.forEach(nested -> collectReads(nested, names));
        }
    }

    /**
     * Whether {@code answer} answers the form mode {@code elicit} step {@code step}: an accepted
     * answer must hold a value of the declared {@code type}, and one of its {@code enum} when it
     * declares one, for every field, since every field is required. A declined or cancelled
     * answer, and any answer to a URL mode step, which carries no content, answers it, and the
     * step decides. An answer that does not is ignored, so the caller is asked again under the
     * same key, as MCP's multi round-trip requests do for missing information (SEP-2322).
     */
    static boolean answers(OperationStepElicitSpec step, Object answer) {
        if (step.isUrlMode() || step.getFields() == null || !(answer instanceof JsonNode node)
                || !"accept".equals(node.path("action").asString(""))) {
            return true;
        }
        JsonNode content = node.path("content");
        for (Map.Entry<String, Object> field : step.getFields().entrySet()) {
            JsonNode value = content.isObject() ? content.get(field.getKey()) : null;
            if (value == null || value.isNull() || !matches(field.getValue(), value)) {
                return false;
            }
        }
        return true;
    }

    /** Whether {@code value} has the {@code type} and is one of the {@code enum} of a field. */
    private static boolean matches(Object property, JsonNode value) {
        if (!(property instanceof Map<?, ?> schema)) {
            return true;
        }
        boolean typed = switch (String.valueOf(schema.get("type"))) {
            case "string" -> value.isString();
            case "number" -> value.isNumber();
            case "integer" -> value.isIntegralNumber()
                    || (value.isNumber() && value.decimalValue().stripTrailingZeros().scale() <= 0);
            case "boolean" -> value.isBoolean();
            default -> true;
        };
        if (!typed) {
            return false;
        }
        if (schema.get("enum") instanceof java.util.Collection<?> values && !values.isEmpty()) {
            return values.stream().anyMatch(allowed -> JSON.valueToTree(allowed).equals(value));
        }
        return true;
    }

    /**
     * Whether an exposed entry may ask its caller for input.
     *
     * @param ref the flow the entry references with {@code ref:}, or {@code null}
     * @param call the entry's singleton {@code call:}, used when it references no flow; may be
     *        {@code null}
     * @param steps the entry's own steps, used when it references no flow; may be {@code null}
     */
    public static boolean mayAsk(Capability capability, String ref, ServerCallSpec call,
            Map<String, OperationStepSpec> steps) {
        return !modes(capability, ref, call, steps).isEmpty();
    }

    /**
     * What an exposed entry may ask its caller for, each a capability the caller must declare:
     * the elicitation modes {@code form} and {@code url} of its {@code elicit} steps, and form
     * for a consumed MCP tool declared {@code mayElicit: true}, whose questions pass through in
     * form mode only; {@link ClientRequests#SAMPLING} for a {@code sample} step or a consumed
     * MCP tool declared {@code maySample: true}, and {@link ClientRequests#ROOTS} for a
     * {@code roots} step or one declared {@code mayListRoots: true}. Empty when the entry cannot
     * ask.
     *
     * @param ref the flow the entry references with {@code ref:}, or {@code null}
     * @param call the entry's singleton {@code call:}, used when it references no flow; may be
     *        {@code null}
     * @param steps the entry's own steps, used when it references no flow; may be {@code null}
     */
    public static Set<String> modes(Capability capability, String ref, ServerCallSpec call,
            Map<String, OperationStepSpec> steps) {
        Set<AggregateFlow> seen = new HashSet<>();
        Set<String> modes = new TreeSet<>();
        if (ref != null) {
            collect(capability, findFlow(capability, ref), seen, modes);
        } else {
            collectCall(capability, call, seen, modes);
            collect(capability, steps, seen, modes);
        }
        return modes;
    }

    private static void collect(Capability capability, AggregateFlow flow,
            Set<AggregateFlow> seen, Set<String> modes) {
        if (flow == null || !seen.add(flow)) {
            return;
        }
        collectCall(capability, flow.getCall(), seen, modes);
        collect(capability, flow.getSteps(), seen, modes);
    }

    /** The modes of a singleton {@code call:} to a tool or a flow that may ask. */
    private static void collectCall(Capability capability, ServerCallSpec call,
            Set<AggregateFlow> seen, Set<String> modes) {
        if (call != null && call.getOperation() != null) {
            collectTarget(capability, call.getOperation(), seen, modes);
        }
    }

    private static void collectTarget(Capability capability, String target,
            Set<AggregateFlow> seen, Set<String> modes) {
        modes.addAll(consumedToolModes(capability, target));
        collect(capability, findFlow(capability, target), seen, modes);
    }

    private static void collect(Capability capability, Map<String, OperationStepSpec> steps,
            Set<AggregateFlow> seen, Set<String> modes) {
        if (steps == null) {
            return;
        }
        for (OperationStepSpec step : NestedSteps.all(steps)) {
            if (step instanceof OperationStepElicitSpec elicit) {
                modes.add(elicit.isUrlMode() ? OperationStepElicitSpec.URL
                        : OperationStepElicitSpec.FORM);
            } else if (step instanceof OperationStepSampleSpec) {
                modes.add(ClientRequests.SAMPLING);
            } else if (step instanceof OperationStepRootsSpec) {
                modes.add(ClientRequests.ROOTS);
            } else if (step instanceof OperationStepCallSpec call && call.getCall() != null) {
                collectTarget(capability, call.getCall(), seen, modes);
            }
        }
    }

    /**
     * What a consumed MCP tool's upstream may ask the caller for, through Ikanos: {@code form}
     * for {@code mayElicit} (its questions pass through in form mode only),
     * {@link ClientRequests#SAMPLING} for {@code maySample} and {@link ClientRequests#ROOTS} for
     * {@code mayListRoots}. Empty when {@code call} names no such tool.
     */
    public static Set<String> consumedToolModes(Capability capability, String call) {
        McpClientToolSpec spec = consumedTool(capability, call);
        if (spec == null) {
            return Set.of();
        }
        Set<String> modes = new TreeSet<>();
        if (spec.mayElicit()) {
            modes.add(OperationStepElicitSpec.FORM);
        }
        if (spec.maySample()) {
            modes.add(ClientRequests.SAMPLING);
        }
        if (spec.mayListRoots()) {
            modes.add(ClientRequests.ROOTS);
        }
        return modes;
    }

    /** The consumed MCP tool {@code call} names ({@code namespace.tool}), or {@code null}. */
    private static McpClientToolSpec consumedTool(Capability capability, String call) {
        int dot = call.indexOf('.');
        if (dot <= 0 || capability.getSpec() == null || capability.getSpec().getCapability() == null
                || capability.getSpec().getCapability().getConsumes() == null) {
            return null;
        }
        String namespace = call.substring(0, dot);
        String tool = call.substring(dot + 1);
        for (ClientSpec client : capability.getSpec().getCapability().getConsumes()) {
            if (client instanceof McpClientSpec mcp && namespace.equals(mcp.getNamespace())
                    && mcp.getTools() != null) {
                return mcp.getTools().get(tool);
            }
        }
        return null;
    }

    private static AggregateFlow findFlow(Capability capability, String ref) {
        try {
            return capability.lookupFlow(ref);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
