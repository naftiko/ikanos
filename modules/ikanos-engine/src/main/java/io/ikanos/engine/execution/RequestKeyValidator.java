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
import io.ikanos.spec.util.OperationStepCallSpec;
import io.ikanos.spec.util.OperationStepElicitSpec;
import io.ikanos.spec.util.OperationStepSpec;

/**
 * Load-time check of the {@code requestKey} of {@code elicit} steps.
 *
 * <p>A step that declares a {@code requestKey} is asked, and answered, under that key as written,
 * whatever the path of the steps that call its flow ({@link ExecutionInputs#keyOf}). The answers
 * of a request accumulate over its rounds, so two input requests one exposed entry can make
 * under the same key would answer each other, in one round or in a later one. This check refuses,
 * for each MCP tool and resource and each REST operation, every {@code requestKey} it reaches
 * more than once: two steps declaring it, directly or through the flows it calls at any depth,
 * or one step in a flow the entry reaches twice. Steps without a {@code requestKey} keep the path
 * key, which is unique by construction. It also checks each {@code requestKey} against the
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
        steps.forEach((key, step) -> {
            if (step instanceof OperationStepElicitSpec elicit
                    && elicit.getRequestKey() != null) {
                checkFormat(elicit.getRequestKey(), label + ", step '"
                        + (step.getName() != null ? step.getName() : key) + "'");
            }
        });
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

    private static Map<String, AggregateFlowSpec> flowsOf(CapabilitySpec capability) {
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
     * Refuses a {@code requestKey} the entry reaches twice. Like {@link Elicitation#mayAsk}, an
     * entry that references a flow runs that flow only.
     */
    static void check(String label, String ref, ServerCallSpec call,
            Map<String, OperationStepSpec> steps, Map<String, AggregateFlowSpec> flows) {
        Map<String, List<String>> declared = new LinkedHashMap<>();
        if (ref != null) {
            collectFlow(ref, "", flows, declared, 0);
        } else {
            collectCall(call, "", flows, declared, 0);
            collectSteps(steps, "", flows, declared, 0);
        }
        declared.forEach((key, paths) -> {
            if (paths.size() > 1) {
                throw new IllegalArgumentException(label + " can ask for input twice under the "
                        + "requestKey '" + key + "' (" + String.join(", ", paths) + "): the "
                        + "answer to one would answer the other. Give each elicit step a "
                        + "requestKey of its own, or call its flow once.");
            }
        });
    }

    private static void collectFlow(String name, String prefix,
            Map<String, AggregateFlowSpec> flows, Map<String, List<String>> declared,
            int depth) {
        AggregateFlowSpec flow = flows.get(name);
        // The depth guard only protects against a cycle FlowCallValidator would have refused.
        if (flow == null || depth > flows.size()) {
            return;
        }
        collectCall(flow.getCall(), prefix, flows, declared, depth + 1);
        collectSteps(flow.getSteps(), prefix, flows, declared, depth + 1);
    }

    private static void collectCall(ServerCallSpec call, String prefix,
            Map<String, AggregateFlowSpec> flows, Map<String, List<String>> declared,
            int depth) {
        if (call != null && call.getOperation() != null) {
            collectFlow(call.getOperation(), prefix + "call/", flows, declared, depth);
        }
    }

    private static void collectSteps(Map<String, OperationStepSpec> steps, String prefix,
            Map<String, AggregateFlowSpec> flows, Map<String, List<String>> declared,
            int depth) {
        if (steps == null) {
            return;
        }
        for (Map.Entry<String, OperationStepSpec> entry : steps.entrySet()) {
            OperationStepSpec step = entry.getValue();
            String name = step != null && step.getName() != null ? step.getName()
                    : entry.getKey();
            String path = prefix + "steps/" + name;
            if (step instanceof OperationStepElicitSpec elicit
                    && elicit.getRequestKey() != null) {
                checkFormat(elicit.getRequestKey(), "Step '" + name + "'");
                declared.computeIfAbsent(elicit.getRequestKey(), k -> new ArrayList<>())
                        .add(path);
            } else if (step instanceof OperationStepCallSpec callStep
                    && callStep.getCall() != null) {
                collectFlow(callStep.getCall(), path + "/", flows, declared, depth);
            }
        }
    }
}
