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
package io.ikanos.engine.exposes.mcp;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import io.ikanos.Capability;
import io.ikanos.engine.consumes.mcp.UpstreamChange;
import io.ikanos.engine.exposes.CallerClaims;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientPromptSpec;
import io.ikanos.spec.consumes.mcp.McpClientResourceSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.exposes.mcp.McpServerPromptSpec;
import io.ikanos.spec.exposes.mcp.McpServerResourceSpec;
import io.ikanos.spec.exposes.mcp.McpServerSkillSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;
import io.ikanos.validation.QualifiedName;

/**
 * What an exposed MCP adapter re-exposes of the consumed MCP servers of its capability, with a
 * {@code call} to {@code namespace.name}, and what it relays of their changes and completions.
 * Read from the spec when the adapter is built: an unknown {@code call} is left to the load checks
 * ({@code ConsumedReferenceValidator}).
 *
 * <ul>
 *   <li>The fixed URIs of the resources that read a consumed resource that subscribes
 *       ({@code subscribe: true}): their subscribers get its updates.</li>
 *   <li>The list changes relayed: of tools when a tool calls a consumed MCP tool, of resources
 *       when a resource or a skill reads a consumed MCP resource or skill, of prompts when a
 *       prompt calls a consumed prompt.</li>
 *   <li>The completions forwarded: of a prompt that calls a consumed prompt, and of a resource
 *       template that reads a consumed resource of a URI template, for an argument they declare
 *       no {@code completions} for.</li>
 * </ul>
 */
final class ReExposedItems {

    private final Map<String, McpClientSpec> consumed;
    private final McpServerSpec spec;

    ReExposedItems(Capability capability, McpServerSpec spec) {
        this.spec = spec;
        Map<String, McpClientSpec> found = new java.util.LinkedHashMap<>();
        if (capability != null && capability.getSpec() != null
                && capability.getSpec().getCapability() != null) {
            for (ClientSpec client : capability.getSpec().getCapability().getConsumes()) {
                if (client instanceof McpClientSpec mcp && mcp.getNamespace() != null) {
                    found.put(mcp.getNamespace(), mcp);
                }
            }
        }
        this.consumed = Map.copyOf(found);
    }

    /** The consumed MCP adapter {@code call} names the namespace of, or {@code null}. */
    private McpClientSpec namespaceOf(String call) {
        QualifiedName target = call == null ? null : QualifiedName.parse(call);
        return target == null ? null : consumed.get(target.namespace());
    }

    private static String nameOf(String call) {
        QualifiedName target = QualifiedName.parse(call);
        return target == null ? null : target.name();
    }

    /**
     * The consumed MCP resource a resource reads with a single {@code call}, without steps, or
     * {@code null}.
     */
    McpClientResourceSpec consumedResource(McpServerResourceSpec resource) {
        if (resource == null || resource.getCall() == null || !resource.getSteps().isEmpty()) {
            return null;
        }
        String call = resource.getCall().getOperation();
        McpClientSpec mcp = namespaceOf(call);
        return mcp == null ? null : mcp.getResources().get(nameOf(call));
    }

    /**
     * Whether a resource passes a consumed MCP resource on as the upstream serves it: a single
     * {@code call} to it, without steps, a {@code ref} or {@code outputParameters} of its own or
     * of the consumed resource, as an upstream MCP Apps view ({@code ui://}) is re-exposed.
     */
    boolean passesThrough(McpServerResourceSpec resource) {
        McpClientResourceSpec consumed = consumedResource(resource);
        return consumed != null && resource.getRef() == null
                && (resource.getOutputParameters() == null
                        || resource.getOutputParameters().isEmpty())
                && (consumed.getOutputParameters() == null
                        || consumed.getOutputParameters().isEmpty());
    }

    /** The consumed MCP prompt a prompt calls, or {@code null}. */
    McpClientPromptSpec consumedPrompt(McpServerPromptSpec prompt) {
        if (prompt == null || prompt.getCall() == null) {
            return null;
        }
        McpClientSpec mcp = namespaceOf(prompt.getCall());
        return mcp == null ? null : mcp.getPrompts().get(nameOf(prompt.getCall()));
    }

    /**
     * The fixed URIs of the resources whose subscribers get the updates of the consumed resource
     * they read: the consumed resource subscribes, and the resource's own URI is fixed.
     */
    Set<String> relayedUris() {
        Set<String> uris = new LinkedHashSet<>();
        for (McpServerResourceSpec resource : spec.getResources().values()) {
            McpClientResourceSpec read = consumedResource(resource);
            if (read != null && read.isSubscribe() && !resource.isTemplate()
                    && !declaredLegacy(resource.getCall().getOperation())) {
                uris.add(resource.getUri());
            }
        }
        return uris;
    }

    /** The URIs of the resources whose subscribers get the update {@code change} reports. */
    List<String> updatedUris(UpstreamChange change) {
        Set<String> uris = new LinkedHashSet<>();
        for (McpServerResourceSpec resource : spec.getResources().values()) {
            McpClientResourceSpec read = consumedResource(resource);
            if (read != null && read.isSubscribe() && !resource.isTemplate()
                    && resource.getCall().getOperation().startsWith(change.namespace() + ".")
                    && change.resources().contains(read.getName())) {
                uris.add(resource.getUri());
            }
        }
        return List.copyOf(uris);
    }

    /** Whether a tool of the adapter calls a consumed MCP tool, of {@code namespace} if given. */
    boolean relaysTools(String namespace) {
        for (McpServerToolSpec tool : spec.getTools().values()) {
            if (tool != null && tool.getCall() != null
                    && in(namespace, tool.getCall().getOperation())
                    && consumedTool(tool.getCall().getOperation())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a resource or skill of the adapter reads a consumed MCP resource or skill, of
     * {@code namespace} if given.
     */
    boolean relaysResources(String namespace) {
        for (McpServerResourceSpec resource : spec.getResources().values()) {
            if (resource.getCall() != null && in(namespace, resource.getCall().getOperation())
                    && consumedRead(resource.getCall().getOperation())) {
                return true;
            }
        }
        for (McpServerSkillSpec skill : spec.getSkills().values()) {
            if (skill != null && in(namespace, skill.getCall()) && consumedRead(skill.getCall())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a prompt of the adapter calls a consumed MCP prompt, of {@code namespace} if
     * given.
     */
    boolean relaysPrompts(String namespace) {
        for (McpServerPromptSpec prompt : spec.getPrompts().values()) {
            if (prompt != null && in(namespace, prompt.getCall())
                    && consumedPrompt(prompt) != null) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether {@code call} reaches a consumed MCP adapter that may relay changes:
     * {@code namespace}'s, if given, and not one declared {@code protocolVersion: legacy}, which
     * has no listen stream.
     */
    private boolean in(String namespace, String call) {
        McpClientSpec mcp = namespaceOf(call);
        return mcp != null && (namespace == null || namespace.equals(mcp.getNamespace()))
                && !McpClientSpec.PROTOCOL_LEGACY.equals(mcp.protocol());
    }

    /**
     * Whether some prompt or resource template of the adapter forwards completions: to a
     * consumed MCP server not declared {@code protocolVersion: legacy}, whose completions
     * Restlet's client cannot ask for.
     */
    boolean forwardsCompletions() {
        for (McpServerPromptSpec prompt : spec.getPrompts().values()) {
            if (consumedPrompt(prompt) != null && !declaredLegacy(prompt.getCall())) {
                return true;
            }
        }
        for (McpServerResourceSpec resource : spec.getResources().values()) {
            McpClientResourceSpec read = consumedResource(resource);
            if (resource.isTemplate() && read != null && read.isTemplate()
                    && !declaredLegacy(resource.getCall().getOperation())) {
                return true;
            }
        }
        return false;
    }

    /** Whether {@code call} names a tool of the consumed MCP adapter it reaches. */
    private boolean consumedTool(String call) {
        McpClientSpec mcp = namespaceOf(call);
        return mcp != null && mcp.getTools().containsKey(QualifiedName.parse(call).name());
    }

    /** Whether {@code call} names a resource or skill of the consumed MCP adapter it reaches. */
    private boolean consumedRead(String call) {
        McpClientSpec mcp = namespaceOf(call);
        String name = mcp == null ? null : QualifiedName.parse(call).name();
        return name != null && (mcp.getResources().containsKey(name)
                || mcp.getSkills().containsKey(name));
    }

    /** Whether the consumed MCP adapter {@code call} names is declared of the legacy era. */
    private boolean declaredLegacy(String call) {
        McpClientSpec mcp = namespaceOf(call);
        return mcp != null && McpClientSpec.PROTOCOL_LEGACY.equals(mcp.protocol());
    }

    /**
     * The variable of the consumed resource's URI template that the variable {@code variable} of
     * the resource's own URI fills: the one of the same name, when the {@code with} of neither the
     * resource nor its {@code call} gives it, or the one the {@code with} gives exactly
     * {@code {{variable}}}. {@code null} when none does, or when {@code variable} is not a
     * variable of the resource's own URI.
     */
    static String consumedVariable(McpServerResourceSpec resource, McpClientResourceSpec read,
            String variable) {
        Map<String, Object> with = new java.util.HashMap<>();
        if (resource.getWith() != null) {
            with.putAll(resource.getWith());
        }
        if (resource.getCall() != null && resource.getCall().getWith() != null) {
            with.putAll(resource.getCall().getWith());
        }
        if (variable == null || !resource.getUri().contains("{" + variable + "}")) {
            // Only a variable of the resource's own URI: any other name could reach a value the
            // with gives from elsewhere, such as the caller's claims
            return null;
        }
        String placeholder = "{{" + variable + "}}";
        for (String candidate : read.templateVariables()) {
            Object given = with.get(candidate);
            if (given == null ? candidate.equals(variable)
                    : placeholder.equals(String.valueOf(given).strip())) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * The {@code context.arguments} of the forwarded completion of the variable {@code target}
     * of {@code read}, the consumed URI template {@code template} reads: every other variable of
     * it, by its upstream name, valued as a read of {@code template} would value it. A variable
     * the exposed URI fills has the value {@code given} holds for it, when it holds one; a
     * variable a {@code with} fills, from the caller's claims, a constant or another variable,
     * has the value that {@code with} renders, which the caller cannot replace, so the upstream
     * is asked within the same scope as a read.
     *
     * @param given      the values the client gave, by the names of the exposed variables
     * @param callerRoot the caller's claims, as {@code CallerClaims#current()} gives them
     * @param namespace  the exposing adapter's namespace, for {@code namespace.param} values
     * @return the context, or {@code null} when a variable a {@code with} fills renders to
     *         nothing: the completion is then not asked for
     */
    static Map<String, String> consumedContext(McpServerResourceSpec template,
            McpClientResourceSpec read, String target, Map<String, String> given,
            Map<String, Object> callerRoot, String namespace) {
        Map<String, String> context = new LinkedHashMap<>();
        Set<String> uriFilled = new HashSet<>();
        java.util.regex.Matcher own =
                McpClientResourceSpec.TEMPLATE_VARIABLE.matcher(template.getUri());
        while (own.find()) {
            String mapped = consumedVariable(template, read, own.group(1));
            if (mapped != null) {
                uriFilled.add(mapped);
            }
        }
        Map<String, String> fromUri = new HashMap<>();
        Map<String, Object> parameters = new HashMap<>();
        given.forEach((variable, value) -> {
            String mapped = consumedVariable(template, read, variable);
            if (mapped != null) {
                fromUri.put(mapped, value);
                parameters.put(variable, value);
            }
        });
        // As ResourceHandler and OperationStepExecutor fill the parameters of a read
        CallerClaims.putInto(parameters, callerRoot);
        Set<String> withNames = new HashSet<>();
        try {
            if (template.getWith() != null) {
                withNames.addAll(template.getWith().keySet());
                OperationStepExecutor.mergeWithParameters(template.getWith(), parameters,
                        namespace);
            }
            if (template.getCall() != null && template.getCall().getWith() != null) {
                withNames.addAll(template.getCall().getWith().keySet());
                OperationStepExecutor.mergeWithParameters(template.getCall().getWith(),
                        parameters, namespace);
            }
        } catch (RuntimeException e) {
            return null;
        }
        for (String variable : read.templateVariables()) {
            if (variable.equals(target)) {
                continue;
            }
            if (uriFilled.contains(variable)) {
                // Not given yet, when the client fills it after this one
                if (fromUri.containsKey(variable)) {
                    context.put(variable, fromUri.get(variable));
                }
            } else if (withNames.contains(variable)) {
                Object value = parameters.get(variable);
                if (!(value instanceof String || value instanceof Number
                        || value instanceof Boolean) || String.valueOf(value).isEmpty()) {
                    return null;
                }
                context.put(variable, String.valueOf(value));
            }
        }
        return context;
    }
}
