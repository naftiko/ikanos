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

import java.util.Map;
import io.ikanos.spec.CapabilitySpec;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.aggregates.AggregateFlowSpec;
import io.ikanos.spec.exposes.ServerCallSpec;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.exposes.rest.RestServerOperationSpec;
import io.ikanos.spec.exposes.rest.RestServerResourceSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;
import io.ikanos.spec.util.NestedSteps;
import io.ikanos.spec.util.OperationStepCallSpec;
import io.ikanos.spec.util.OperationStepRootsSpec;
import io.ikanos.spec.util.OperationStepSampleSpec;
import io.ikanos.spec.util.OperationStepSpec;

/**
 * Load-time check that no REST operation reaches a {@code sample} or {@code roots} step,
 * directly or through the flows it calls or references at any depth: only an MCP client can
 * answer a sampling or roots request, and only one that declares the capability, while a REST
 * caller declares no capabilities and has no roots. A flow an MCP tool and a REST operation
 * share through {@code ref} is refused on the REST side.
 *
 * <p>It runs after {@code FlowCallValidator}, so the calls between flows have no cycle. A call to
 * a flow that does not exist, or one in an imported namespace not yet resolved, is skipped: other
 * checks report it.</p>
 */
public final class McpOnlyStepValidator {

    private McpOnlyStepValidator() {
    }

    /**
     * @throws IllegalArgumentException naming the REST operation, the step and its path
     */
    public static void validate(IkanosSpec spec) {
        CapabilitySpec capability = spec != null ? spec.getCapability() : null;
        if (capability == null || capability.getExposes() == null) {
            return;
        }
        Map<String, AggregateFlowSpec> flows = RequestKeyValidator.flowsOf(capability);
        for (ServerSpec server : capability.getExposes()) {
            if (!(server instanceof RestServerSpec rest)) {
                continue;
            }
            for (RestServerResourceSpec resource : rest.getResources().values()) {
                for (RestServerOperationSpec operation : resource.getOperations().values()) {
                    String found = operation.getRef() != null
                            ? inFlow(operation.getRef(), "", flows, 0)
                            : first(inCall(operation.getCall(), "", flows, 0),
                                    inSteps(operation.getSteps(), "", flows, 0));
                    if (found != null) {
                        throw new IllegalArgumentException("REST operation '"
                                + operation.getName() + "'"
                                + (operation.getRef() != null
                                        ? " (ref " + operation.getRef() + ")" : "")
                                + " reaches the " + found + ", which only an MCP client can"
                                + " answer: sampling and roots requests are MCP only. Expose it"
                                + " through an MCP tool, or remove the step from what the REST"
                                + " operation runs.");
                    }
                }
            }
        }
    }

    private static String first(String a, String b) {
        return a != null ? a : b;
    }

    private static String inFlow(String name, String prefix, Map<String, AggregateFlowSpec> flows,
            int depth) {
        AggregateFlowSpec flow = flows.get(name);
        // The depth guard only protects against a cycle FlowCallValidator would have refused.
        if (flow == null || depth > flows.size()) {
            return null;
        }
        return first(inCall(flow.getCall(), prefix, flows, depth + 1),
                inSteps(flow.getSteps(), prefix, flows, depth + 1));
    }

    private static String inCall(ServerCallSpec call, String prefix,
            Map<String, AggregateFlowSpec> flows, int depth) {
        return call != null && call.getOperation() != null
                ? inFlow(call.getOperation(), prefix + "call/", flows, depth) : null;
    }

    /** The first sample or roots step reached, as {@code <type> step '<name>' at <path>}. */
    private static String inSteps(Map<String, OperationStepSpec> steps, String prefix,
            Map<String, AggregateFlowSpec> flows, int depth) {
        if (steps == null) {
            return null;
        }
        for (Map.Entry<String, OperationStepSpec> entry : steps.entrySet()) {
            OperationStepSpec step = entry.getValue();
            String name = step != null && step.getName() != null ? step.getName()
                    : entry.getKey();
            String path = prefix + "steps/" + name;
            if (step instanceof OperationStepSampleSpec || step instanceof OperationStepRootsSpec) {
                return step.getType() + " step '" + name + "' at " + path;
            }
            if (step instanceof OperationStepCallSpec callStep && callStep.getCall() != null) {
                String found = inFlow(callStep.getCall(), path + "/", flows, depth);
                if (found != null) {
                    return found;
                }
            }
            if (step instanceof NestedSteps nested) {
                // The tracks of a parallel step, the do of a forEach, the paths of a choice.
                String found = inSteps(nested.nestedSteps(), path + "/", flows, depth);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }
}
