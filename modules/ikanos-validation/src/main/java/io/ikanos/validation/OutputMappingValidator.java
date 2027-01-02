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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import io.ikanos.spec.CapabilitySpec;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.aggregates.AggregateFlowSpec;
import io.ikanos.spec.aggregates.AggregateSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.http.HttpClientOperationSpec;
import io.ikanos.spec.consumes.http.HttpClientResourceSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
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
import io.ikanos.spec.util.OperationStepSpec;

import io.ikanos.validation.JsonPathInputs;
/**
 * Load-time checks of the JSONPath {@code mapping} of outputs (#1104).
 *
 * <p>Errors, which fail the load and {@code ikanos validate}:</p>
 * <ul>
 *   <li>a mapping that does not compile, read the way the runtime reads it: with its retry in
 *       bracket notation for property names with spaces, except in a mapping that reads an
 *       input, which is read as written;</li>
 *   <li>an input placeholder outside a filter, or where a property name goes
 *       ({@code @.{{x}}}, {@code @[{{x}}]}), or a {@code {{} that opens no placeholder;</li>
 *   <li>{@code select} or an input placeholder on an output object with properties, or on
 *       object items, which the runtime reads from the root or from each element, never
 *       through their mapping;</li>
 *   <li>{@code select: first}, {@code last} or {@code single} on an array output whose mapping
 *       ends with a filter or a wildcard: the match it keeps is one element of the list, never
 *       a list, so the output would always be {@code null};</li>
 *   <li>an input placeholder in the output of a consumed operation, which has no caller.</li>
 * </ul>
 *
 * <p>Warnings: a placeholder that names no input the MCP tool, MCP resource, REST operation or
 * aggregate flow declares. It does not fail, since an input can come from elsewhere (an inherited
 * flow input, a {@code with} value); it resolves to {@code null} when absent. And a
 * {@code {{name}}} inside a quoted string or a regular expression, which stays literal text.</p>
 */
public final class OutputMappingValidator {

    /** A URI template variable of an MCP resource, {@code {name}}. */
    private static final Pattern URI_VARIABLE = Pattern.compile("\\{([^{}]+)\\}");

    private OutputMappingValidator() {
    }

    /**
     * Fail the load on the first errors found.
     *
     * @throws IllegalArgumentException listing the errors, when there are any
     */
    public static void validate(IkanosSpec spec) {
        List<String> errors = findErrors(spec);
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", errors));
        }
    }

    /**
     * @return the errors of the output mappings of a spec, empty when there are none
     */
    public static List<String> findErrors(IkanosSpec spec) {
        Walk walk = new Walk();
        walk.all(spec);
        return walk.errors;
    }

    /**
     * @return the warnings of the output mappings of a spec, empty when there are none
     */
    public static List<String> findWarnings(IkanosSpec spec) {
        Walk walk = new Walk();
        walk.all(spec);
        return walk.warnings;
    }

    private static final class Walk {

        final List<String> errors = new ArrayList<>();
        final List<String> warnings = new ArrayList<>();

        void all(IkanosSpec spec) {
            if (spec == null) {
                return;
            }
            List<ClientSpec> clients = new ArrayList<>();
            if (spec.getConsumes() != null) {
                clients.addAll(spec.getConsumes());
            }
            CapabilitySpec capability = spec.getCapability();
            if (capability != null && capability.getConsumes() != null) {
                clients.addAll(capability.getConsumes());
            }
            for (ClientSpec client : clients) {
                if (client instanceof HttpClientSpec http) {
                    consumed(http);
                }
            }
            if (capability == null) {
                return;
            }
            if (capability.getExposes() != null) {
                for (ServerSpec server : capability.getExposes()) {
                    if (server instanceof McpServerSpec mcp) {
                        mcp(mcp);
                    } else if (server instanceof RestServerSpec rest) {
                        rest(rest);
                    }
                }
            }
            if (capability.getAggregates() != null) {
                for (AggregateSpec aggregate : capability.getAggregates().values()) {
                    for (AggregateFlowSpec flow : aggregate.getFlows().values()) {
                        Set<String> inputs = new LinkedHashSet<>(flow.getInputParameters().keySet());
                        addKeys(inputs, flow.getWith());
                        String location = "Aggregate '" + aggregate.getNamespace()
                                + "', flow '" + flow.getName() + "'";
                        outputs(flow.getOutputParameters(), location, inputs, true);
                        stepOutputs(flow.getSteps(), location, inputs, true);
                    }
                }
            }
        }

        private void consumed(HttpClientSpec http) {
            if (http.getResources() == null) {
                return;
            }
            for (HttpClientResourceSpec resource : http.getResources().values()) {
                if (resource.getOperations() == null) {
                    continue;
                }
                for (HttpClientOperationSpec operation : resource.getOperations().values()) {
                    String location = "Consumed adapter '" + http.getNamespace() + "', operation '"
                            + operation.getName() + "'";
                    for (OutputParameterSpec output : operation.getOutputParameters()) {
                        consumedOutput(output, location);
                    }
                }
            }
        }

        private void consumedOutput(OutputParameterSpec output, String location) {
            if (output == null) {
                return;
            }
            String mapping = output.getMapping();
            if (JsonPathInputs.hasPlaceholders(mapping)) {
                errors.add(location + ": mapping '" + mapping + "' reads an input, which only"
                        + " the outputs of an MCP tool, MCP resource, REST operation or aggregate"
                        + " flow can do.");
            } else {
                compile(mapping, location);
            }
            consumedOutput(output.getItems(), location);
            consumedOutput(output.getValues(), location);
            for (OutputParameterSpec property : output.getProperties()) {
                consumedOutput(property, location);
            }
        }

        private void mcp(McpServerSpec mcp) {
            String adapter = "MCP adapter '" + mcp.getNamespace() + "'";
            for (McpServerToolSpec tool : mcp.getTools().values()) {
                Set<String> inputs = new LinkedHashSet<>();
                for (InputParameterSpec input : tool.getInputParameters()) {
                    inputs.add(input.getName());
                }
                // A ref tool that declares no inputs of its own takes the flow's, unknown here,
                // whatever its 'with' sets (RefInputs.ownOrFlow)
                boolean checkNames = tool.getRef() == null || !inputs.isEmpty();
                addKeys(inputs, tool.getWith());
                String location = adapter + ", tool '" + tool.getName() + "'";
                outputs(tool.getOutputParameters(), location, inputs, checkNames);
                stepOutputs(tool.getSteps(), location, inputs, checkNames);
            }
            for (McpServerResourceSpec resource : mcp.getResources().values()) {
                Set<String> inputs = new LinkedHashSet<>();
                if (resource.getUri() != null) {
                    Matcher matcher = URI_VARIABLE.matcher(resource.getUri());
                    while (matcher.find()) {
                        inputs.add(matcher.group(1).trim());
                    }
                }
                addKeys(inputs, resource.getWith());
                String location = adapter + ", resource '" + resource.getName() + "'";
                outputs(resource.getOutputParameters(), location, inputs, true);
                stepOutputs(resource.getSteps(), location, inputs, true);
            }
            for (Map.Entry<String, McpServerPromptSpec> prompt : mcp.getPrompts().entrySet()) {
                // A prompt's step outputs read its arguments (#1463)
                Set<String> inputs = new LinkedHashSet<>(prompt.getValue().getArguments().keySet());
                String name = prompt.getValue().getName() != null ? prompt.getValue().getName()
                        : prompt.getKey();
                stepOutputs(prompt.getValue().getSteps(), adapter + ", prompt '" + name + "'",
                        inputs, true);
            }
        }

        private void rest(RestServerSpec rest) {
            String adapter = "REST adapter '" + rest.getNamespace() + "'";
            for (RestServerResourceSpec resource : rest.getResources().values()) {
                for (RestServerOperationSpec operation : resource.getOperations().values()) {
                    Set<String> inputs = new LinkedHashSet<>();
                    for (InputParameterSpec input : resource.getInputParameters()) {
                        inputs.add(input.getName());
                    }
                    for (InputParameterSpec input : operation.getInputParameters()) {
                        inputs.add(input.getName());
                    }
                    // Same rule as RefInputs.forRestOperation: 'with' does not stop inheriting
                    boolean checkNames = operation.getRef() == null || !inputs.isEmpty();
                    addKeys(inputs, operation.getWith());
                    String location = adapter + ", operation '" + operation.getName() + "'";
                    outputs(operation.getOutputParameters(), location, inputs, checkNames);
                    stepOutputs(operation.getSteps(), location, inputs, checkNames);
                }
            }
        }

        private void outputs(List<OutputParameterSpec> outputs, String location,
                Set<String> inputs, boolean checkNames) {
            if (outputs == null) {
                return;
            }
            for (OutputParameterSpec output : outputs) {
                output(output, location, inputs, checkNames, true);
            }
        }

        /**
         * Check the outputs of the call steps of a unit, at any depth (#1463). Their filters may
         * read the unit's inputs and the outputs of its steps, by step name.
         */
        private void stepOutputs(Map<String, OperationStepSpec> steps, String location,
                Set<String> inputs, boolean checkNames) {
            List<OperationStepSpec> all = NestedSteps.all(steps);
            Set<String> names = new LinkedHashSet<>(inputs);
            for (OperationStepSpec step : all) {
                if (step.getName() != null) {
                    names.add(step.getName());
                }
            }
            for (OperationStepSpec step : all) {
                if (step instanceof OperationStepCallSpec call) {
                    outputs(call.getOutputParameters(), location + ", step '" + call.getName()
                            + "'", names, checkNames);
                }
            }
        }

        /**
         * @param readFromRoot whether the runtime reads an object with properties here from the
         *        response root or from each element, never through its mapping: an output and
         *        array items
         */
        private void output(OutputParameterSpec output, String location, Set<String> inputs,
                boolean checkNames, boolean readFromRoot) {
            if (output == null) {
                return;
            }
            // A named 'value' starting with '$' is read as a mapping, the JSONPath of a consumed
            // output: here it may be a static value ("$9.99"), which the author never wrote as a
            // mapping, so it is left as the runtime has always read it
            String mapping = output.isMappingFromValue() ? null : output.getMapping();
            if (readFromRoot && "object".equalsIgnoreCase(output.getType())
                    && !output.getProperties().isEmpty()
                    && (output.getSelect() != null || JsonPathInputs.hasPlaceholders(mapping))) {
                errors.add(location + ": an output object with properties, or object items, is"
                        + " read from the response root or from each element, never through its"
                        + " mapping, so its 'select' and input placeholders have no effect. Move"
                        + " the object under a property, whose mapping selects it, or drop its"
                        + " properties to return the selected object as it is.");
            }
            String select = output.getSelect();
            if ("array".equalsIgnoreCase(output.getType()) && select != null
                    && !"all".equals(select)
                    && JsonPaths.endsWithElementSelector(mapping)) {
                errors.add(location + ": 'select: " + select + "' on an array output keeps one"
                        + " match of mapping '" + mapping + "', which ends with a filter or a"
                        + " wildcard: its matches are the list's elements, not lists, so the"
                        + " output is always null. Use 'select: all' for the list of matches, or"
                        + " type object or a scalar type for one element.");
            }
            if (mapping != null) {
                warnings.addAll(JsonPathInputs.findWarnings(mapping, location));
                List<String> placement = JsonPathInputs.findErrors(mapping, location);
                errors.addAll(placement);
                if (placement.isEmpty()) {
                    if (JsonPathInputs.names(mapping).isEmpty()) {
                        compile(mapping, location);
                    } else {
                        compileBound(mapping, location);
                    }
                    if (checkNames) {
                        for (String name : JsonPathInputs.names(mapping)) {
                            if (!declared(name, inputs)) {
                                warnings.add(location + ": placeholder {{" + name + "}} in"
                                        + " mapping '" + mapping + "' names no declared input,"
                                        + " so it reads null unless one is passed.");
                            }
                        }
                    }
                }
            }
            output(output.getItems(), location, inputs, checkNames, true);
            output(output.getValues(), location, inputs, checkNames, false);
            for (OutputParameterSpec property : output.getProperties()) {
                output(property, location, inputs, checkNames, false);
            }
        }

        /**
         * A mapping that reads inputs is evaluated as written, without the retry in bracket
         * notation, so that the retry never rewrites an inserted input: it must compile as is.
         */
        private void compileBound(String mapping, String location) {
            String error = JsonPaths.findCompileError(JsonPathInputs.withNullLiterals(mapping),
                    false);
            if (error != null) {
                String hint = JsonPaths.findCompileError(JsonPathInputs.withNullLiterals(mapping))
                        == null ? " Write a property name with spaces in bracket notation, such"
                                + " as $['order lines'], in a mapping that reads an input." : "";
                errors.add(location + ": mapping '" + mapping + "' is not a valid JSONPath: "
                        + error + hint);
            }
        }

        private void compile(String mapping, String location) {
            String error = JsonPaths.findCompileError(mapping);
            if (error != null) {
                errors.add(location + ": mapping '" + mapping + "' is not a valid JSONPath: "
                        + error);
            }
        }

        private static boolean declared(String name, Set<String> inputs) {
            if (inputs.contains(name) || name.startsWith("auth.")) {
                return true;
            }
            int dot = name.indexOf('.');
            return dot > 0 && inputs.contains(name.substring(0, dot));
        }

        private static void addKeys(Set<String> names, Map<String, Object> with) {
            if (with != null) {
                names.addAll(with.keySet());
            }
        }
    }
}
