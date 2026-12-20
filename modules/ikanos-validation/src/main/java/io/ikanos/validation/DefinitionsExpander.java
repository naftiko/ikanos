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
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;


import io.ikanos.validation.InputDefaults;
import io.ikanos.spec.CapabilitySpec;
import io.ikanos.spec.DefinitionsSpec;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.OutputParameterListOrMapDeserializer;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.aggregates.AggregateFlowSpec;
import io.ikanos.spec.aggregates.AggregateSpec;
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
import io.ikanos.spec.util.StepOutputMappingSpec;
import io.ikanos.spec.util.StructureSpec;

/**
 * Expands the shared {@code definitions} of MCP adapters, REST adapters and aggregates into the
 * tools, resources, operations and flows that use them (#910, #1000).
 *
 * <p>An MCP adapter, a REST adapter or an aggregate declares named {@code inputParameterSets}
 * and {@code schemas} in its {@code definitions} block. They are visible to that namespace
 * only:</p>
 * <ul>
 *   <li>On a REST adapter, {@code inputParameterSets} apply to resources (whose inputs their
 *       operations inherit) and to operations, and set entries are REST inputs ({@code in},
 *       {@code type}, {@code pattern}, {@code value}). REST inputs are flat, so its schemas are
 *       used in outputs only: {@code schema:} on a REST input is an error.</li>
 *   <li>{@code inputParameterSets: [names]} on an MCP tool or a flow applies the sets in order,
 *       then the unit's own {@code inputParameters}. An own entry replaces the set's entry with
 *       the same name whole, at the set entry's position. Two sets of one unit must not declare
 *       the same parameter.</li>
 *   <li>{@code schema: name} on an input (top level, {@code items}, {@code properties}), inside
 *       another schema, and in orchestrated (steps-mode) outputs, is replaced by a copy of the
 *       schema. Beside {@code schema:} an input only takes {@code description} (which replaces
 *       the schema's) and, at the top level, {@code required} and {@code default}; an output
 *       takes no other key.</li>
 *   <li>In an output, a schema gives only what an orchestrated output can declare: its
 *       {@code type} ({@code integer} becomes {@code number}), its {@code properties}, and its
 *       {@code items} when they are objects with properties. Input-only keywords
 *       ({@code description}, {@code enum}, {@code format}, {@code minimum}, {@code maximum},
 *       {@code required}, {@code additionalProperties}) do not apply to an output.</li>
 *   <li>In a mapped (call-mode) output, its {@code items} or a property, {@code schema:} comes
 *       with {@code mappings} (#1036): each key a path in the schema (property names joined by
 *       {@code .}, {@code []} for an array's items), each value the {@code mapping} that node
 *       carries inline. The use expands to the inline mapped output, with items of any type;
 *       beside {@code schema:} it takes only {@code mappings}, {@code mappingSets} and
 *       {@code mapping}, where the whole value is read. Every scalar, array and object without properties must be
 *       bound, and a binding the runtime never reads (object items, below nested arrays)
 *       is rejected.</li>
 *   <li>Beside {@code schema:} in a mapped output, {@code mappingSets: [names]} lists mapping
 *       sets of the definitions (#1133), each a map of such paths to JSONPaths. They merge by
 *       path, in order: a later set wins, and the reference's own {@code mappings} win last.
 *       The merged mappings bind the schema exactly as {@code mappings} alone would.</li>
 *   <li>A steps-mode {@code mappings} entry may list {@code mappingSets} too (#1150): its
 *       {@code target} roots the sets' paths and its {@code value} their JSONPaths. It expands to
 *       one entry per leaf path of the merged sets, at its position, and an explicit entry of
 *       the unit wins over an expanded one whose target is the same, an ancestor or a
 *       descendant of its own (an explicit {@code flagship} drops every entry expanded under
 *       it, an explicit {@code flagship.specs.tonnage} drops an expanded
 *       {@code flagship.specs}), as the runtime sets each target whole.</li>
 * </ul>
 *
 * <p>The result is the inline equivalent: once expanded, a unit holds no reference, so
 * {@code tools/list} advertises the same {@code inputSchema} and {@code outputSchema} as if the
 * definitions had been written out. Expansion runs after imports (an imported adapter or
 * aggregate carries its definitions) and before {@code ref} resolution, so a {@code ref} tool
 * whose sets give it inputs advertises them instead of the flow's, as its own
 * {@code inputParameters} would.</p>
 *
 * <p>Errors: an unknown reference, a reference of the wrong kind, a qualified ({@code a.b})
 * reference, a JSON Schema {@code $ref} (rejected by its presence, alone or beside
 * {@code schema:}), the same parameter from two sets of one unit, a cycle between schemas, keys
 * beside {@code schema:}, {@code schema:}, {@code mappings} or {@code mappingSets} in a mock
 * output or an MCP resource output, and in a mapped output a binding that leaves a scalar,
 * array or object without properties unbound, names a path the schema does not have, binds
 * what the runtime never reads (object items, below nested arrays, a {@code mapping} on an
 * output object), binds a value that is not a JSONPath, or comes without {@code schema:}, and
 * a mapping set whose values are not JSONPaths. Warning: a definition that no unit uses. Each
 * definition's content is checked once, as declared, without expanding it. Expansion is
 * bounded by {@link #MAX_EXPANDED_NODES} declarations emitted per namespace (an inline
 * declaration counts one, a schema use or a set entry the size of the copy it emits, charged
 * before the copy is made, a mapped schema use the entries of its mapping sets too, charged
 * before they are checked: for an orchestrated output, the size of the output shape it gives,
 * without the branches an output does not declare), so a document cannot multiply itself
 * without limit.</p>
 */
public final class DefinitionsExpander {

    /**
     * Upper bound on the parameter declarations that the tools or flows of one namespace may
     * emit once their definitions are expanded. Schemas that reference each other without a
     * cycle can still grow exponentially (two properties of the same schema at every level), so
     * expansion stops past this bound. Checking the definitions themselves costs nothing.
     */
    public static final int MAX_EXPANDED_NODES = 100_000;

    /**
     * Upper bound on the nesting depth of an expanded schema: its own nested declarations plus
     * those of every schema it references, directly or not. It keeps a long chain of schemas
     * that use each other from overflowing the stack of the recursive expansion.
     */
    public static final int MAX_EXPANDED_DEPTH = 64;

    /**
     * Longest path and longest value of a mapping set, in characters (YAML's implicit-key
     * limit). A use of a set copies its text into each entry it expands to, so a set's text is
     * bounded where it is declared: a set listed by many entries costs its length each time.
     */
    public static final int MAX_MAPPING_SET_TEXT = 1024;

    /** Most entries an error quotes from a list of paths; the others are counted. */
    static final int MAX_QUOTED_ENTRIES = 10;

    /** Longest path an error quotes whole; a longer one is cut. */
    static final int MAX_QUOTED_LENGTH = 100;

    /**
     * A list of paths quoted in an error, bounded in both ways: at most
     * {@link #MAX_QUOTED_ENTRIES} entries, each cut at {@link #MAX_QUOTED_LENGTH} characters,
     * then "and N more". A path may be 50,000 characters long and a definition may be used by
     * thousands of outputs, so what an error quotes from them is bounded as the text is built,
     * never after it. {@link #toString()} reads as a list: {@code [a, b and 3 more]}.
     */
    static final class Quoted {

        private final StringBuilder text = new StringBuilder();
        private int count;

        /** The bounded text of {@code paths}, as a list. */
        static String of(Collection<String> paths) {
            Quoted quoted = new Quoted();
            for (String path : paths) {
                quoted.add(path, null);
            }
            return quoted.toString();
        }

        /** The bounded text of {@code paths}, without the brackets. */
        static String joined(Collection<String> paths) {
            String text = of(paths);
            return text.substring(1, text.length() - 1);
        }

        /** Add a path, named after the mapping set it comes from when there is one. */
        void add(String path, String set) {
            if (count < MAX_QUOTED_ENTRIES) {
                if (count > 0) {
                    text.append(", ");
                }
                text.append(cut(path));
                if (set != null) {
                    text.append(" (mapping set '").append(cut(set)).append("')");
                }
            }
            count++;
        }

        boolean isEmpty() {
            return count == 0;
        }

        static String cut(String path) {
            return path.length() <= MAX_QUOTED_LENGTH ? path
                    : path.substring(0, MAX_QUOTED_LENGTH) + "...";
        }

        @Override
        public String toString() {
            StringBuilder out = new StringBuilder("[").append(text);
            if (count > MAX_QUOTED_ENTRIES) {
                out.append(" and ").append(count - MAX_QUOTED_ENTRIES).append(" more");
            }
            return out.append(']').toString();
        }
    }

    /**
     * The root of a steps-mode mapping: {@code $.} and a step name, which
     * {@code OperationStepExecutor.resolveJsonPathFromStepContext} reads up to the first
     * {@code .} or {@code [}.
     */
    private static final Pattern STEP_ROOT = Pattern.compile("\\$\\.[^.\\[\\]\\s]+");

    /**
     * The nesting levels of a mapping path: its property names, plus one for each {@code []}
     * step into an array's items. Counted without splitting the path, which may be long.
     */
    static int levels(String path) {
        int levels = 1;
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c == '.') {
                levels++;
            } else if (c == '[' && i + 1 < path.length() && path.charAt(i + 1) == ']') {
                levels++;
            }
        }
        return levels;
    }

    /** Whether a mapping set's path or value is longer than {@link #MAX_MAPPING_SET_TEXT}. */
    private static boolean isTooLong(String text) {
        return text != null && text.length() > MAX_MAPPING_SET_TEXT;
    }

    /** A bare definition name: no qualifier, no pointer. */
    private static final Pattern BARE_NAME = Pattern.compile("[a-zA-Z0-9-]+");

    /**
     * Findings of an expansion.
     *
     * @param errors   problems that make the document unusable, in document order
     * @param warnings problems that do not prevent loading, in document order
     */
    public record Result(List<String> errors, List<String> warnings) {
    }

    private DefinitionsExpander() {
    }

    /**
     * Expand the definitions of a capability being loaded. Warnings are logged; errors fail the
     * load.
     *
     * @param spec the capability, with its imports already resolved
     * @param warnings receives each warning
     * @throws IllegalArgumentException when a definition or one of its uses is invalid
     */
    public static void expand(IkanosSpec spec, java.util.function.Consumer<String> warnings) {
        Result result = expandAll(spec);
        result.warnings().forEach(warnings);
        if (!result.errors().isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", result.errors()));
        }
    }

    /**
     * Expand the definitions of every MCP adapter, REST adapter and aggregate of a document, in
     * the capability and at the root of a standalone file, and report what is wrong.
     *
     * @param spec the document; its tools, resources, operations and flows are rewritten in place
     * @return the errors and warnings found
     */
    public static Result expandAll(IkanosSpec spec) {
        Set<String> errors = new LinkedHashSet<>();
        Set<String> warnings = new LinkedHashSet<>();
        if (spec == null) {
            return new Result(List.of(), List.of());
        }
        CapabilitySpec capability = spec.getCapability();
        if (capability != null) {
            expandExposes(capability.getExposes(), errors, warnings);
            if (capability.getAggregates() != null) {
                expandAggregates(capability.getAggregates().values(), errors, warnings);
            }
        }
        expandExposes(spec.getExposes(), errors, warnings);
        expandAggregates(spec.getAggregates(), errors, warnings);
        return new Result(List.copyOf(errors), List.copyOf(warnings));
    }

    private static void expandExposes(List<ServerSpec> exposes, Set<String> errors,
            Set<String> warnings) {
        if (exposes == null) {
            return;
        }
        for (ServerSpec server : exposes) {
            if (server instanceof McpServerSpec mcp) {
                Namespace ns = new Namespace("MCP adapter '" + mcp.getNamespace() + "'", "tool",
                        mcp.getDefinitions(), errors, warnings);
                for (McpServerToolSpec tool : mcp.getTools().values()) {
                    ns.expandTool(tool);
                }
                for (Map.Entry<String, McpServerResourceSpec> resource
                        : mcp.getResources().entrySet()) {
                    ns.rejectResourceSchemas(resource.getKey(), resource.getValue());
                }
                for (Map.Entry<String, McpServerPromptSpec> prompt
                        : mcp.getPrompts().entrySet()) {
                    ns.rejectPromptSchemas(prompt.getKey(), prompt.getValue());
                }
                ns.finish();
            } else if (server instanceof RestServerSpec rest) {
                Namespace ns = new Namespace("REST adapter '" + rest.getNamespace() + "'",
                        "resource or operation", rest.getDefinitions(), errors, warnings, false);
                for (Map.Entry<String, RestServerResourceSpec> resource
                        : rest.getResources().entrySet()) {
                    ns.expandResource(resource.getKey(), resource.getValue());
                }
                ns.finish();
            }
        }
    }

    private static void expandAggregates(Iterable<AggregateSpec> aggregates, Set<String> errors,
            Set<String> warnings) {
        if (aggregates == null) {
            return;
        }
        for (AggregateSpec aggregate : aggregates) {
            if (aggregate == null || aggregate.getFlows() == null) {
                continue;
            }
            Namespace ns = new Namespace("aggregate '" + aggregate.getNamespace() + "'", "flow",
                    aggregate.getDefinitions(), errors, warnings);
            for (AggregateFlowSpec flow : aggregate.getFlows().values()) {
                ns.expandFlow(flow);
            }
            ns.finish();
        }
    }

    /**
     * The expansion state of one namespace (MCP adapter, REST adapter or aggregate): its
     * definitions, which of them are used, the schemas that form a cycle, and the expansion
     * budget.
     */
    static final class Namespace {

        private final String owner;
        private final String unitKind;
        private final boolean inputSchemas;
        private final Map<String, Map<String, InputParameterSpec>> sets;
        private final Map<String, InputParameterSpec> schemas;
        private final Map<String, Map<String, String>> mappingSets;
        private final Set<String> errors;
        private final Set<String> warnings;
        private final Set<String> usedSets = new HashSet<>();
        private final Set<String> usedSchemas = new HashSet<>();
        private final Set<String> usedMappingSets = new HashSet<>();
        /**
         * The mapping sets that declare a path nested deeper than a schema may be, or a path or a
         * value longer than {@link #MAX_MAPPING_SET_TEXT}: reported where declared, never used.
         */
        private final Set<String> deepMappingSets = new LinkedHashSet<>();
        private final Set<String> cyclic = new HashSet<>();
        private final Set<String> tooDeep = new HashSet<>();
        private final Set<String> checkedSchemas = new HashSet<>();
        private final Map<String, Long> sizes = new HashMap<>();
        private final Map<String, Long> outputSizes = new HashMap<>();
        private final Map<InputParameterSpec, Long> entrySizes = new IdentityHashMap<>();
        private long expandedNodes;
        private boolean overBudget;

        Namespace(String owner, String unitKind, DefinitionsSpec definitions, Set<String> errors,
                Set<String> warnings) {
            this(owner, unitKind, definitions, errors, warnings, true);
        }

        /**
         * @param inputSchemas whether the inputs of this namespace may use {@code schema:}. REST
         *                     inputs are flat ({@code in}, {@code type}, {@code pattern}), so a
         *                     REST adapter uses its schemas in outputs only.
         */
        Namespace(String owner, String unitKind, DefinitionsSpec definitions, Set<String> errors,
                Set<String> warnings, boolean inputSchemas) {
            this.owner = owner;
            this.unitKind = unitKind;
            this.inputSchemas = inputSchemas;
            this.sets = definitions != null && definitions.getInputParameterSets() != null
                    ? definitions.getInputParameterSets() : Map.of();
            this.schemas = definitions != null && definitions.getSchemas() != null
                    ? definitions.getSchemas() : Map.of();
            this.mappingSets = definitions != null && definitions.getMappingSets() != null
                    ? definitions.getMappingSets() : Map.of();
            for (Map.Entry<String, Map<String, String>> set : this.mappingSets.entrySet()) {
                for (Map.Entry<String, String> entry : set.getValue().entrySet()) {
                    if (levels(entry.getKey()) > MAX_EXPANDED_DEPTH
                            || isTooLong(entry.getKey()) || isTooLong(entry.getValue())) {
                        deepMappingSets.add(set.getKey());
                        break;
                    }
                }
            }
            this.errors = errors;
            this.warnings = warnings;
            findCycles();
        }

        void expandTool(McpServerToolSpec tool) {
            String location = owner + ", " + unitKind + " '" + tool.getName() + "'";
            Map<String, InputParameterSpec> own = new LinkedHashMap<>();
            for (InputParameterSpec param : tool.getInputParameters()) {
                own.put(param.getName(), param);
            }
            Map<String, InputParameterSpec> inputs =
                    expandInputs(location, tool.getInputParameterSets(), own);
            if (inputs != null) {
                tool.setInputParameters(inputs);
                tool.setInputParameterSets(List.of());
            }
            boolean orchestrated = tool.getSteps() != null && !tool.getSteps().isEmpty();
            // The map form is a mock tool's, whose outputs are static values: not mapped. A ref
            // tool's own outputs map its flow's result whatever their form
            // (ToolHandler.executeViaAggregate), as a call's would.
            List<OutputParameterSpec> outputs = expandOutputs(location, orchestrated,
                    !orchestrated && (!tool.isOutputParametersKeyed() || tool.getRef() != null),
                    tool.getOutputParameters());
            if (tool.isOutputParametersKeyed()) {
                // The map form marks a mock tool: keep it, or call inference treats the mock as
                // a tool to infer a call for.
                List<OutputParameterSpec> keyed =
                        new OutputParameterListOrMapDeserializer.KeyedList();
                keyed.addAll(outputs);
                outputs = keyed;
            }
            tool.setOutputParameters(outputs);
            expandStepMappings(location, tool.getMappings(), outputs, orchestrated);
            expandStepOutputs(location, tool.getSteps());
        }

        void expandFlow(AggregateFlowSpec flow) {
            String location = owner + ", " + unitKind + " '" + flow.getName() + "'";
            Map<String, InputParameterSpec> own = flow.getInputParameters() != null
                    ? new LinkedHashMap<>(flow.getInputParameters()) : new LinkedHashMap<>();
            Map<String, InputParameterSpec> inputs =
                    expandInputs(location, flow.getInputParameterSets(), own);
            if (inputs != null) {
                flow.setInputParameters(inputs);
                flow.setInputParameterSets(List.of());
            }
            boolean orchestrated = flow.getSteps() != null && !flow.getSteps().isEmpty();
            // A flow with neither call nor steps is a mock, whose outputs are static values
            flow.setOutputParameters(expandOutputs(location, orchestrated,
                    !orchestrated && flow.getCall() != null, flow.getOutputParameters()));
            expandStepMappings(location, flow.getMappings(), flow.getOutputParameters(),
                    orchestrated);
            expandStepOutputs(location, flow.getSteps());
        }

        /**
         * Expand a REST resource, then its operations. The resource's sets become its own
         * {@code inputParameters}, which its operations inherit as before.
         */
        void expandResource(String key, RestServerResourceSpec resource) {
            String name = resource.getName() != null ? resource.getName() : key;
            String location = owner + ", resource '" + name + "'";
            Map<String, InputParameterSpec> own = new LinkedHashMap<>();
            for (InputParameterSpec param : resource.getInputParameters()) {
                own.put(param.getName(), param);
            }
            Map<String, InputParameterSpec> inputs =
                    expandInputs(location, resource.getInputParameterSets(), own);
            if (inputs != null) {
                resource.setInputParameters(inputs);
                resource.setInputParameterSets(List.of());
            }
            for (Map.Entry<String, RestServerOperationSpec> operation
                    : resource.getOperations().entrySet()) {
                expandOperation(location, operation.getKey(), operation.getValue());
            }
        }

        /** Expand a REST operation: its sets, its inputs and its orchestrated outputs. */
        void expandOperation(String resourceLocation, String key,
                RestServerOperationSpec operation) {
            String name = operation.getName() != null ? operation.getName() : key;
            String location = resourceLocation + ", operation '" + name + "'";
            Map<String, InputParameterSpec> own = new LinkedHashMap<>();
            for (InputParameterSpec param : operation.getInputParameters()) {
                own.put(param.getName(), param);
            }
            Map<String, InputParameterSpec> inputs =
                    expandInputs(location, operation.getInputParameterSets(), own);
            if (inputs != null) {
                operation.setInputParameters(inputs);
                operation.setInputParameterSets(List.of());
            }
            boolean orchestrated = operation.getSteps() != null
                    && !operation.getSteps().isEmpty();
            // An operation with neither call, ref nor steps is a mock, whose outputs are static
            // values. A ref operation's own outputs map its flow's result
            // (ResourceRestlet.executeViaAggregate), as a call's would.
            operation.setOutputParameters(expandOutputs(location, orchestrated,
                    !orchestrated && (operation.getCall() != null || operation.getRef() != null),
                    operation.getOutputParameters()));
            expandStepMappings(location, operation.getMappings(),
                    operation.getOutputParameters(), orchestrated);
            expandStepOutputs(location, operation.getSteps());
        }

        /**
         * Expand the outputs of the call steps of a unit, at any depth (#1463): each is a mapped
         * output, as a call-mode tool's, so it takes {@code schema:} with {@code mappings} and
         * {@code mappingSets}.
         */
        void expandStepOutputs(String location, Map<String, OperationStepSpec> steps) {
            for (OperationStepSpec step : NestedSteps.all(steps)) {
                if (step instanceof OperationStepCallSpec call
                        && !call.getOutputParameters().isEmpty()) {
                    call.setOutputParameters(expandOutputs(
                            location + ", step '" + call.getName() + "'", false, true,
                            call.getOutputParameters()));
                }
            }
        }

        /**
         * Check the content of every definition, then report the definitions that no unit
         * uses. A definition that is never used is still checked, so a mistake in it does not
         * wait for its first use. Checking walks each definition once, as declared: it never
         * materializes an expansion, so it does not consume the expansion budget.
         */
        void finish() {
            for (Map.Entry<String, Map<String, InputParameterSpec>> set : sets.entrySet()) {
                for (InputParameterSpec param : set.getValue().values()) {
                    String location = setLocation(set.getKey(), param.getName());
                    checkContent(param, location, true);
                    checkDefault(param, location);
                }
            }
            for (String name : schemas.keySet()) {
                checkSchema(name);
            }
            checkMappingSets();
            for (String name : sets.keySet()) {
                if (!usedSets.contains(name)) {
                    warnings.add(owner + " declares the input parameter set '" + name
                            + "', which no " + unitKind + " uses.");
                }
            }
            for (String name : schemas.keySet()) {
                if (!usedSchemas.contains(name)) {
                    warnings.add(owner + " declares the schema '" + name + "', which no "
                            + unitKind + " uses.");
                }
            }
            for (String name : mappingSets.keySet()) {
                if (!usedMappingSets.contains(name)) {
                    warnings.add(owner + " declares the mapping set '" + name + "', which no "
                            + unitKind + " uses.");
                }
            }
        }

        /**
         * Check the values of every mapping set once, where it is declared: each must be a
         * JSONPath. Its paths depend on the schema it binds, so they are checked at each use.
         */
        private void checkMappingSets() {
            for (Map.Entry<String, Map<String, String>> set : mappingSets.entrySet()) {
                if (deepMappingSets.contains(set.getKey())) {
                    Quoted deep = new Quoted();
                    Quoted longPaths = new Quoted();
                    Quoted longValues = new Quoted();
                    for (Map.Entry<String, String> entry : set.getValue().entrySet()) {
                        if (levels(entry.getKey()) > MAX_EXPANDED_DEPTH) {
                            deep.add(entry.getKey(), null);
                        }
                        if (isTooLong(entry.getKey())) {
                            longPaths.add(entry.getKey(), null);
                        }
                        if (isTooLong(entry.getValue())) {
                            longValues.add(entry.getKey(), null);
                        }
                    }
                    String where = owner + ", mapping set '" + set.getKey() + "' ";
                    if (!deep.isEmpty()) {
                        errors.add(where + "binds the path " + deep + ", nested deeper than "
                                + MAX_EXPANDED_DEPTH + " levels, the most a schema may nest. The"
                                + " set is not used.");
                    }
                    if (!longPaths.isEmpty()) {
                        errors.add(where + "binds the path " + longPaths + ", longer than "
                                + MAX_MAPPING_SET_TEXT + " characters. The set is not used.");
                    }
                    if (!longValues.isEmpty()) {
                        errors.add(where + "binds " + longValues + " to a value longer than "
                                + MAX_MAPPING_SET_TEXT + " characters. The set is not used.");
                    }
                    continue;
                }
                if (set.getValue().isEmpty()) {
                    errors.add(owner + ", mapping set '" + set.getKey() + "' declares no"
                            + " mapping. Declare it as a map of paths to JSONPaths.");
                    continue;
                }
                List<String> notPaths = new ArrayList<>();
                for (Map.Entry<String, String> entry : set.getValue().entrySet()) {
                    addIf(notPaths, entry.getKey(),
                            entry.getValue() == null || !entry.getValue().trim().startsWith("$"));
                }
                if (!notPaths.isEmpty()) {
                    errors.add(owner + ", mapping set '" + set.getKey() + "' binds " + notPaths
                            + " to a value that is not a JSONPath (starting with '$'). A static"
                            + " 'value' is declared inline.");
                }
            }
        }

        /**
         * Check the default of a set entry against the type and enum it resolves to, through its
         * {@code schema:} reference if any, where the set declares it: an entry that no unit
         * emits (its set is unused, or every unit replaces it) is never checked on a tool or
         * flow input, and its default must not wait for its first use either. An untyped entry
         * is a {@code string}, as it is once emitted on a tool or flow.
         */
        private void checkDefault(InputParameterSpec param, String location) {
            InputParameterSpec resolved = param != null ? target(param) : null;
            if (resolved == null || param.getDefaultValue() == null
                    || resolved.getSchema() != null) {
                // A reference that does not expand is reported by checkContent
                return;
            }
            String type = resolved.getType() != null ? resolved.getType()
                    : InputParameterSpec.DEFAULT_MCP_TOOL_INPUT_TYPE;
            String error = InputDefaults.defaultError(param.getDefaultValue(), type,
                    resolved.getEnumeration());
            if (error != null) {
                errors.add(location + ": " + error + ".");
            }
        }

        /**
         * Merge the sets of a unit, in order, then its own inputs, and expand every schema
         * reference in them.
         *
         * @return the expanded inputs, or {@code null} when the unit uses no definition
         */
        Map<String, InputParameterSpec> expandInputs(String location, List<String> setNames,
                Map<String, InputParameterSpec> own) {
            boolean usesSets = setNames != null && !setNames.isEmpty();
            boolean usesSchemas = false;
            for (InputParameterSpec param : own.values()) {
                usesSchemas |= referencesSchema(param) || hasJsonSchemaRef(param);
            }
            if (!usesSets && !usesSchemas) {
                return null;
            }
            Map<String, InputParameterSpec> merged = new LinkedHashMap<>();
            Map<String, String> origins = new LinkedHashMap<>();
            // A mistake inside a set entry is reported once, at the set, not at every unit.
            if (usesSets) {
                for (String setName : setNames) {
                    Map<String, InputParameterSpec> set = resolveSet(setName, location);
                    if (set == null) {
                        continue;
                    }
                    for (InputParameterSpec param : set.values()) {
                        String previous = origins.get(param.getName());
                        if (previous != null) {
                            errors.add(location + ": input '" + param.getName()
                                    + "' comes from both input parameter sets '" + previous
                                    + "' and '" + setName + "'. Keep it in one set, or declare"
                                    + " it on the " + unitKind + ".");
                            continue;
                        }
                        origins.put(param.getName(), setName);
                        if (own.containsKey(param.getName())) {
                            // Replaced whole by the unit's own entry: nothing to emit.
                            merged.put(param.getName(), null);
                            continue;
                        }
                        // Charge the copy before making it: past the budget, nothing is copied.
                        if (!withinBudget(entrySize(param))) {
                            break;
                        }
                        merged.put(param.getName(), instantiateNode(param));
                    }
                }
            }
            merged.putAll(own);
            Map<String, InputParameterSpec> expanded = new LinkedHashMap<>();
            for (Map.Entry<String, InputParameterSpec> entry : merged.entrySet()) {
                String key = entry.getKey();
                if (own.containsKey(key)) {
                    expanded.put(key, expandInput(entry.getValue(),
                            location + ", input '" + key + "'", true));
                } else {
                    // A set entry, already expanded and charged; its content is checked once,
                    // at the set, by finish().
                    expanded.put(key, entry.getValue());
                }
            }
            return expanded;
        }

        /**
         * Expand the schema references of an input, in place, and return it, or the expanded
         * schema copy that replaces it. Each inline declaration costs one unit of the expansion
         * budget, and each schema reference the size of the expanded schema it emits.
         *
         * @param topLevel whether the input is a tool or flow input, which also takes
         *                 {@code required} beside {@code schema:}
         */
        InputParameterSpec expandInput(InputParameterSpec param, String location,
                boolean topLevel) {
            if (param == null || overBudget) {
                return param;
            }
            checkJsonSchemaRef(param, location);
            if (param.getSchema() != null && !inputSchemas) {
                rejectInputSchema(param, location);
                return param;
            }
            if (param.getSchema() != null) {
                checkInputBesideSchema(param, location, topLevel);
                InputParameterSpec resolved = resolveSchema(param.getSchema(), location);
                if (resolved == null) {
                    return param;
                }
                applyUseSite(param, resolved);
                return resolved;
            }
            if (!withinBudget(1)) {
                return param;
            }
            if (param.getItems() != null) {
                param.setItems(expandInput(param.getItems(), location + ", items", false));
            }
            if (param.getValues() != null) {
                param.setValues(expandInput(param.getValues(), location + ", values", false));
            }
            List<InputParameterSpec> properties = param.getProperties();
            for (int i = 0; i < properties.size(); i++) {
                InputParameterSpec property = properties.get(i);
                properties.set(i, expandInput(property,
                        location + ", property '" + property.getName() + "'", false));
            }
            return param;
        }

        /**
         * Expand the schema references of the outputs of a unit. An orchestrated output takes
         * {@code schema:} alone; a mapped (call-mode) output takes it with {@code mappings} and
         * {@code mappingSets}, the mapping of each path of the schema (#1036, #1133). Mock
         * outputs, static values, take none.
         *
         * @param mapped whether the outputs are mapped (call-mode) outputs
         */
        List<OutputParameterSpec> expandOutputs(String location, boolean orchestrated,
                boolean mapped, List<OutputParameterSpec> outputs) {
            List<OutputParameterSpec> expanded = new ArrayList<>();
            if (outputs == null) {
                return expanded;
            }
            for (OutputParameterSpec output : outputs) {
                String where = output.getName() != null
                        ? location + ", output '" + output.getName() + "'"
                        : location + ", output";
                if (!mapped) {
                    // Rejected there, but resolved: an unknown name is reported and a known one
                    // is not also reported unused, as Polychro does
                    resolveListedMappingSets(output, where);
                }
                if (orchestrated) {
                    checkNoMappings(output, where);
                    expanded.add(expandOutput(output, where));
                } else if (mapped) {
                    expanded.add(expandMappedOutput(output, where, Position.TOP));
                } else {
                    if (referencesSchema(output) || hasMappings(output)) {
                        errors.add(where + ": 'schema:', 'mappings' and 'mappingSets' are not"
                                + " allowed in a mock output, which returns static values."
                                + " Declare the output inline.");
                        resolveListedSchemas(output, where);
                    }
                    checkJsonSchemaRefs(output, where);
                    expanded.add(output);
                }
            }
            return expanded;
        }

        /**
         * Report {@code schema:}, {@code mappings} or {@code mappingSets} anywhere in the outputs
         * of an MCP resource or of its call steps: definitions do not reach resources, so the
         * reference would never be expanded.
         */
        void rejectResourceSchemas(String key, McpServerResourceSpec resource) {
            String name = resource.getName() != null ? resource.getName() : key;
            List<OutputParameterSpec> all = new ArrayList<>(resource.getOutputParameters());
            for (OperationStepSpec step : NestedSteps.all(resource.getSteps())) {
                if (step instanceof OperationStepCallSpec call) {
                    all.addAll(call.getOutputParameters());
                }
            }
            for (OutputParameterSpec output : all) {
                markListedMappingSets(output);
            }
            for (OutputParameterSpec output : all) {
                if (referencesSchema(output) || hasMappings(output)) {
                    errors.add(owner + ", resource '" + name + "': 'schema:', 'mappings' and"
                            + " 'mappingSets' are not supported in an MCP resource output. Declare"
                            + " the output inline.");
                    return;
                }
            }
        }

        /**
         * Report {@code schema:}, {@code mappings} or {@code mappingSets} anywhere in the outputs
         * of the call steps of an MCP prompt (#1463): definitions do not reach prompts, so the
         * reference would never be expanded.
         */
        void rejectPromptSchemas(String key, McpServerPromptSpec prompt) {
            String name = prompt.getName() != null ? prompt.getName() : key;
            List<OutputParameterSpec> all = new ArrayList<>();
            for (OperationStepSpec step : NestedSteps.all(prompt.getSteps())) {
                if (step instanceof OperationStepCallSpec call) {
                    all.addAll(call.getOutputParameters());
                }
            }
            for (OutputParameterSpec output : all) {
                markListedMappingSets(output);
            }
            for (OutputParameterSpec output : all) {
                if (referencesSchema(output) || hasMappings(output)) {
                    errors.add(owner + ", prompt '" + name + "': 'schema:', 'mappings' and"
                            + " 'mappingSets' are not supported in the output of an MCP prompt"
                            + " step. Declare the output inline.");
                    return;
                }
            }
        }

        /**
         * Report {@code mappings} or {@code mappingSets} anywhere in an orchestrated output:
         * steps bind its values.
         */
        private void checkNoMappings(OutputParameterSpec param, String location) {
            if (param == null) {
                return;
            }
            if (!param.getMappings().isEmpty() && param.getSchema() == null) {
                errors.add(location + ": 'mappings' is only allowed beside 'schema:' in a mapped"
                        + " (call-mode) output. An orchestrated output is filled by the unit's"
                        + " step 'mappings'.");
            }
            if (!param.getMappingSets().isEmpty() && param.getSchema() == null) {
                errors.add(location + ": 'mappingSets' is only allowed beside 'schema:' in a"
                        + " mapped (call-mode) output. An orchestrated output is filled by the"
                        + " unit's step 'mappings'.");
            }
            checkNoMappings(param.getItems(), location + ", items");
            for (OutputParameterSpec property : param.getProperties()) {
                checkNoMappings(property, location + ", property '" + property.getName() + "'");
            }
        }

        /**
         * Where a mapped output sits, which decides how the runtime reads it
         * ({@code Resolver.resolveOutputMappings}).
         */
        enum Position {
            /** A unit's output: an object reads the response root, whatever its mapping. */
            TOP,
            /**
             * The items (or map values) of an array: each element is the root; items that are
             * objects with properties ignore their own mapping.
             */
            ITEMS,
            /** A property: its mapping selects the value, or its parent's root when absent. */
            PROPERTY,
            /**
             * Inside the items of an array that is itself items: the runtime passes those
             * elements through as they are, so nothing below is read.
             */
            UNREAD
        }

        /**
         * Expand the schema references of a mapped output, in place, and return it, or the
         * mapped output a reference binds. Each inline declaration costs one unit of the
         * expansion budget, and each reference the size of the schema it binds.
         *
         * @param position where the output sits
         */
        OutputParameterSpec expandMappedOutput(OutputParameterSpec param, String location,
                Position position) {
            if (param == null || overBudget) {
                return param;
            }
            checkJsonSchemaRef(param, location);
            if (param.getSchema() != null) {
                return bindSchema(param, location, position);
            }
            if (!param.getMappings().isEmpty()) {
                errors.add(location + ": 'mappings' binds a schema, so it needs 'schema:' beside"
                        + " it. Name the schema, or declare a 'mapping' on each leaf inline.");
            }
            if (!param.getMappingSets().isEmpty()) {
                errors.add(location + ": 'mappingSets' binds a schema, so it needs 'schema:'"
                        + " beside it. Name the schema, or declare a 'mapping' on each leaf"
                        + " inline.");
                resolveMappingSets(param.getMappingSets(), location);
            }
            if (!withinBudget(1)) {
                return param;
            }
            boolean unread = position == Position.UNREAD;
            if (param.getItems() != null) {
                // The items of an array that is itself items are passed through as they are
                boolean nested = position == Position.ITEMS && "array".equals(param.getType());
                param.setItems(expandMappedOutput(param.getItems(), location + ", items",
                        unread || nested ? Position.UNREAD : Position.ITEMS));
            }
            if (param.getValues() != null) {
                param.setValues(expandMappedOutput(param.getValues(), location + ", values",
                        unread ? Position.UNREAD : Position.ITEMS));
            }
            List<OutputParameterSpec> properties = param.getProperties();
            for (int i = 0; i < properties.size(); i++) {
                OutputParameterSpec property = properties.get(i);
                properties.set(i, expandMappedOutput(property,
                        location + ", property '" + property.getName() + "'",
                        unread ? Position.UNREAD : Position.PROPERTY));
            }
            return param;
        }

        /**
         * Bind a schema reference of a mapped output: build the inline mapped output the schema
         * gives, with each path's mapping from its merged {@code mappingSets} and
         * {@code mappings}, and report the paths left
         * unbound, the paths the schema does not have, the bindings the runtime never reads,
         * and the values that are not JSONPaths.
         */
        private OutputParameterSpec bindSchema(OutputParameterSpec use, String location,
                Position position) {
            checkMappedBesideSchema(use, location);
            // Rejected children are never bound, but the schemas and sets they name are
            // resolved, as Polychro reads them
            resolveListedSchemas(use.getItems(), location);
            resolveListedSchemas(use.getValues(), location);
            resolveListedMappingSets(use.getItems(), location);
            resolveListedMappingSets(use.getValues(), location);
            for (OutputParameterSpec property : use.getProperties()) {
                resolveListedSchemas(property, location);
                resolveListedMappingSets(property, location);
            }
            String name = use.getSchema();
            ListedSets sets = listedSets(use.getMappingSets(), location);
            if (position == Position.UNREAD) {
                if (lookupSchema(name, location) != null) {
                    markUsed(name);
                }
                errors.add(location + ": 'schema: " + name + "' sits in the items of a nested"
                        + " array, which the runtime passes through as they are: its bindings"
                        + " are never read. Remove it, or bind the outer items instead.");
                return use;
            }
            // Charged the schema it expands and the entries of the sets it lists, before the
            // sets are merged or anything is bound or reported: a set listed by many outputs is
            // multiplied by each use, so a use the budget refuses costs only the names it lists
            if (!resolvable(name, location)
                    || !withinBudget(size(name) + sets.entries())) {
                return use;
            }
            Mappings mappings = mergeMappings(sets, use);
            InputParameterSpec root = target(schemas.get(name));
            boolean object = "object".equals(root.getType());
            boolean withProperties = isObjectWithProperties(root);
            if (position == Position.TOP && object && !withProperties
                    && use.getMapping() == null) {
                errors.add(location + ": 'schema: " + name + "' is an object without properties,"
                        + " which as an output without a 'mapping' always returns an empty"
                        + " object. Set 'mapping' beside 'schema:' to select the object.");
                return use;
            }
            Binding binding = new Binding(mappings,
                    position == Position.ITEMS && "array".equals(root.getType()));
            OutputParameterSpec output = binding.bind(schemas.get(name), "", false);
            output.setName(use.getName());
            output.setSelect(use.getSelect());
            if (mappings.values().isEmpty() && !binding.unbound.isEmpty()
                    && !mappings.unresolved()) {
                errors.add(location + ": 'schema: " + name + "' in a mapped (call-mode) output"
                        + " needs 'mappings' or 'mappingSets', the mapping of each path of the"
                        + " schema.");
                return use;
            }
            if (use.getMapping() != null && object && withProperties
                    && position != Position.PROPERTY) {
                // The runtime reads an output object from the response root, and object items
                // from each element, whatever their mapping
                errors.add(location + ": 'mapping' beside 'schema: " + name + "' has no effect:"
                        + " " + (position == Position.TOP ? "an output object is read from the"
                        + " response root" : "object items are read from each element")
                        + ". Remove it, or move the object under a property.");
            } else {
                output.setMapping(use.getMapping());
            }
            // Unbound, an object with properties reads its parent's root and items each
            // element, as inline; anything else is read through its own mapping
            if (use.getMapping() == null && position != Position.ITEMS && !withProperties) {
                binding.unbound.add(0, "(the output itself: set 'mapping' beside 'schema:')");
            }
            binding.report(location, name);
            return output;
        }

        /**
         * Expand the steps-mode {@code mappings} entries of a unit that list
         * {@code mappingSets} (#1150), in place. Such an entry roots the merged sets' paths:
         * each leaf path becomes an entry whose {@code target} is the entry's target joined to
         * the path, and whose {@code value} is the entry's value followed by the relative
         * JSONPaths bound along the path, as a call-mode output reads them. A path with a
         * descendant bound in the sets is not emitted itself: the runtime sets each target
         * whole. An explicit entry of the unit for the same target, or for a target above or
         * below it, wins: the runtime sets each target whole, in list order.
         *
         * @param outputs      the unit's expanded outputs, against which a target that names one
         *                     of them is checked
         * @param orchestrated whether the unit has steps; step mappings serve no other unit, so
         *                     there the sets are only resolved, to report unknown names
         */
        void expandStepMappings(String location, List<StepOutputMappingSpec> mappings,
                List<OutputParameterSpec> outputs, boolean orchestrated) {
            if (mappings == null || mappings.isEmpty()) {
                return;
            }
            if (!orchestrated) {
                for (StepOutputMappingSpec mapping : mappings) {
                    resolveMappingSets(mapping.getMappingSets(),
                            location + ", mapping '" + mapping.getTarget() + "'");
                }
                return;
            }
            if (mappings.stream().allMatch(mapping -> mapping.getMappingSets().isEmpty())) {
                return; // nothing to expand: the explicit targets are left as they load on main
            }
            Set<String> explicit = new HashSet<>();
            boolean tooDeep = false;
            for (StepOutputMappingSpec mapping : mappings) {
                String target = mapping.getTarget();
                if (target != null && levels(target) > MAX_EXPANDED_DEPTH) {
                    // Its ancestors would cost the square of its depth
                    errors.add(location + ", mapping '" + Quoted.cut(target) + "': a target nests"
                            + " at most " + MAX_EXPANDED_DEPTH + " levels.");
                    tooDeep = true;
                } else if (mapping.getMappingSets().isEmpty() && target != null) {
                    explicit.add(target);
                }
            }
            if (tooDeep) {
                return;
            }
            Set<String> explicitAncestors = ancestors(explicit);
            List<StepOutputMappingSpec> expanded = new ArrayList<>();
            boolean changed = false;
            for (StepOutputMappingSpec mapping : mappings) {
                if (mapping.getMappingSets().isEmpty()) {
                    expanded.add(mapping);
                    continue;
                }
                changed = true;
                String where = location + ", mapping '"
                        + (mapping.getTarget() != null ? Quoted.cut(mapping.getTarget()) : null)
                        + "'";
                for (StepOutputMappingSpec entry : expandStepMapping(mapping, where, outputs)) {
                    if (!overlaps(explicit, explicitAncestors, entry.getTarget())) {
                        expanded.add(entry);
                    }
                }
            }
            if (changed) {
                mappings.clear();
                mappings.addAll(expanded);
            }
        }

        /** The entries one steps-mode mapping entry with {@code mappingSets} expands to. */
        private List<StepOutputMappingSpec> expandStepMapping(StepOutputMappingSpec mapping,
                String location, List<OutputParameterSpec> outputs) {
            ListedSets sets = listedSets(mapping.getMappingSets(), location);
            boolean unresolved = sets.unresolved();
            String root = mapping.getValue() != null ? mapping.getValue().trim() : null;
            if (unresolved || mapping.getTarget() == null || root == null
                    || !STEP_ROOT.matcher(root).lookingAt()) {
                if (!unresolved) {
                    errors.add(location + ": 'mappingSets' needs 'target' and a 'value' JSONPath"
                            + " ('$.<step>...'), the roots of the sets' paths.");
                }
                return List.of();
            }
            // Each entry the sets expand to copies the target and the value, so they are bounded
            // as a set's paths and values are
            if (isTooLong(mapping.getTarget()) || isTooLong(root)) {
                errors.add(location + ": beside 'mappingSets', 'target' and 'value' are at most "
                        + MAX_MAPPING_SET_TEXT + " characters each, as a mapping set's paths and"
                        + " values are: each entry the sets expand to copies them.");
                return List.of();
            }
            // Charged the entries of the sets it lists, as a mapped output is, before they are
            // merged or checked: a set listed by many entries is multiplied by each use, so an
            // entry past the budget costs only the names it lists. The entries emitted are at
            // most as many
            if (!withinBudget(sets.entries())) {
                return List.of();
            }
            Map<String, String> values = new LinkedHashMap<>();
            Map<String, String> origins = new HashMap<>();
            for (Map.Entry<String, Map<String, String>> set : sets.sets()) {
                for (Map.Entry<String, String> entry : set.getValue().entrySet()) {
                    values.put(entry.getKey(), entry.getValue());
                    origins.put(entry.getKey(), set.getKey());
                }
            }
            Quoted items = new Quoted();
            for (String path : values.keySet()) {
                if (path.contains("[]")) {
                    items.add(path, origins.get(path));
                }
            }
            if (!items.isEmpty()) {
                errors.add(location + ": " + items + " bind array items, which a steps-mode"
                        + " mapping cannot reach: it sets each target whole. Map the array whole,"
                        + " or bind its items in a call-mode output.");
                return List.of();
            }
            // The runtime reads "$.ships." as the whole step output: drop the dot, or the
            // composed paths would get two (a recursive descent)
            if (root.endsWith(".")) {
                root = root.substring(0, root.length() - 1);
            }
            Set<String> ancestors = ancestors(values.keySet());
            // An entry's value composes the values bound along its path, each up to
            // MAX_MAPPING_SET_TEXT characters, so it can be many times longer than any text of
            // the document: the use is also charged one declaration per MAX_MAPPING_SET_TEXT
            // characters of the targets and values it emits, before any is built
            if (!withinBudget(composedLength(mapping.getTarget(), root, values, ancestors)
                    / MAX_MAPPING_SET_TEXT)) {
                return List.of();
            }
            List<StepOutputMappingSpec> entries = new ArrayList<>();
            Quoted missing = new Quoted();
            OutputParameterSpec output = outputNamed(outputs, mapping.getTarget());
            for (String path : values.keySet()) {
                if (ancestors.contains(path)) {
                    continue; // only leaves are emitted
                }
                StringBuilder value = new StringBuilder(root);
                String[] segments = path.split("\\.");
                String prefix = "";
                for (String segment : segments) {
                    prefix = prefix.isEmpty() ? segment : prefix + "." + segment;
                    String relative = values.get(prefix);
                    if (relative != null) {
                        // Relative to the parent's value, as in a call-mode output
                        value.append(relativeSuffix(relative));
                    }
                }
                if (output != null && !hasPath(output, segments)) {
                    missing.add(path, origins.get(path));
                }
                entries.add(new StepOutputMappingSpec(mapping.getTarget() + "." + path,
                        value.toString()));
            }
            if (!missing.isEmpty()) {
                errors.add(location + ": output '" + output.getName() + "' has no path "
                        + missing + ".");
                return List.of();
            }
            return entries;
        }

        /**
         * The characters of the targets and values a steps-mode entry expands to, computed
         * without building them: for each leaf path, the entry's target, a dot and the path, and
         * the root followed by the relative JSONPaths bound along the path.
         *
         * @param target    the entry's target
         * @param root      the entry's value, without a trailing dot
         * @param values    the merged sets, path to relative JSONPath
         * @param ancestors the paths with a bound descendant, which are not emitted
         */
        static long composedLength(String target, String root, Map<String, String> values,
                Set<String> ancestors) {
            long total = 0;
            for (String path : values.keySet()) {
                if (ancestors.contains(path)) {
                    continue;
                }
                total += target.length() + 1L + path.length() + root.length();
                for (int dot = path.indexOf('.');; dot = path.indexOf('.', dot + 1)) {
                    String relative = values.get(dot < 0 ? path : path.substring(0, dot));
                    if (relative != null) {
                        total += relativeSuffix(relative).length();
                    }
                    if (dot < 0) {
                        break;
                    }
                }
            }
            return total;
        }

        /**
         * The part of a relative JSONPath that follows its root: nothing for {@code $} and
         * {@code $.}, which {@code Converter.jsonPathFind} reads as the root itself, and nothing
         * for a value that is not a JSONPath, which its mapping set reports where declared.
         */
        static String relativeSuffix(String jsonPath) {
            String trimmed = jsonPath.trim();
            if (!trimmed.startsWith("$") || "$".equals(trimmed) || "$.".equals(trimmed)) {
                return "";
            }
            return trimmed.substring(1);
        }

        /**
         * Whether a target equals, contains or sits inside one of the explicit targets, at a cost
         * proportional to the depth of the target, not to the number of explicit targets.
         *
         * @param explicit          the explicit targets of the unit
         * @param explicitAncestors the proper ancestors of the explicit targets
         * @param target            the target of an expanded entry
         */
        static boolean overlaps(Set<String> explicit, Set<String> explicitAncestors,
                String target) {
            // Equal to an explicit target, or one of its ancestors: an explicit target sits
            // inside it
            if (explicit.contains(target) || explicitAncestors.contains(target)) {
                return true;
            }
            // Inside an explicit target: one of its own ancestors is explicit
            for (int dot = target.indexOf('.'); dot >= 0; dot = target.indexOf('.', dot + 1)) {
                if (explicit.contains(target.substring(0, dot))) {
                    return true;
                }
            }
            return false;
        }

        /** The proper ancestors of the given paths: those with a bound descendant. */
        static Set<String> ancestors(Set<String> paths) {
            Set<String> ancestors = new HashSet<>();
            for (String path : paths) {
                for (int dot = path.indexOf('.'); dot >= 0; dot = path.indexOf('.', dot + 1)) {
                    ancestors.add(path.substring(0, dot));
                }
            }
            return ancestors;
        }

        /** The output a steps-mode target names, by the target's first segment, or null. */
        private static OutputParameterSpec outputNamed(List<OutputParameterSpec> outputs,
                String target) {
            if (outputs == null || target == null || target.contains(".")) {
                return null;
            }
            for (OutputParameterSpec output : outputs) {
                if (target.equals(output.getName())) {
                    return output;
                }
            }
            return null;
        }

        /**
         * Whether an orchestrated output declares a property path. An object without properties
         * takes any path, as the runtime sets it whole.
         */
        private static boolean hasPath(OutputParameterSpec output, String[] segments) {
            OutputParameterSpec current = output;
            for (String segment : segments) {
                if (current == null || !"object".equals(current.getType())) {
                    return false;
                }
                if (current.getProperties().isEmpty()) {
                    return true;
                }
                OutputParameterSpec next = null;
                for (OutputParameterSpec property : current.getProperties()) {
                    if (segment.equals(property.getName())) {
                        next = property;
                    }
                }
                current = next;
            }
            return current != null;
        }

        /**
         * The mappings that bind one schema reference: its mapping sets merged by path, in
         * order, then its own {@code mappings}, which win last (#1133).
         *
         * @param values     the merged mappings, by path
         * @param origins    the mapping set each merged path comes from; absent for the
         *                   reference's own {@code mappings}
         * @param unresolved whether a listed mapping set does not resolve, so the paths it would
         *                   bind are unknown
         */
        record Mappings(Map<String, String> values, Map<String, String> origins,
                boolean unresolved) {
        }

        /**
         * The mapping sets a schema reference lists, resolved but not merged.
         *
         * @param sets       the resolved sets, by name, in the listed order
         * @param unresolved whether a listed mapping set does not resolve
         * @param entries    the number of entries of the resolved sets, charged to the expansion
         *                   budget on every use before they are merged
         */
        record ListedSets(List<Map.Entry<String, Map<String, String>>> sets, boolean unresolved,
                long entries) {
        }

        /**
         * Resolve the mapping sets a schema reference or a steps-mode entry lists and count their
         * entries, at a cost
         * proportional to the names listed, not to the size of the sets.
         */
        ListedSets listedSets(List<String> names, String location) {
            List<Map.Entry<String, Map<String, String>>> sets = new ArrayList<>();
            boolean unresolved = false;
            long entries = 0;
            for (String name : names) {
                Map<String, String> set = resolveMappingSet(name, location);
                if (set == null) {
                    unresolved = true;
                    continue;
                }
                entries += set.size();
                sets.add(Map.entry(name, set));
            }
            return new ListedSets(sets, unresolved, entries);
        }

        /**
         * Merge the listed mapping sets of a schema reference, in order, then its own mappings.
         * Called once its use is charged, as the merge costs the entries of the sets.
         */
        static Mappings mergeMappings(ListedSets listed, OutputParameterSpec use) {
            Map<String, String> values = new LinkedHashMap<>();
            Map<String, String> origins = new HashMap<>();
            for (Map.Entry<String, Map<String, String>> set : listed.sets()) {
                for (Map.Entry<String, String> entry : set.getValue().entrySet()) {
                    values.put(entry.getKey(), entry.getValue());
                    origins.put(entry.getKey(), set.getKey());
                }
            }
            for (Map.Entry<String, String> entry : use.getMappings().entrySet()) {
                values.put(entry.getKey(), entry.getValue());
                origins.remove(entry.getKey());
            }
            return new Mappings(values, origins, listed.unresolved());
        }

        /**
         * Mark used the declared mapping sets an MCP resource output lists anywhere, where they
         * are rejected, without resolving them: Polychro has no reference to check there.
         */
        private void markListedMappingSets(OutputParameterSpec param) {
            if (param == null) {
                return;
            }
            for (String name : param.getMappingSets()) {
                if (mappingSets.containsKey(name)) {
                    usedMappingSets.add(name);
                }
            }
            markListedMappingSets(param.getItems());
            markListedMappingSets(param.getValues());
            for (OutputParameterSpec property : param.getProperties()) {
                markListedMappingSets(property);
            }
        }

        /**
         * Resolve the mapping sets an output lists anywhere, where they are rejected (a mock or
         * orchestrated output): an unknown name is reported, a known one is marked used.
         */
        private void resolveListedMappingSets(OutputParameterSpec param, String location) {
            if (param == null) {
                return;
            }
            resolveMappingSets(param.getMappingSets(), location);
            resolveListedMappingSets(param.getItems(), location);
            resolveListedMappingSets(param.getValues(), location);
            for (OutputParameterSpec property : param.getProperties()) {
                resolveListedMappingSets(property, location);
            }
        }

        /** Resolve, and mark used, each mapping set a reference lists. */
        private void resolveMappingSets(List<String> names, String location) {
            for (String name : names) {
                resolveMappingSet(name, location);
            }
        }

        /**
         * Resolve a mapping set name of this namespace, reporting an unknown name, the name of
         * another kind of definition, or a qualified name.
         */
        Map<String, String> resolveMappingSet(String name, String location) {
            if (!isBareName(name, location)) {
                return null;
            }
            Map<String, String> set = mappingSets.get(name);
            if (set == null) {
                if (schemas.containsKey(name)) {
                    errors.add(location + ": '" + name + "' is a schema, not a mapping set. Use"
                            + " it with 'schema: " + name + "'.");
                } else if (sets.containsKey(name)) {
                    errors.add(location + ": '" + name + "' is an input parameter set, not a"
                            + " mapping set. Use it with 'inputParameterSets: [" + name + "]' on"
                            + " the " + unitKind + ".");
                } else {
                    errors.add(location + ": unknown mapping set '" + name + "'. " + owner
                            + " declares " + names(mappingSets.keySet()) + ".");
                }
                return null;
            }
            usedMappingSets.add(name);
            // Reported where it is declared: expanding it would cost the square of its depth
            return deepMappingSets.contains(name) ? null : set;
        }

        /**
         * The binding of one schema reference: its {@code mappings}, which of them are used, and
         * what is wrong with them.
         */
        private final class Binding {

            private final Map<String, String> mappings;
            private final Map<String, String> origins;
            private final boolean unresolved;
            private final Set<String> used = new HashSet<>();
            private final List<String> paths = new ArrayList<>();
            private final List<String> unbound = new ArrayList<>();
            private final List<String> unaddressable = new ArrayList<>();
            private final List<String> ineffective = new ArrayList<>();
            private final boolean rootIsItems;

            /**
             * @param rootIsItems whether the bound schema is an array used as the items of
             *                    another array, whose own items the runtime never shapes
             */
            Binding(Mappings mappings, boolean rootIsItems) {
                this.mappings = mappings.values();
                this.origins = mappings.origins();
                this.unresolved = mappings.unresolved();
                this.rootIsItems = rootIsItems;
            }

            /**
             * The mapped output a declaration gives at a path of the schema: its type
             * ({@code integer} becomes {@code number}), the mapping bound to the path, its
             * properties and its items, of any type. Input-only keywords are not carried.
             *
             * @param unread whether the runtime never reads this node: the items of an array
             *               that is itself items, which it passes through as they are
             */
            OutputParameterSpec bind(InputParameterSpec declaration, String path,
                    boolean unread) {
                InputParameterSpec schema = target(declaration);
                OutputParameterSpec output = new OutputParameterSpec();
                output.setName(declaration.getName());
                String type = schema.getType();
                output.setType("integer".equals(type) ? "number" : type);
                boolean withProperties = isObjectWithProperties(schema);
                if (!path.isEmpty()) {
                    // A key bound to null (a mapping set value left empty) is still bound: its
                    // set's own error is the one that says what is wrong
                    String mapping = mappings.get(path);
                    boolean bound = mappings.containsKey(path);
                    if (bound) {
                        used.add(path);
                    }
                    if (unread) {
                        addIf(ineffective, path, bound);
                    } else if (bound && path.endsWith("[]") && withProperties) {
                        // Object items are read from each element, whatever their mapping
                        paths.add(path);
                        ineffective.add(path);
                    } else {
                        paths.add(path);
                        output.setMapping(mapping);
                        // Unbound, an object with properties reads its parent's root and
                        // items each element; anything else would always be null
                        addIf(unbound, path, !bound && !withProperties
                                && !path.endsWith("[]"));
                    }
                }
                if ("object".equals(type)) {
                    for (InputParameterSpec property : schema.getProperties()) {
                        String propertyName = property.getName();
                        if (propertyName.contains(".") || propertyName.contains("[")
                                || propertyName.contains("]")) {
                            // Below nested arrays nothing is read, so nothing needs a path
                            addIf(unaddressable, propertyName, !unread);
                            continue;
                        }
                        output.getProperties().add(bind(property,
                                path.isEmpty() ? propertyName : path + "." + propertyName,
                                unread));
                    }
                } else if ("array".equals(type) && schema.getItems() != null) {
                    boolean itemsUnread = unread || path.endsWith("[]")
                            || (path.isEmpty() && rootIsItems);
                    OutputParameterSpec itemsOutput = bind(schema.getItems(), path + "[]",
                            itemsUnread);
                    itemsOutput.setName(null);
                    output.setItems(itemsOutput);
                }
                return output;
            }

            void report(String location, String schema) {
                String prefix = location + ": 'schema: " + schema + "' ";
                if (!unaddressable.isEmpty()) {
                    errors.add(prefix + "has properties that a path cannot address, as their"
                            + " name contains '.', '[' or ']': " + Quoted.of(unaddressable)
                            + ". Declare the output inline.");
                }
                if (!unbound.isEmpty() && !unresolved) {
                    // A set that does not resolve is already reported: what it binds is unknown
                    errors.add(prefix + "leaves paths unbound: " + Quoted.of(unbound)
                            + ". Give each"
                            + " scalar, array and object without properties a mapping in"
                            + " 'mappings' or 'mappingSets'.");
                }
                if (!ineffective.isEmpty()) {
                    Quoted named = new Quoted();
                    for (String path : ineffective) {
                        named.add(path, origins.get(path));
                    }
                    errors.add(prefix + "binds " + named + ", which the runtime never reads:"
                            + " object items are read from each element, and the items of nested"
                            + " arrays are passed through as they are. Remove them, or bind this"
                            + " schema with other mappings.");
                }
                // The text quoted from a mapping set is bounded as it is built: a path may be
                // 50,000 characters long and a set may be listed by thousands of outputs
                Quoted unknown = new Quoted();
                Quoted notPaths = new Quoted();
                for (Map.Entry<String, String> entry : mappings.entrySet()) {
                    String set = origins.get(entry.getKey());
                    if (!used.contains(entry.getKey())) {
                        unknown.add(entry.getKey(), set);
                    } else if (set == null && !entry.getValue().trim().startsWith("$")) {
                        // A set's values are checked once, where it is declared
                        notPaths.add(entry.getKey(), null);
                    }
                }
                if (!unknown.isEmpty()) {
                    errors.add(prefix + "has no path " + unknown + ". Its paths are "
                            + (paths.isEmpty() ? "none" : Quoted.joined(paths)) + ".");
                }
                if (!notPaths.isEmpty()) {
                    errors.add(prefix + "binds " + notPaths + " to a value that is not a"
                            + " JSONPath (starting with '$'). A static 'value' is declared"
                            + " inline.");
                }
            }
        }

        OutputParameterSpec expandOutput(OutputParameterSpec param, String location) {
            if (param == null || overBudget) {
                return param;
            }
            checkJsonSchemaRef(param, location);
            if (param.getSchema() != null) {
                checkOutputBesideSchema(param, location);
                resolveRejectedChildren(param, location);
                OutputParameterSpec output = resolveOutputSchema(param.getSchema(), location);
                if (output == null) {
                    return param;
                }
                output.setName(param.getName());
                return output;
            }
            if (!withinBudget(1)) {
                return param;
            }
            // An orchestrated output declares no values: the schemas named there are only
            // resolved, as Polychro reads them
            resolveListedSchemas(param.getValues(), location + ", values");
            if (param.getItems() != null) {
                OutputParameterSpec items = param.getItems();
                param.setItems(items.getSchema() != null
                        ? expandItemsReference(items, location + ", items")
                        : expandOutput(items, location + ", items"));
            }
            List<OutputParameterSpec> properties = param.getProperties();
            for (int i = 0; i < properties.size(); i++) {
                OutputParameterSpec property = properties.get(i);
                properties.set(i, expandOutput(property,
                        location + ", property '" + property.getName() + "'"));
            }
            return param;
        }

        /**
         * Expand {@code items: { schema: name }} of an orchestrated array output. It gives what
         * a whole-array schema gives its items: only an object with properties, the only items
         * an orchestrated output declares. Other schemas give no items, at no cost to the
         * budget; their content is still checked.
         */
        private OutputParameterSpec expandItemsReference(OutputParameterSpec items,
                String location) {
            if (overBudget) {
                return items;
            }
            checkJsonSchemaRef(items, location);
            checkOutputBesideSchema(items, location);
            resolveRejectedChildren(items, location);
            String name = items.getSchema();
            if (!resolvable(name, location)) {
                return items;
            }
            if (!isObjectWithProperties(target(schemas.get(name)))) {
                return null;
            }
            if (!withinBudget(outputSize(name))) {
                return items;
            }
            OutputParameterSpec output = outputOf(schemas.get(name));
            output.setName(items.getName());
            return output;
        }

        /**
         * Resolve a set name of this namespace, reporting an unknown name, a schema name or a
         * qualified name.
         */
        Map<String, InputParameterSpec> resolveSet(String name, String location) {
            if (!isBareName(name, location)) {
                return null;
            }
            Map<String, InputParameterSpec> set = sets.get(name);
            if (set == null) {
                if (schemas.containsKey(name)) {
                    errors.add(location + ": '" + name + "' is a schema, not an input parameter"
                            + " set. Use it with 'schema: " + name + "' on an input.");
                } else {
                    errors.add(location + ": unknown input parameter set '" + name + "'. "
                            + owner + " declares " + names(sets.keySet()) + ".");
                }
                return null;
            }
            if (usedSets.add(name)) {
                // Its entries are expanded without resolveSchema: mark their schemas used here.
                Set<String> references = new LinkedHashSet<>();
                for (InputParameterSpec param : set.values()) {
                    collectReferences(param, references);
                }
                for (String reference : references) {
                    if (schemas.containsKey(reference)) {
                        markUsed(reference);
                    }
                }
            }
            return set;
        }

        /**
         * Resolve a schema name used by a unit into a fresh, fully expanded copy of the schema.
         * The schema's content is checked once, whatever the number of its uses, and the use
         * costs the size of the copy it emits.
         *
         * @return the copy, or {@code null} when the name cannot be resolved or the copy would
         *         exceed the expansion budget
         */
        InputParameterSpec resolveSchema(String name, String location) {
            if (!resolvable(name, location) || !withinBudget(size(name))) {
                return null;
            }
            return instantiate(name);
        }

        /**
         * Resolve a schema name used by an orchestrated output into the output shape it gives.
         * The use costs the declarations of that shape only: the branches an output does not
         * declare (input-only keywords, items that are not objects with properties) are neither
         * charged nor materialized. The schema's content is still checked in full.
         *
         * @return the output, or {@code null} when the name cannot be resolved or the output
         *         would exceed the expansion budget
         */
        OutputParameterSpec resolveOutputSchema(String name, String location) {
            if (!resolvable(name, location) || !withinBudget(outputSize(name))) {
                return null;
            }
            return outputOf(schemas.get(name));
        }

        /**
         * Look a schema up, mark it used, check its content once, and tell whether its
         * expansion terminates (no cycle, within the depth bound).
         */
        private boolean resolvable(String name, String location) {
            if (lookupSchema(name, location) == null) {
                return false;
            }
            markUsed(name);
            checkSchema(name);
            return !cyclic.contains(name) && !tooDeep.contains(name);
        }

        /**
         * Look a schema name up, reporting a qualified name, an unknown name or a set name.
         */
        private InputParameterSpec lookupSchema(String name, String location) {
            if (!isBareName(name, location)) {
                return null;
            }
            InputParameterSpec schema = schemas.get(name);
            if (schema == null) {
                if (sets.containsKey(name)) {
                    errors.add(location + ": '" + name + "' is an input parameter set, not a"
                            + " schema. Use it with 'inputParameterSets: [" + name + "]' on the "
                            + unitKind + ".");
                } else {
                    errors.add(location + ": unknown schema '" + name + "'. " + owner
                            + " declares " + names(schemas.keySet()) + ".");
                }
            }
            return schema;
        }

        /**
         * Resolve the schemas an output names anywhere, where they are not expanded (a mock
         * output, or the children rejected beside {@code schema:}): an unknown name is reported
         * and a known one is marked used, as Polychro's references and unused checks read them.
         */
        private void resolveListedSchemas(OutputParameterSpec param, String location) {
            if (param == null) {
                return;
            }
            if (param.getSchema() != null && lookupSchema(param.getSchema(), location) != null) {
                markUsed(param.getSchema());
            }
            resolveListedSchemas(param.getItems(), location);
            resolveListedSchemas(param.getValues(), location);
            for (OutputParameterSpec property : param.getProperties()) {
                resolveListedSchemas(property, location);
            }
        }

        /**
         * Resolve the schemas named in the children an orchestrated output declares beside
         * {@code schema:} ({@code items}, {@code values}, {@code properties}), which are rejected
         * and never expanded, as Polychro reads them.
         */
        private void resolveRejectedChildren(OutputParameterSpec use, String location) {
            resolveListedSchemas(use.getItems(), location);
            resolveListedSchemas(use.getValues(), location);
            for (OutputParameterSpec property : use.getProperties()) {
                resolveListedSchemas(property, location);
            }
        }

        /** Mark a schema used, with every schema it references, directly or not. */
        private void markUsed(String name) {
            List<String> pending = new ArrayList<>(List.of(name));
            while (!pending.isEmpty()) {
                String next = pending.remove(pending.size() - 1);
                if (schemas.containsKey(next) && usedSchemas.add(next)) {
                    Set<String> references = new LinkedHashSet<>();
                    collectReferences(schemas.get(next), references);
                    pending.addAll(references);
                }
            }
        }

        /**
         * Check the content of a schema, once, where it is declared, then of the schemas it
         * references, iteratively: a long chain of schemas never deepens the stack.
         */
        void checkSchema(String name) {
            List<String> pending = new ArrayList<>(List.of(name));
            while (!pending.isEmpty()) {
                String next = pending.remove(0);
                if (schemas.containsKey(next) && checkedSchemas.add(next)) {
                    checkContent(schemas.get(next), owner + ", schema '" + next + "'", false,
                            pending);
                }
            }
        }

        /**
         * Check a declaration as written, without expanding it: its {@code $ref}, the keys
         * beside its {@code schema:}, and the schema it references (checked where declared).
         */
        private void checkContent(InputParameterSpec param, String location, boolean topLevel) {
            List<String> referenced = new ArrayList<>();
            checkContent(param, location, topLevel, referenced);
            for (String name : referenced) {
                checkSchema(name);
            }
        }

        /**
         * @param referenced collects the schemas the declaration references, to be checked
         *                   by the caller
         */
        private void checkContent(InputParameterSpec param, String location, boolean topLevel,
                List<String> referenced) {
            if (param == null) {
                return;
            }
            checkJsonSchemaRef(param, location);
            if (param.getSchema() != null && !inputSchemas && topLevel) {
                rejectInputSchema(param, location);
                return;
            }
            if (param.getSchema() != null) {
                checkInputBesideSchema(param, location, topLevel);
                if (lookupSchema(param.getSchema(), location) != null) {
                    referenced.add(param.getSchema());
                }
                return;
            }
            checkContent(param.getItems(), location + ", items", false, referenced);
            checkContent(param.getValues(), location + ", values", false, referenced);
            for (InputParameterSpec property : param.getProperties()) {
                checkContent(property, location + ", property '" + property.getName() + "'",
                        false, referenced);
            }
        }

        /** Whether a reference resolves to a schema whose expansion terminates. */
        private boolean expandable(String name) {
            return name != null && BARE_NAME.matcher(name).matches()
                    && schemas.containsKey(name) && !cyclic.contains(name)
                    && !tooDeep.contains(name);
        }

        /**
         * Number of parameter declarations a set entry emits once expanded, computed once per
         * entry, whatever the number of units that use its set, without materializing it.
         */
        private long entrySize(InputParameterSpec param) {
            return entrySizes.computeIfAbsent(param, this::sizeOf);
        }

        /**
         * Number of parameter declarations the expanded schema emits, computed from the
         * declarations without materializing them, and capped just past the budget.
         */
        long size(String name) {
            Long known = sizes.get(name);
            if (known == null) {
                known = sizeOf(schemas.get(name));
                sizes.put(name, known);
            }
            return known;
        }

        private long sizeOf(InputParameterSpec param) {
            if (param == null) {
                return 0;
            }
            if (param.getSchema() != null) {
                return expandable(param.getSchema()) ? size(param.getSchema()) : 1;
            }
            long total = 1 + sizeOf(param.getItems()) + sizeOf(param.getValues());
            for (InputParameterSpec property : param.getProperties()) {
                total = Math.min(total + sizeOf(property), MAX_EXPANDED_NODES + 1L);
            }
            return Math.min(total, MAX_EXPANDED_NODES + 1L);
        }

        /**
         * Number of declarations of the orchestrated output a schema gives, computed from the
         * declarations without materializing them, and capped just past the budget.
         */
        long outputSize(String name) {
            Long known = outputSizes.get(name);
            if (known == null) {
                known = outputSizeOf(schemas.get(name));
                outputSizes.put(name, known);
            }
            return known;
        }

        private long outputSizeOf(InputParameterSpec param) {
            if (param == null) {
                return 0;
            }
            if (param.getSchema() != null) {
                return expandable(param.getSchema()) ? outputSize(param.getSchema()) : 1;
            }
            long total = 1;
            if ("object".equals(param.getType())) {
                for (InputParameterSpec property : param.getProperties()) {
                    total = Math.min(total + outputSizeOf(property), MAX_EXPANDED_NODES + 1L);
                }
            } else if ("array".equals(param.getType())
                    && isObjectWithProperties(target(param.getItems()))) {
                total = Math.min(total + outputSizeOf(param.getItems()),
                        MAX_EXPANDED_NODES + 1L);
            }
            return total;
        }

        /**
         * The orchestrated output a declaration gives once expanded: its type ({@code integer}
         * becomes {@code number}, as orchestrated outputs have no integer), its properties, and
         * its items when they are objects with properties (the only items an orchestrated
         * output declares). Built directly from the declarations, following schema references.
         */
        OutputParameterSpec outputOf(InputParameterSpec declaration) {
            InputParameterSpec schema = target(declaration);
            OutputParameterSpec output = new OutputParameterSpec();
            output.setName(declaration.getName());
            String type = schema.getType();
            output.setType("integer".equals(type) ? "number" : type);
            if ("object".equals(type)) {
                for (InputParameterSpec property : schema.getProperties()) {
                    output.getProperties().add(outputOf(property));
                }
            } else if ("array".equals(type)) {
                InputParameterSpec items = schema.getItems();
                if (isObjectWithProperties(target(items))) {
                    OutputParameterSpec itemsOutput = outputOf(items);
                    itemsOutput.setName(null);
                    output.setItems(itemsOutput);
                }
            }
            return output;
        }

        /**
         * The declaration a reference stands for, following references that expand; a
         * declaration that is not a reference, or whose reference does not expand, stands for
         * itself.
         */
        private InputParameterSpec target(InputParameterSpec declaration) {
            InputParameterSpec current = declaration;
            while (current != null && current.getSchema() != null
                    && expandable(current.getSchema())) {
                current = schemas.get(current.getSchema());
            }
            return current;
        }

        /** A fresh, fully expanded copy of a schema whose content was checked. */
        private InputParameterSpec instantiate(String name) {
            return instantiateNode(schemas.get(name));
        }

        private InputParameterSpec instantiateNode(InputParameterSpec source) {
            if (source == null) {
                return null;
            }
            if (source.getSchema() != null) {
                if (!expandable(source.getSchema())) {
                    return source.copy();
                }
                InputParameterSpec resolved = instantiate(source.getSchema());
                applyUseSite(source, resolved);
                return resolved;
            }
            InputParameterSpec node = source.copyNode();
            node.setItems(instantiateNode(source.getItems()));
            node.setValues(instantiateNode(source.getValues()));
            for (InputParameterSpec property : source.getProperties()) {
                node.getProperties().add(instantiateNode(property));
            }
            return node;
        }

        /**
         * Give an expanded schema the name, {@code required}, description and {@code default} of
         * its use.
         */
        private static void applyUseSite(InputParameterSpec use, InputParameterSpec resolved) {
            resolved.setName(use.getName());
            resolved.setDeclaredRequired(use.getDeclaredRequired());
            if (use.getDescription() != null) {
                resolved.setDescription(use.getDescription());
            }
            if (use.getDefaultValue() != null) {
                resolved.setDefaultValue(use.getDefaultValue().deepCopy());
            }
        }

        private String setLocation(String set, String input) {
            return owner + ", input parameter set '" + set + "', input '" + input + "'";
        }

        private boolean isBareName(String name, String location) {
            if (name != null && BARE_NAME.matcher(name).matches()) {
                return true;
            }
            errors.add(location + ": '" + name + "' is not the bare name of a definition."
                    + " Definitions are local to their adapter or aggregate and referenced"
                    + " by name: qualified names ('a.b') and '$ref' pointers are not supported.");
            return false;
        }

        private void checkJsonSchemaRef(StructureSpec<?> param, String location) {
            if (param.getJsonSchemaRef() != null) {
                errors.add(location + ": '$ref' is not supported. Reference a schema of the"
                        + " definitions by its bare name, with 'schema: name'.");
            }
        }

        private void checkJsonSchemaRefs(StructureSpec<?> param, String location) {
            if (param == null) {
                return;
            }
            checkJsonSchemaRef(param, location);
            checkJsonSchemaRefs(param.getItems(), location + ", items");
            checkJsonSchemaRefs(param.getValues(), location + ", values");
            for (StructureSpec<?> property : param.getProperties()) {
                checkJsonSchemaRefs(property, location + ", property '" + property.getName()
                        + "'");
            }
        }

        /**
         * Charge declarations to the expansion budget of the namespace.
         *
         * @param declarations the number of parameter declarations about to be emitted
         * @return whether they fit; past the budget, the error is reported once
         */
        private boolean withinBudget(long declarations) {
            if (!overBudget && expandedNodes + declarations <= MAX_EXPANDED_NODES) {
                expandedNodes += declarations;
                return true;
            }
            if (!overBudget) {
                overBudget = true;
                errors.add(owner + ": its definitions expand to more than "
                        + MAX_EXPANDED_NODES + " parameter declarations. Expansion is bounded,"
                        + " so that a document cannot multiply itself without limit.");
            }
            return false;
        }

        private void checkInputBesideSchema(InputParameterSpec param, String location,
                boolean topLevel) {
            List<String> extra = new ArrayList<>();
            addIf(extra, "type", param.getType() != null);
            addIf(extra, "in", param.getIn() != null);
            addIf(extra, "template", param.getTemplate() != null);
            addIf(extra, "const", param.getConstant() != null);
            addIf(extra, "value", param.getValue() != null);
            addIf(extra, "wireName", param.getWireName() != null);
            addIf(extra, "style", param.getStyle() != null);
            addIf(extra, "explode", param.getExplode() != null);
            addIf(extra, "selector", param.getSelector() != null);
            addIf(extra, "items", param.getItems() != null);
            addIf(extra, "values", param.getValues() != null);
            addIf(extra, "properties", !param.getProperties().isEmpty());
            // A nested input takes no required flag either, true or false: only a top-level
            // input is required or not, and the flag would not reach the advertised schema
            addIf(extra, topLevel ? "requiredProperties" : "required",
                    !param.getRequired().isEmpty()
                            || (!topLevel && param.getDeclaredRequired() != null));
            // Like required, a default belongs to a top-level input only (#979)
            addIf(extra, "default", !topLevel && param.getDefaultValue() != null);
            addIf(extra, "enum", !param.getEnumeration().isEmpty());
            addIf(extra, "examples", !param.getExamples().isEmpty());
            addIf(extra, "format", param.getFormat() != null);
            addIf(extra, "minimum", param.getMinimum() != null);
            addIf(extra, "maximum", param.getMaximum() != null);
            addIf(extra, "additionalProperties", param.getAdditionalProperties() != null);
            addIf(extra, "accept", !param.getAccept().isEmpty());
            addIf(extra, "maxSize", param.getMaxSize() != null);
            addIf(extra, "maxLength", param.getMaxLength() != null);
            addIf(extra, "precision", param.getPrecision() != null);
            addIf(extra, "scale", param.getScale() != null);
            addIf(extra, "contentEncoding", param.getContentEncoding() != null);
            addIf(extra, "contentCompression", param.getContentCompression() != null);
            addIf(extra, "contentMediaType", param.getContentMediaType() != null);
            if (!extra.isEmpty()) {
                errors.add(location + ": 'schema: " + param.getSchema() + "' takes no other key"
                        + " than 'description'" + (topLevel ? ", 'required' and 'default'" : "")
                        + ", found " + extra + ". Change the schema, or declare the input"
                        + " inline.");
            }
        }

        /**
         * Report {@code schema:} on an input of a namespace whose inputs are flat (a REST
         * adapter). A schema it names is still marked used, so it is not also reported unused.
         */
        private void rejectInputSchema(InputParameterSpec param, String location) {
            if (schemas.containsKey(param.getSchema())) {
                markUsed(param.getSchema());
            }
            errors.add(location + ": 'schema:' is not supported on a REST input, which is flat"
                    + " ('in', 'type', 'pattern'). Declare the input inline: a REST adapter uses"
                    + " its schemas in outputs.");
        }

        private void checkOutputBesideSchema(OutputParameterSpec param, String location) {
            List<String> extra = new ArrayList<>();
            addIf(extra, "type", param.getType() != null);
            addIf(extra, "description", param.getDescription() != null);
            addIf(extra, "mapping", param.getMapping() != null);
            addIf(extra, "value", param.getValue() != null);
            addIf(extra, "items", param.getItems() != null);
            addIf(extra, "values", param.getValues() != null);
            addIf(extra, "properties", !param.getProperties().isEmpty());
            addIf(extra, "const", param.getConstant() != null);
            addIf(extra, "selector", param.getSelector() != null);
            addIf(extra, "required", !param.getRequired().isEmpty());
            addIf(extra, "enum", !param.getEnumeration().isEmpty());
            addIf(extra, "maxLength", param.getMaxLength() != null);
            addIf(extra, "precision", param.getPrecision() != null);
            addIf(extra, "scale", param.getScale() != null);
            addIf(extra, "contentEncoding", param.getContentEncoding() != null);
            addIf(extra, "contentCompression", param.getContentCompression() != null);
            addIf(extra, "contentMediaType", param.getContentMediaType() != null);
            // The keys as declared, including one the deserializer does not model (`format`)
            // or whose value it ignores (an `enum` that is not a list)
            for (String key : param.getSchemaSiblings().keySet()) {
                addIf(extra, key, !extra.contains(key));
            }
            if (!extra.isEmpty()) {
                errors.add(location + ": 'schema: " + param.getSchema() + "' takes no other key"
                        + " in an output, found " + extra + ".");
            }
        }

        /**
         * Report the keys beside {@code schema:} in a mapped output other than {@code mappings}
         * and {@code mappingSets} (its binding), {@code mapping} (where the whole value is
         * read) and {@code select} (which match of that mapping is the value).
         */
        private void checkMappedBesideSchema(OutputParameterSpec param, String location) {
            List<String> extra = new ArrayList<>();
            for (String key : param.getSchemaSiblings().keySet()) {
                addIf(extra, key, !"mappings".equals(key) && !"mappingSets".equals(key)
                        && !"mapping".equals(key) && !"select".equals(key));
            }
            // Keys set on the model rather than declared (a copy built in code)
            addIf(extra, "type", param.getType() != null && !extra.contains("type"));
            addIf(extra, "items", param.getItems() != null && !extra.contains("items"));
            addIf(extra, "properties", !param.getProperties().isEmpty()
                    && !extra.contains("properties"));
            if (!extra.isEmpty()) {
                errors.add(location + ": 'schema: " + param.getSchema() + "' takes only"
                        + " 'mappings', 'mappingSets', 'mapping' and 'select' in a mapped output,"
                        + " found " + extra + ".");
            }
        }

        private static void addIf(List<String> keys, String key, boolean present) {
            if (present) {
                keys.add(key);
            }
        }

        /**
         * Find the schemas that reference each other in a cycle, report each cycle once, and
         * remember its members so that expansion never follows it. Then bound the depth of every
         * other schema ({@link #MAX_EXPANDED_DEPTH}). Both walks are iterative, so a long chain
         * of schemas does not overflow the stack.
         */
        private void findCycles() {
            Map<String, Integer> state = new LinkedHashMap<>();
            List<String> finished = new ArrayList<>();
            for (String name : schemas.keySet()) {
                visit(name, state, finished);
            }
            boundDepth(finished);
        }

        /** Depth-first walk from a schema, recording schemas in the order they finish. */
        private void visit(String root, Map<String, Integer> state, List<String> finished) {
            if (state.containsKey(root)) {
                return;
            }
            List<String> path = new ArrayList<>();
            List<Iterator<String>> pending = new ArrayList<>();
            state.put(root, 1);
            path.add(root);
            pending.add(references(root).iterator());
            while (!pending.isEmpty()) {
                Iterator<String> next = pending.get(pending.size() - 1);
                if (!next.hasNext()) {
                    String done = path.remove(path.size() - 1);
                    pending.remove(pending.size() - 1);
                    state.put(done, 2);
                    finished.add(done);
                    continue;
                }
                String reference = next.next();
                Integer current = state.get(reference);
                if (current == null) {
                    state.put(reference, 1);
                    path.add(reference);
                    pending.add(references(reference).iterator());
                } else if (current == 1) {
                    List<String> cycle = new ArrayList<>(path.subList(path.indexOf(reference),
                            path.size()));
                    cyclic.addAll(cycle);
                    cycle.add(reference);
                    errors.add(owner + ": schemas reference each other in a cycle: "
                            + String.join(" -> ", cycle) + ".");
                }
            }
        }

        /** The schemas of this namespace that a schema references. */
        private Set<String> references(String name) {
            Set<String> references = new LinkedHashSet<>();
            collectReferences(schemas.get(name), references);
            references.retainAll(schemas.keySet());
            return references;
        }

        /**
         * Compute the expanded depth of every schema, in the order they finished (a schema after
         * the ones it references), and report the deepest schema of a chain past the bound
         * once. The schemas that reference it are excluded too, without another error.
         */
        private void boundDepth(List<String> finished) {
            Map<String, Integer> depths = new HashMap<>();
            for (String name : finished) {
                if (cyclic.contains(name)) {
                    continue;
                }
                boolean inheritsTooDeep = false;
                for (String reference : references(name)) {
                    inheritsTooDeep |= tooDeep.contains(reference);
                }
                if (inheritsTooDeep) {
                    tooDeep.add(name);
                    continue;
                }
                int depth = depthOf(schemas.get(name), depths);
                depths.put(name, depth);
                if (depth > MAX_EXPANDED_DEPTH) {
                    tooDeep.add(name);
                    errors.add(owner + ", schema '" + name + "': it expands to more than "
                            + MAX_EXPANDED_DEPTH + " nested levels, through the schemas it"
                            + " uses. Expansion is bounded, so that a long chain of schemas"
                            + " cannot exhaust the stack.");
                }
            }
        }

        /** Nesting depth of a declaration; a reference counts one level plus its schema's depth. */
        private int depthOf(InputParameterSpec param, Map<String, Integer> depths) {
            if (param == null) {
                return 0;
            }
            if (param.getSchema() != null) {
                return 1 + depths.getOrDefault(param.getSchema(), 0);
            }
            int deepest = Math.max(depthOf(param.getItems(), depths),
                    depthOf(param.getValues(), depths));
            for (InputParameterSpec property : param.getProperties()) {
                deepest = Math.max(deepest, depthOf(property, depths));
            }
            return 1 + deepest;
        }

        private static void collectReferences(InputParameterSpec param, Set<String> references) {
            if (param == null) {
                return;
            }
            if (param.getSchema() != null) {
                references.add(param.getSchema());
            }
            collectReferences(param.getItems(), references);
            collectReferences(param.getValues(), references);
            for (InputParameterSpec property : param.getProperties()) {
                collectReferences(property, references);
            }
        }

        private static String names(Set<String> names) {
            return names.isEmpty() ? "none" : Quoted.joined(names);
        }
    }

    /** Whether an input, or one of its nested declarations, uses {@code schema:}. */
    static boolean referencesSchema(InputParameterSpec param) {
        if (param == null) {
            return false;
        }
        if (param.getSchema() != null) {
            return true;
        }
        if (referencesSchema(param.getItems()) || referencesSchema(param.getValues())) {
            return true;
        }
        for (InputParameterSpec property : param.getProperties()) {
            if (referencesSchema(property)) {
                return true;
            }
        }
        return false;
    }

    /** Whether an output, or one of its nested declarations, uses {@code schema:}. */
    static boolean referencesSchema(OutputParameterSpec param) {
        if (param == null) {
            return false;
        }
        if (param.getSchema() != null) {
            return true;
        }
        if (referencesSchema(param.getItems()) || referencesSchema(param.getValues())) {
            return true;
        }
        for (OutputParameterSpec property : param.getProperties()) {
            if (referencesSchema(property)) {
                return true;
            }
        }
        return false;
    }


    /**
     * Whether an output, or one of its nested declarations, declares {@code mappings} or
     * {@code mappingSets}.
     */
    static boolean hasMappings(OutputParameterSpec param) {
        if (param == null) {
            return false;
        }
        if (!param.getMappings().isEmpty() || !param.getMappingSets().isEmpty()
                || hasMappings(param.getItems())
                || hasMappings(param.getValues())) {
            return true;
        }
        for (OutputParameterSpec property : param.getProperties()) {
            if (hasMappings(property)) {
                return true;
            }
        }
        return false;
    }

    /** Whether an input, or one of its nested declarations, carries a JSON Schema {@code $ref}. */
    static boolean hasJsonSchemaRef(InputParameterSpec param) {
        if (param == null) {
            return false;
        }
        if (param.getJsonSchemaRef() != null || hasJsonSchemaRef(param.getItems())
                || hasJsonSchemaRef(param.getValues())) {
            return true;
        }
        for (InputParameterSpec property : param.getProperties()) {
            if (hasJsonSchemaRef(property)) {
                return true;
            }
        }
        return false;
    }

    /** Whether a declaration is an object with properties: the only orchestrated items. */
    static boolean isObjectWithProperties(StructureSpec<?> param) {
        return param != null && "object".equals(param.getType())
                && !param.getProperties().isEmpty();
    }
}
