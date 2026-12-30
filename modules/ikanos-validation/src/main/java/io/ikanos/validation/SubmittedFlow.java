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
     * A whole Mustache tag, kept in a parameterized template: without a brace inside, so text
     * that opens a tag JMustache reads as text is never kept with the tag after it.
     */
    private static final java.util.regex.Pattern TAG =
            java.util.regex.Pattern.compile("\\{\\{[^{}]*}}");

    /**
     * A quoted literal of a guard or a JSONPath, with its escapes: a CEL triple-quoted string
     * first, which may hold a quote.
     */
    static final java.util.regex.Pattern QUOTED = java.util.regex.Pattern.compile(
            "'''(?:[^\\\\]|\\\\[\\s\\S])*?'''|\"\"\"(?:[^\\\\]|\\\\[\\s\\S])*?\"\"\""
                    + "|'(?:[^'\\\\]|\\\\[\\s\\S])*'|\"(?:[^\"\\\\]|\\\\[\\s\\S])*\"");

    /** What a parameterized flow keeps in place of a literal. */
    static final String VALUE = "<value>";

    /**
     * The flow as logs, traces and {@code ikanos export flows} keep it: the canonical tree with
     * the descriptions of its inputs removed and every literal an agent wrote replaced by
     * {@code "<value>"}: a {@code with} value without a placeholder, the text around the
     * placeholders of one with them, and the quoted strings of guards, lookup values and
     * mappings. Names, placeholders, operators and numbers are logic and stay.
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
        for (JsonNode mapping : copy.path("mappings")) {
            if (mapping instanceof ObjectNode object && object.get("value") != null) {
                object.put("value",
                        JsonPaths.withoutQuoted(object.get("value").asString(), VALUE));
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
                    with.put(key, value.isString() && value.asString().contains("{{")
                            ? onlyTags(value.asString()) : VALUE);
                }
            }
            if (object.get("lookupValue") != null && object.get("lookupValue").isString()) {
                // A path keeps its logic; a literal or a template is a value, as in with
                String lookupValue = object.get("lookupValue").asString();
                object.put("lookupValue", lookupValue.startsWith("$")
                        ? JsonPaths.withoutQuoted(lookupValue, VALUE)
                        : lookupValue.contains("{{") ? onlyTags(lookupValue) : VALUE);
            }
            for (String key : List.of("onlyIf", "if", "items")) {
                if (object.get(key) != null && object.get(key).isString()) {
                    object.put(key, withoutQuoted(object.get(key).asString()));
                }
            }
            if (object.get("successCriteria") instanceof tools.jackson.databind.node.ArrayNode
                    criteria) {
                for (int i = 0; i < criteria.size(); i++) {
                    criteria.set(i, withoutQuoted(criteria.get(i).asString()));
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

    /** A template with each run of text between its tags replaced by {@link #VALUE}. */
    static String onlyTags(String template) {
        StringBuilder out = new StringBuilder();
        java.util.regex.Matcher tags = TAG.matcher(template);
        int last = 0;
        while (tags.find()) {
            if (tags.start() > last) {
                out.append(VALUE);
            }
            out.append(tags.group());
            last = tags.end();
        }
        if (last < template.length()) {
            out.append(VALUE);
        }
        return out.toString();
    }

    /**
     * A CEL expression with each quoted literal replaced by a quoted {@link #VALUE}: JSONPaths
     * go through {@link JsonPaths#withoutQuoted(String, String)}, which reads quotes as they do.
     */
    static String withoutQuoted(String expression) {
        return QUOTED.matcher(expression).replaceAll("'" + VALUE + "'");
    }
}
