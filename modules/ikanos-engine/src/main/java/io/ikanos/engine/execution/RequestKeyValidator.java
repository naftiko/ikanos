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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import io.ikanos.spec.CapabilitySpec;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.aggregates.AggregateFlowSpec;
import io.ikanos.spec.aggregates.AggregateSpec;
import io.ikanos.spec.exposes.ServerCallSpec;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerPromptSpec;
import io.ikanos.spec.exposes.mcp.McpServerResourceSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;
import io.ikanos.spec.exposes.rest.RestServerOperationSpec;
import io.ikanos.spec.exposes.rest.RestServerResourceSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;
import io.ikanos.spec.util.NestedSteps;
import io.ikanos.spec.util.OperationStepCallSpec;
import io.ikanos.spec.util.OperationStepChoiceSpec;
import io.ikanos.spec.util.OperationStepInputRequestSpec;
import io.ikanos.spec.util.OperationStepForEachSpec;
import io.ikanos.spec.util.OperationStepParallelSpec;
import io.ikanos.spec.util.OperationStepSequenceSpec;
import io.ikanos.spec.util.OperationStepSpec;

/**
 * Load-time check of the {@code requestKey} of {@code elicit}, {@code sample} and {@code roots}
 * steps.
 *
 * <p>A step that declares a {@code requestKey} is asked, and answered, under that key as written,
 * whatever the path of the steps that call its flow ({@link ExecutionInputs#keyOf}). The answers
 * of a request accumulate over its rounds, so two input requests one exposed entry can make
 * under the same key would answer each other, in one round or in a later one. This check refuses,
 * for each MCP tool and resource and each REST operation, every {@code requestKey} it reaches
 * more than once: two steps declaring it, directly or through the flows it calls at any depth,
 * or one step in a flow the entry reaches twice. Steps without a {@code requestKey} keep the path
 * key, which is unique by construction. It walks into the container steps: a {@code sequence}'s
 * steps, a {@code choice}'s {@code then} and {@code else} as alternatives (one runs), a
 * {@code forEach}'s {@code do} and a {@code parallel}'s tracks. A fixed {@code requestKey}
 * reached inside a {@code forEach} or a {@code parallel} track, directly or through a flow called
 * there, is refused: every iteration, or every track, would ask under it in one round. It also
 * checks each {@code requestKey} against the
 * schema's format, since the load reads the YAML without the schema.</p>
 *
 * <p>It runs after {@code FlowCallValidator}, so the calls between flows have no cycle. A call to
 * a flow that does not exist, or one in an imported namespace not yet resolved, is skipped: other
 * checks report it.</p>
 */
public final class RequestKeyValidator {

    /** The schema's {@code requestKey} pattern. */
    static final Pattern FORMAT = Pattern.compile("^[A-Za-z_][A-Za-z0-9_.-]*$");

    /** The schema's {@code requestKey} maxLength. */
    static final int MAX_LENGTH = 128;

    private RequestKeyValidator() {
    }

    /**
     * @throws IllegalArgumentException naming the entry, the key and the steps that declare it
     */
    public static void validate(IkanosSpec spec) {
        CapabilitySpec capability = spec != null ? spec.getCapability() : null;
        if (capability == null || capability.getExposes() == null) {
            return;
        }
        Map<String, AggregateFlowSpec> flows = flowsOf(capability);
        // The load reads the YAML without the JSON Schema: check the format here too, also on a
        // flow no entry reaches yet.
        flows.forEach((name, flow) -> checkFormats(flow.getSteps(), "Flow '" + name + "'"));
        for (ServerSpec server : capability.getExposes()) {
            if (server instanceof McpServerSpec mcp) {
                for (McpServerToolSpec tool : mcp.getTools().values()) {
                    check("MCP tool '" + tool.getName() + "'", tool.getRef(), tool.getCall(),
                            tool.getSteps(), flows);
                }
                for (McpServerResourceSpec resource : mcp.getResources().values()) {
                    check("MCP resource '" + resource.getName() + "'", null,
                            resource.getCall(), resource.getSteps(), flows);
                }
                for (McpServerPromptSpec prompt : mcp.getPrompts().values()) {
                    check("MCP prompt '" + prompt.getName() + "'", null, null,
                            prompt.getSteps(), flows);
                }
            } else if (server instanceof RestServerSpec rest) {
                for (RestServerResourceSpec resource : rest.getResources().values()) {
                    for (RestServerOperationSpec operation : resource.getOperations().values()) {
                        check("REST operation '" + operation.getName() + "'",
                                operation.getRef(), operation.getCall(), operation.getSteps(),
                                flows);
                    }
                }
            }
        }
    }

    private static void checkFormats(Map<String, OperationStepSpec> steps, String label) {
        if (steps == null) {
            return;
        }
        for (Map.Entry<String, OperationStepSpec> entry : List.copyOf(steps.entrySet())) {
            OperationStepSpec step = entry.getValue();
            if (step instanceof OperationStepInputRequestSpec asking
                    && asking.getRequestKey() != null) {
                checkFormat(asking.getRequestKey(), label + ", step '"
                        + (step.getName() != null ? step.getName() : entry.getKey()) + "'");
            }
            if (step instanceof NestedSteps nested) {
                checkFormats(nested.nestedSteps(), label);
            }
        }
    }

    /**
     * Refuses a {@code requestKey} the schema refuses: one with {@code /} could equal another
     * step's path key ({@code steps/confirm}), and one with {@code @} a task's round-qualified
     * key ({@code <key>@<n>}), so two questions would share a key and one answer fill both.
     *
     * @throws IllegalArgumentException naming {@code where} and the key
     */
    static void checkFormat(String requestKey, String where) {
        if (requestKey.length() > MAX_LENGTH || !FORMAT.matcher(requestKey).matches()) {
            throw new IllegalArgumentException(where + " declares the requestKey '"
                    + requestKey + "', which is not a valid input request key: it must start "
                    + "with a letter or '_', hold only letters, digits, '_', '.' and '-' (never "
                    + "'/' or '@', which path keys and task round keys use), and be at most "
                    + MAX_LENGTH + " characters long.");
        }
    }

    /** The flows of a capability by their qualified name, {@code <namespace>.<flow>}. */
    static Map<String, AggregateFlowSpec> flowsOf(CapabilitySpec capability) {
        Map<String, AggregateFlowSpec> flows = new LinkedHashMap<>();
        if (capability.getAggregates() == null) {
            return flows;
        }
        for (AggregateSpec aggregate : capability.getAggregates().values()) {
            if (aggregate == null || aggregate.getNamespace() == null) {
                continue;
            }
            for (AggregateFlowSpec flow : aggregate.getFlows().values()) {
                flows.put(aggregate.getNamespace() + "." + flow.getName(), flow);
            }
        }
        return flows;
    }

    /**
     * Refuses a {@code requestKey} the entry reaches twice, or reaches inside a {@code forEach}
     * or a {@code parallel} track. Like {@link Elicitation#mayAsk}, an entry that references a
     * flow runs that flow only.
     */
    static void check(String label, String ref, ServerCallSpec call,
            Map<String, OperationStepSpec> steps, Map<String, AggregateFlowSpec> flows) {
        Walk walk = new Walk(flows);
        if (ref != null) {
            collectFlow(ref, "", walk, null, 0);
        } else {
            collectCall(call, "", walk, null, 0);
            collectSteps(steps, "steps/", walk, null, 0);
        }
        walk.repeated.forEach((key, paths) -> {
            throw new IllegalArgumentException(label + " reaches the requestKey '" + key
                    + "' inside a forEach or a parallel track (" + String.join(", ", paths)
                    + "): every iteration, or every track, would ask under that key in one "
                    + "round, and one answer would fill them all. Remove the requestKey there: "
                    + "the step then keeps its path key, which is unique for each iteration "
                    + "and track.");
        });
        walk.declared.forEach((key, paths) -> {
            if (paths.size() > 1) {
                throw new IllegalArgumentException(label + " can ask for input twice under the "
                        + "requestKey '" + key + "' (" + String.join(", ", paths) + "): the "
                        + "answer to one would answer the other. Give each elicit step a "
                        + "requestKey of its own, or call its flow once.");
            }
        });
    }

    /** What one walk of an entry found. */
    private static final class Walk {
        final Map<String, AggregateFlowSpec> flows;
        /** requestKey to the paths of the steps declaring it, in order of reach. */
        Map<String, List<String>> declared = new LinkedHashMap<>();
        /** requestKey to the paths of the steps declaring it inside a forEach or a track. */
        final Map<String, List<String>> repeated = new LinkedHashMap<>();

        Walk(Map<String, AggregateFlowSpec> flows) {
            this.flows = flows;
        }
    }

    /**
     * @param repeat the {@code forEach} or {@code parallel} step the walk is inside, or null
     */
    private static void collectFlow(String name, String prefix, Walk walk, String repeat,
            int depth) {
        AggregateFlowSpec flow = walk.flows.get(name);
        // The depth guard only protects against a cycle FlowCallValidator would have refused.
        if (flow == null || depth > walk.flows.size()) {
            return;
        }
        collectCall(flow.getCall(), prefix, walk, repeat, depth + 1);
        collectSteps(flow.getSteps(), prefix + "steps/", walk, repeat, depth + 1);
    }

    private static void collectCall(ServerCallSpec call, String prefix, Walk walk,
            String repeat, int depth) {
        if (call != null && call.getOperation() != null) {
            collectFlow(call.getOperation(), prefix + "call/", walk, repeat, depth);
        }
    }

    /**
     * Walks the steps in order, into {@code sequence}, {@code choice}, {@code forEach} and
     * {@code parallel} steps. {@code base} is the path of the steps' parent, ending in "/".
     */
    private static void collectSteps(Map<String, OperationStepSpec> steps, String base,
            Walk walk, String repeat, int depth) {
        if (steps == null) {
            return;
        }
        for (Map.Entry<String, OperationStepSpec> entry : List.copyOf(steps.entrySet())) {
            collectStep(entry.getKey(), entry.getValue(), base, walk, repeat, depth);
        }
    }

    private static void collectStep(String key, OperationStepSpec step, String base, Walk walk,
            String repeat, int depth) {
        String name = step != null && step.getName() != null ? step.getName() : key;
        String path = base + name;
        if (step instanceof OperationStepInputRequestSpec asking && asking.getRequestKey() != null) {
            checkFormat(asking.getRequestKey(), "Step '" + name + "'");
            declare(walk.declared, asking.getRequestKey(), path);
            if (repeat != null) {
                declare(walk.repeated, asking.getRequestKey(), path);
            }
        } else if (step instanceof OperationStepCallSpec callStep
                && callStep.getCall() != null) {
            collectFlow(callStep.getCall(), path + "/", walk, repeat, depth);
        } else if (step instanceof OperationStepSequenceSpec sequence) {
            collectSteps(sequence.getSteps(), path + "/", walk, repeat, depth);
        } else if (step instanceof OperationStepChoiceSpec choice) {
            collectChoice(choice, path, walk, repeat, depth);
        } else if (step instanceof OperationStepForEachSpec forEach) {
            if (forEach.getDo() != null) {
                collectStep("do", forEach.getDo(), path + "/", walk,
                        repeat != null ? repeat : "forEach '" + name + "'", depth);
            }
        } else if (step instanceof OperationStepParallelSpec parallel) {
            collectSteps(parallel.getTracks(), path + "/", walk,
                    repeat != null ? repeat : "parallel '" + name + "'", depth);
        }
    }

    /**
     * The {@code then} and {@code else} steps are alternatives: one runs, so a key both declare
     * counts once, and a key reached twice in one of them still counts twice.
     */
    private static void collectChoice(OperationStepChoiceSpec choice, String path, Walk walk,
            String repeat, int depth) {
        Map<String, List<String>> before = walk.declared;
        Map<String, List<String>> thenKeys = new LinkedHashMap<>();
        Map<String, List<String>> elseKeys = new LinkedHashMap<>();
        walk.declared = thenKeys;
        if (choice.getThen() != null) {
            collectStep("then", choice.getThen(), path + "/", walk, repeat, depth);
        }
        walk.declared = elseKeys;
        if (choice.getElse() != null) {
            collectStep("else", choice.getElse(), path + "/", walk, repeat, depth);
        }
        walk.declared = before;
        Map<String, List<String>> merged = new LinkedHashMap<>(thenKeys);
        elseKeys.forEach((key, paths) -> merged.merge(key, paths,
                (a, b) -> b.size() > a.size() ? b : a));
        merged.forEach((key, paths) -> paths.forEach(p -> declare(before, key, p)));
    }

    private static void declare(Map<String, List<String>> into, String key, String path) {
        into.computeIfAbsent(key, k -> new ArrayList<>()).add(path);
    }
}
