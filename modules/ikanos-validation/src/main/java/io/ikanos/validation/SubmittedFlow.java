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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;

/**
 * A flow submitted through code mode once {@link SubmittedFlowValidator} has accepted it: the
 * parsed tree, its hash, the unit the runner executes (its steps, mappings and inputs, read from
 * that same tree), and the plan (the tools it may call, the approvals it needs, the worst case
 * of its tool calls). The runner executes {@link #unit()}, never the flow text again.
 *
 * @param tree the parsed flow, as validated
 * @param hash the SHA-256, in hexadecimal, of the canonical JSON of {@code tree}
 * @param unit the steps, mappings and input parameters, read from {@code tree}; each
 *        {@code forEach} carries its effective limit
 * @param tools the tools the flow may call, in the order they first appear, with what the
 *        catalog said of each
 * @param approvals why the flow needs the caller's approval before it runs: the tools that need
 *        it, and the source-to-sink paths, each as a sentence; empty when it needs none
 * @param worstCaseToolCalls the most tool calls a run may make, every branch and every loop at
 *        its limit
 * @param stepCount the steps the flow declares, nested steps included
 */
public record SubmittedFlow(JsonNode tree, String hash, McpServerToolSpec unit,
        Map<String, SubmittedFlowValidator.Tool> tools, List<String> approvals,
        int worstCaseToolCalls, int stepCount) {

    /** @return whether the flow needs the caller's approval before it runs */
    public boolean needsApproval() {
        return !approvals.isEmpty();
    }

    /**
     * Checks a call's {@code inputs} against the flow's {@code inputParameters}: each must be
     * declared, of its declared type, and each required one present.
     *
     * @param inputs the call's inputs, may be null or a missing node for none
     * @return the problems, empty when the inputs are acceptable
     */
    public List<SubmittedFlowValidator.Problem> checkInputs(JsonNode inputs) {
        List<SubmittedFlowValidator.Problem> problems = new ArrayList<>();
        JsonNode given = inputs == null || inputs.isMissingNode() || inputs.isNull()
                ? null : inputs;
        if (given != null && !given.isObject()) {
            problems.add(new SubmittedFlowValidator.Problem("inputs", "invalid-input",
                    "inputs must be an object"));
            return problems;
        }
        Set<String> declared = new java.util.LinkedHashSet<>();
        for (InputParameterSpec parameter : unit.getInputParameters()) {
            declared.add(parameter.getName());
            JsonNode value = given != null ? given.get(parameter.getName()) : null;
            if (value == null || value.isNull()) {
                if (parameter.isRequired()) {
                    problems.add(new SubmittedFlowValidator.Problem(
                            "inputs." + parameter.getName(), "invalid-input",
                            "required input '" + parameter.getName() + "' is missing"));
                }
                continue;
            }
            if (!hasType(value, parameter.getType())) {
                problems.add(new SubmittedFlowValidator.Problem("inputs." + parameter.getName(),
                        "invalid-input", "input '" + parameter.getName() + "' must be of type "
                                + parameter.getType()));
            }
        }
        if (given != null) {
            for (String name : given.propertyNames()) {
                if (!declared.contains(name)) {
                    problems.add(new SubmittedFlowValidator.Problem("inputs." + name,
                            "invalid-input", "input '" + name
                                    + "' is not declared in the flow's inputParameters"));
                }
            }
        }
        return problems;
    }

    private static boolean hasType(JsonNode value, String type) {
        return switch (type == null ? "string" : type) {
            case "string" -> value.isString();
            case "number" -> value.isNumber();
            case "integer" -> value.isIntegralNumber();
            case "boolean" -> value.isBoolean();
            case "array" -> value.isArray();
            case "object" -> value.isObject();
            default -> false;
        };
    }

    /**
     * The flow as logs, traces and {@code ikanos export flows} keep it: the canonical tree with
     * every literal value an agent wrote in a {@code with} replaced by {@code "<value>"}, and the
     * descriptions of its inputs removed, so neither data nor free text is kept. Templates,
     * guards and mappings are logic and stay.
     *
     * @return a new tree, in canonical key order
     */
    public JsonNode parameterized() {
        JsonNode copy = SubmittedFlowValidator.canonical(tree);
        for (JsonNode input : copy.path("inputParameters")) {
            if (input instanceof ObjectNode object) {
                object.remove("description");
            }
        }
        parameterize(copy);
        return copy;
    }

    private static void parameterize(JsonNode node) {
        if (node instanceof ObjectNode object) {
            if (object.get("with") instanceof ObjectNode with) {
                for (String key : new ArrayList<>(with.propertyNames())) {
                    JsonNode value = with.get(key);
                    if (!(value.isString() && value.asString().contains("{{"))) {
                        with.put(key, "<value>");
                    }
                }
            }
            for (JsonNode child : object) {
                parameterize(child);
            }
        } else if (node != null && node.isArray()) {
            for (JsonNode child : node) {
                parameterize(child);
            }
        }
    }
}
