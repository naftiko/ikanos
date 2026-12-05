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
package io.ikanos.engine.aggregates;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.logging.Level;
import org.restlet.Context;
import io.ikanos.spec.aggregates.AggregateFlowSpec;
import io.ikanos.spec.aggregates.AggregateSpec;
import io.ikanos.spec.CapabilitySpec;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.aggregates.SemanticsSpec;
import io.ikanos.spec.exposes.mcp.McpServerResourceSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;
import io.ikanos.spec.exposes.mcp.McpToolHintsSpec;
import io.ikanos.spec.exposes.rest.RestServerOperationSpec;
import io.ikanos.spec.exposes.rest.RestServerResourceSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;
import io.ikanos.spec.exposes.ServerSpec;

/**
 * Validates aggregate flow references ({@code ref}) in adapter units (MCP tools and resources,
 * REST operations) and derives MCP-specific metadata. Runs at capability load time, before server
 * startup.
 *
 * <p>
 * Validation ensures all refs point to known aggregate flows. For MCP tools, semantics are
 * automatically derived into hints (with field-level override). Adapter-specific metadata
 * (name, description) is inherited when not explicitly set on the adapter unit.
 *
 * <p>
 * Execution fields ({@code call}, {@code steps}, {@code with}, {@code inputParameters},
 * {@code outputParameters}, {@code mappings}) are <b>not</b> copied — at runtime, adapters
 * delegate to {@link AggregateFlow} instances held by the {@link io.ikanos.Capability}. A unit
 * that uses {@code ref} must not declare its own {@code call}, {@code steps} or
 * {@code mappings}, since the flow runs instead of them. A unit that declares no inputs accepts
 * its flow's, which the adapter reads from the flow when it is built
 * ({@link io.ikanos.spec.aggregates.RefInputs}).
 */
public class AggregateRefResolver {

    /**
     * Validate all {@code ref} fields across adapter units in the given spec and derive
     * adapter-specific metadata.
     *
     * @param spec The root Naftiko spec to resolve
     * @throws IllegalArgumentException if a ref target is unknown
     */
    public void resolve(IkanosSpec spec) {
        CapabilitySpec capability = spec.getCapability();
        if (capability == null || capability.getAggregates().isEmpty()) {
            return;
        }

        // Build lookup map: "namespace.flowName" → AggregateFlowSpec
        Map<String, AggregateFlowSpec> flowMap = buildFlowMap(capability);

        // Validate refs and derive metadata in all adapter units
        for (ServerSpec serverSpec : capability.getExposes()) {
            if (serverSpec instanceof McpServerSpec mcpSpec) {
                for (McpServerToolSpec tool : mcpSpec.getTools().values()) {
                    if (tool.getRef() != null) {
                        resolveMcpToolRef(tool, flowMap);
                    }
                }
                for (McpServerResourceSpec resource : mcpSpec.getResources().values()) {
                    if (resource.getRef() != null) {
                        resolveMcpResourceRef(resource, flowMap, mcpSpec.getNamespace());
                    }
                }
            } else if (serverSpec instanceof RestServerSpec restSpec) {
                for (RestServerResourceSpec resource : restSpec.getResources().values()) {
                    for (RestServerOperationSpec op : resource.getOperations().values()) {
                        if (op.getRef() != null) {
                            resolveRestOperationRef(op, flowMap);
                        }
                    }
                }
            }
        }
    }

    /**
     * Build the lookup map of aggregate flows keyed by "namespace.flowName".
     */
    Map<String, AggregateFlowSpec> buildFlowMap(CapabilitySpec capability) {
        Map<String, AggregateFlowSpec> map = new HashMap<>();

        for (AggregateSpec aggregate : capability.getAggregates().values()) {
            for (AggregateFlowSpec flow : aggregate.getFlows().values()) {
                String key = aggregate.getNamespace() + "." + flow.getName();
                if (map.containsKey(key)) {
                    throw new IllegalArgumentException(
                            "Duplicate aggregate flow ref: '" + key + "'");
                }
                map.put(key, flow);
            }
        }

        Context.getCurrentLogger().log(Level.INFO,
                "Built aggregate flow map with {0} entries", map.size());
        return map;
    }

    /**
     * Validate a ref on an MCP tool, inherit adapter-specific metadata, and derive MCP hints
     * from semantics. Execution fields are not copied — they are resolved at runtime via
     * {@link AggregateFlow}.
     */
    void resolveMcpToolRef(McpServerToolSpec tool,
            Map<String, AggregateFlowSpec> flowMap) {
        AggregateFlowSpec flow = lookupFlow(tool.getRef(), flowMap);
        rejectExecutionFields("MCP tool", tool.getName(), tool.getRef(), tool.getCall() != null,
                tool.getSteps(), tool.getMappings());

        // Inherit name (adapter-specific metadata)
        if (tool.getName() == null || tool.getName().isEmpty()) {
            tool.setName(flow.getName());
        }

        // Inherit description (adapter-specific metadata)
        if (tool.getDescription() == null || tool.getDescription().isEmpty()) {
            tool.setDescription(flow.getDescription());
        }

        // Derive MCP hints from flow semantics, with tool-level override
        if (flow.getSemantics() != null) {
            McpToolHintsSpec derived = deriveHints(flow.getSemantics());
            tool.setHints(mergeHints(derived, tool.getHints()));
        }
    }

    /**
     * Validate a ref on an MCP resource and inherit its description. The flow runs on every
     * read with the URI template variables as its inputs ({@code ResourceHandler}), so each
     * variable must name a scalar input of the flow, and each required input without a default
     * must be a variable or be set by the resource's {@code with}. A flow that runs as a task is
     * refused: a read cannot become one.
     */
    void resolveMcpResourceRef(McpServerResourceSpec resource,
            Map<String, AggregateFlowSpec> flowMap) {
        resolveMcpResourceRef(resource, flowMap, null);
    }

    /**
     * As {@link #resolveMcpResourceRef(McpServerResourceSpec, Map)}, for a resource of the MCP
     * adapter {@code namespace}, whose {@code with} may pass a variable on as
     * {@code <namespace>.<variable>} too.
     */
    void resolveMcpResourceRef(McpServerResourceSpec resource,
            Map<String, AggregateFlowSpec> flowMap, String namespace) {
        AggregateFlowSpec flow = lookupFlow(resource.getRef(), flowMap);
        String label = "MCP resource '" + resource.getName() + "'";
        rejectExecutionFields("MCP resource", resource.getName(), resource.getRef(),
                resource.getCall() != null, resource.getSteps(), null);
        if (resource.getLocation() != null) {
            throw new IllegalArgumentException(label + " uses 'ref: " + resource.getRef()
                    + "', so it cannot also declare 'location:'. A static resource serves files:"
                    + " remove 'location:' or 'ref:'.");
        }
        if (flow.getSemantics() != null && flow.getSemantics().getInteraction() != null
                && flow.getSemantics().getInteraction().isTask()) {
            throw new IllegalArgumentException(label + " uses 'ref: " + resource.getRef()
                    + "', a flow that runs as a task (semantics.interaction.mode: task). A"
                    + " resource read cannot run as a task: expose the flow as a tool instead.");
        }
        if (flow.getSemantics() != null && Boolean.FALSE.equals(flow.getSemantics().getSafe())) {
            throw new IllegalArgumentException(label + " uses 'ref: " + resource.getRef()
                    + "', a flow that declares semantics.safe: false. A resource read must not"
                    + " change data, and it runs on every read: expose the flow as a tool"
                    + " instead.");
        }

        Map<String, InputParameterSpec> inputs = flow.getInputParameters() != null
                ? flow.getInputParameters() : Map.of();
        Set<String> variables = resource.getTemplateVariables();
        Map<String, Object> with = resource.getWith() != null ? resource.getWith() : Map.of();
        for (String variable : variables) {
            InputParameterSpec input = inputs.get(variable);
            if (input == null) {
                if (usedByWith(variable, with, namespace)) {
                    // Passed through 'with', as {order_id} to the input order-id
                    continue;
                }
                throw new IllegalArgumentException(label + " has the URI template variable '{"
                        + variable + "}', but flow '" + resource.getRef() + "' has no input '"
                        + variable + "' and the resource's 'with' does not use it. A variable is"
                        + " passed as the flow input of the same name, or through 'with'"
                        + " ({{" + variable + "}}): rename it, add the input to the flow, or"
                        + " map it in 'with'.");
            }
            if (!isScalar(input)) {
                throw new IllegalArgumentException(label + " passes the URI template variable"
                        + " '{" + variable + "}' to input '" + variable + "' of flow '"
                        + resource.getRef() + "', which is not a string, number, integer or"
                        + " boolean. A URI segment can only carry a scalar.");
            }
        }
        for (Map.Entry<String, Object> entry : with.entrySet()) {
            InputParameterSpec input = inputs.get(entry.getKey());
            if (input == null || isScalar(input) || !(entry.getValue() instanceof String)) {
                continue;
            }
            for (String variable : variables) {
                if (usedByWith(variable, entry.getValue(), namespace)) {
                    throw new IllegalArgumentException(label + " passes the URI template"
                            + " variable '{" + variable + "}' through 'with' to input '"
                            + entry.getKey() + "' of flow '" + resource.getRef() + "', which is"
                            + " not a string, number, integer or boolean. A URI segment can only"
                            + " carry a scalar.");
                }
            }
        }
        for (InputParameterSpec input : inputs.values()) {
            String name = input.getName();
            if (input.isRequired() && input.getDefaultValue() == null
                    && !variables.contains(name) && !with.containsKey(name)) {
                String variable = name.replace('-', '_');
                String hint = name.contains("-")
                        ? " A URI variable cannot contain '-': name it {" + variable
                                + "} and set 'with: { " + name + ": \"{{" + variable + "}}\" }'."
                        : "";
                throw new IllegalArgumentException(label + " uses 'ref: " + resource.getRef()
                        + "', whose input '" + name + "' is required, but the resource URI has"
                        + " no '{" + name + "}' variable and its 'with' does not set it."
                        + hint);
            }
        }

        if (resource.getDescription() == null || resource.getDescription().isEmpty()) {
            resource.setDescription(flow.getDescription());
        }
    }

    /** @return whether a top-level {@code with} value reads the variable ({@code {{name}}}) */
    static boolean usedByWith(String variable, Object with) {
        return usedByWith(variable, with, null);
    }

    /**
     * @return whether a top-level {@code with} value reads the variable: as a template
     *         ({@code {{name}}}), or as the alias {@code <namespace>.<name>}. Only top-level
     *         strings count, since {@code OperationStepExecutor.mergeWithParameters} resolves
     *         nothing else: a nested value is passed on as written.
     */
    static boolean usedByWith(String variable, Object with, String namespace) {
        if (with instanceof Map<?, ?> map) {
            return map.values().stream()
                    .anyMatch(value -> readsVariable(variable, value, namespace));
        }
        return readsVariable(variable, with, namespace);
    }

    private static boolean readsVariable(String variable, Object value, String namespace) {
        if (!(value instanceof String text)) {
            return false;
        }
        if (namespace != null && text.equals(namespace + "." + variable)) {
            return true;
        }
        return Pattern.compile("\\{\\{\\s*" + Pattern.quote(variable) + "\\s*\\}\\}")
                .matcher(text).find();
    }

    /** @return whether a URI segment can carry the input: a scalar type, or no declared type */
    private static boolean isScalar(InputParameterSpec input) {
        if (input.isFile()) {
            return false;
        }
        String type = input.getType();
        return type == null || switch (type.toLowerCase()) {
            case "string", "number", "integer", "boolean" -> true;
            default -> false;
        };
    }

    /**
     * Validate a ref on a REST operation and inherit adapter-specific metadata.
     * Execution fields are not copied — they are resolved at runtime via
     * {@link AggregateFlow}. Inputs are not copied either: when the operation and its resource
     * declare none, {@code ResourceRestlet} places the flow's inputs in the request
     * ({@link io.ikanos.spec.aggregates.RefInputs#forRestOperation}).
     */
    void resolveRestOperationRef(RestServerOperationSpec op,
            Map<String, AggregateFlowSpec> flowMap) {
        AggregateFlowSpec flow = lookupFlow(op.getRef(), flowMap);
        rejectExecutionFields("REST operation", op.getName(), op.getRef(), op.getCall() != null,
                op.getSteps(), op.getMappings());

        // Inherit name
        if (op.getName() == null || op.getName().isEmpty()) {
            op.setName(flow.getName());
        }

        // Inherit description
        if (op.getDescription() == null || op.getDescription().isEmpty()) {
            op.setDescription(flow.getDescription());
        }
    }

    /**
     * Rejects {@code call}, {@code steps} and {@code mappings} on a unit that uses {@code ref}: the
     * flow runs instead, so they would be silently ignored (#911). {@code with},
     * {@code inputParameters} and {@code outputParameters} adapt the flow and stay allowed.
     */
    static void rejectExecutionFields(String kind, String name, String ref, boolean hasCall,
            Map<String, ?> steps, List<?> mappings) {
        String field = hasCall ? "call"
                : steps != null && !steps.isEmpty() ? "steps"
                        : mappings != null && !mappings.isEmpty() ? "mappings" : null;
        if (field != null) {
            throw new IllegalArgumentException(kind + " '" + name + "' uses 'ref: " + ref
                    + "', so it cannot also declare '" + field + ":'. The flow runs instead:"
                    + " remove '" + field + ":' or 'ref:'.");
        }
    }

    /**
     * Look up a flow by ref key. Fails fast on unknown refs.
     */
    AggregateFlowSpec lookupFlow(String ref,
            Map<String, AggregateFlowSpec> flowMap) {
        AggregateFlowSpec flow = flowMap.get(ref);
        if (flow == null) {
            throw new IllegalArgumentException(
                    "Unknown aggregate flow ref: '" + ref
                            + "'. Available refs: " + flowMap.keySet());
        }
        return flow;
    }

    /**
     * Derive MCP tool hints from transport-neutral semantics.
     * 
     * <p>
     * Mapping:
     * <ul>
     * <li>{@code safe: true} → {@code readOnly: true, destructive: false}</li>
     * <li>{@code safe: false/null} → {@code readOnly: false}</li>
     * <li>{@code idempotent} → copied directly</li>
     * <li>{@code cacheable} → not mapped (no MCP equivalent)</li>
     * <li>{@code openWorld} → not derived (MCP-specific)</li>
     * </ul>
     */
    McpToolHintsSpec deriveHints(SemanticsSpec semantics) {
        McpToolHintsSpec hints = new McpToolHintsSpec();

        if (Boolean.TRUE.equals(semantics.getSafe())) {
            hints.setReadOnly(true);
            hints.setDestructive(false);
        } else if (Boolean.FALSE.equals(semantics.getSafe())) {
            hints.setReadOnly(false);
        }

        if (semantics.getIdempotent() != null) {
            hints.setIdempotent(semantics.getIdempotent());
        }

        // cacheable has no MCP equivalent — not mapped
        // openWorld is MCP-specific — not derived from semantics

        return hints;
    }

    /**
     * Merge derived hints with explicit tool-level overrides. Each non-null explicit field wins over
     * the derived value. The server-level default {@code hints} are not applied here: they rank
     * below both and are applied when the adapter advertises the tool
     * ({@link McpServerSpec#resolveToolHints}).
     *
     * @param derived Hints derived from semantics (never null)
     * @param explicit Explicit tool-level hints (may be null)
     * @return Merged hints
     */
    McpToolHintsSpec mergeHints(McpToolHintsSpec derived, McpToolHintsSpec explicit) {
        return McpToolHintsSpec.merge(derived, explicit);
    }

}
