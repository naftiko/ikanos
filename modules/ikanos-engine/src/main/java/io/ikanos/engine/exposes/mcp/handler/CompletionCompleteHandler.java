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
package io.ikanos.engine.exposes.mcp.handler;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.engine.consumes.ClientAdapter;
import io.ikanos.engine.consumes.mcp.McpClientAdapter;
import io.ikanos.engine.exposes.CallerClaims;
import io.ikanos.engine.exposes.mcp.McpErrors;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.model.HandlerFailureResult;
import io.ikanos.engine.exposes.mcp.model.HandlerResult;
import io.ikanos.engine.exposes.mcp.model.HandlerSuccessResult;
import io.ikanos.engine.exposes.mcp.model.McpHeader;
import io.ikanos.engine.exposes.mcp.model.McpResultType;
import io.ikanos.engine.exposes.mcp.processor.DispatchPostProcessor;
import io.ikanos.engine.exposes.mcp.processor.DispatchPreProcessor;
import io.ikanos.spec.exposes.mcp.McpCompletionSpec;
import io.ikanos.spec.exposes.mcp.McpPromptArgumentSpec;
import io.ikanos.spec.exposes.mcp.McpServerPromptSpec;
import io.ikanos.spec.exposes.mcp.McpServerResourceSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.validation.QualifiedName;

import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.INTERNAL_ERROR;
import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.INVALID_PARAMS;
import static io.ikanos.engine.util.JsonRpcResponseBuilder.buildJsonRpcError;

/**
 * The {@code completion/complete} handler: suggests values for a prompt argument or a
 * resource-template variable from the {@code completions} it declares.
 *
 * <p>The values returned are the declared ones that start with what the client has typed
 * ({@code argument.value}, ignoring case), in the declared order, at most {@value #MAX_VALUES}
 * of them, with the number of matches in {@code total} and {@code hasMore} set when some were
 * left out.</p>
 *
 * <p>A known prompt or resource template whose argument declares no completions, or is not
 * declared at all, gets an empty list: completions are hints, and the MCP spec lets a server
 * answer with none. An unknown prompt name, a {@code ref/resource} URI that matches no resource
 * template, and a malformed request get {@code -32602}, as the spec recommends.</p>
 *
 * <p>A prompt that re-exposes a consumed MCP prompt ({@code call}), and a resource template whose
 * single {@code call} reads a consumed MCP resource of a URI template, ask the upstream for the
 * completions of an argument they declare none for (MCP {@code 2026-07-28} only), its variable
 * named as the consumed URI template names it. The variables a resource template's {@code with}
 * fills, from the caller's claims or a constant, go with the values a read would give them; when
 * one renders to nothing, the completion is empty rather than asked outside that scope.</p>
 *
 * <p>Registered, and the {@code completions} capability advertised, only when the adapter
 * declares completions somewhere ({@link #servesCompletions(McpServerSpec)}), or asks a consumed
 * MCP server for them ({@code McpServerAdapter#servesCompletions()}).</p>
 */
public class CompletionCompleteHandler extends McpCallHandler {

    public static final String METHOD_NAME = "completion/complete";

    /** The most values one response may carry (MCP: "maximum 100 items"). */
    static final int MAX_VALUES = 100;

    public static final String PROMPT_REF = "ref/prompt";
    public static final String RESOURCE_REF = "ref/resource";

    public CompletionCompleteHandler(McpServerAdapter adapter,
                                     List<McpHeader> requiredHeaders,
                                     List<DispatchPreProcessor> preProcessors,
                                     List<DispatchPostProcessor> postProcessors) {
        super(adapter, requiredHeaders, preProcessors, postProcessors);
    }

    /**
     * Whether {@code spec} declares completions on at least one prompt argument or resource
     * template, so that the adapter serves {@code completion/complete}.
     *
     * @param spec the MCP adapter's spec
     * @return {@code true} when some prompt argument or resource template declares completions
     */
    public static boolean servesCompletions(McpServerSpec spec) {
        if (spec == null) {
            return false;
        }
        for (McpServerPromptSpec prompt : spec.getPrompts().values()) {
            for (McpPromptArgumentSpec argument : prompt.getArguments().values()) {
                if (argument != null && argument.getCompletions() != null) {
                    return true;
                }
            }
        }
        for (McpServerResourceSpec resource : spec.getResources().values()) {
            if (resource.isTemplate() && !resource.getCompletions().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    @Override
    public HandlerResult handle(JsonNode requestBody) {
        JsonNode idNode = requestBody.get("id");
        JsonNode params = requestBody.get("params");
        if (params == null || !params.isObject()) {
            return invalid(idNode, "missing params");
        }
        JsonNode ref = params.get("ref");
        if (ref == null || !ref.isObject()) {
            return invalid(idNode, "ref is required");
        }
        JsonNode argument = params.get("argument");
        if (argument == null || !argument.isObject() || !argument.path("name").isString()) {
            return invalid(idNode, "argument.name is required");
        }
        JsonNode valueNode = argument.get("value");
        if (valueNode != null && !valueNode.isString()) {
            return invalid(idNode, "argument.value must be a string");
        }
        String argumentName = argument.get("name").asString();
        String typed = valueNode == null ? "" : valueNode.asString();

        String type = ref.path("type").asString("");
        Map<String, String> others = otherArguments(params);
        McpCompletionSpec completion;
        if (PROMPT_REF.equals(type)) {
            if (!ref.path("name").isString()) {
                return invalid(idNode, "ref.name is required for " + PROMPT_REF);
            }
            String name = ref.get("name").asString();
            McpServerPromptSpec prompt = prompt(name);
            if (prompt == null) {
                return invalid(idNode, "unknown prompt: " + name);
            }
            McpPromptArgumentSpec declared = prompt.getArguments().get(argumentName);
            completion = declared == null ? null : declared.getCompletions();
            Set<String> upstreamArguments = completion == null && declared != null
                    ? adapter.consumedPromptArguments(prompt) : null;
            if (upstreamArguments != null) {
                // A consumed MCP prompt, whose arguments keep their names: only those the
                // consumed prompt declares go upstream; an argument of this prompt alone has none
                if (!upstreamArguments.contains(argumentName)) {
                    return none();
                }
                Map<String, String> context = new LinkedHashMap<>();
                others.forEach((other, value) -> {
                    if (upstreamArguments.contains(other)) {
                        context.put(other, value);
                    }
                });
                return forward(idNode, prompt.getCall(), argumentName, typed, context);
            }
        } else if (RESOURCE_REF.equals(type)) {
            if (!ref.path("uri").isString()) {
                return invalid(idNode, "ref.uri is required for " + RESOURCE_REF);
            }
            String uri = ref.get("uri").asString();
            McpServerResourceSpec template = templateFor(adapter.getMcpServerSpec(), uri);
            if (template == null) {
                return invalid(idNode, "unknown resource template: " + uri);
            }
            completion = template.getCompletions().get(argumentName);
            String upstream = completion == null
                    ? adapter.consumedTemplateVariable(template, argumentName) : null;
            if (upstream != null) {
                // A consumed MCP resource template, whose variables may be named otherwise, and
                // those its with fills valued as a read values them
                Map<String, String> context =
                        adapter.consumedTemplateContext(template, upstream, others);
                if (context == null) {
                    return none();
                }
                return forward(idNode, template.getCall().getOperation(), upstream, typed,
                        context);
            }
        } else {
            return invalid(idNode, "ref.type must be " + PROMPT_REF + " or " + RESOURCE_REF);
        }

        List<String> matches = matching(completion, typed);
        ObjectNode result = MAPPER.createObjectNode();
        ObjectNode completionNode = result.putObject("completion");
        matches.subList(0, Math.min(matches.size(), MAX_VALUES))
                .forEach(completionNode.putArray("values")::add);
        completionNode.put("total", matches.size());
        completionNode.put("hasMore", matches.size() > MAX_VALUES);
        result.put(McpResultType.FIELD, McpResultType.COMPLETE.wireValue());
        return new HandlerSuccessResult(result);
    }

    /** An empty completion: no values, none left out. */
    private HandlerResult none() {
        ObjectNode none = MAPPER.createObjectNode();
        ObjectNode empty = none.putObject("completion");
        empty.putArray("values");
        empty.put("hasMore", false);
        none.put(McpResultType.FIELD, McpResultType.COMPLETE.wireValue());
        return new HandlerSuccessResult(none);
    }

    /** The other arguments' values ({@code context.arguments}), the strings among them. */
    private static Map<String, String> otherArguments(JsonNode params) {
        Map<String, String> values = new LinkedHashMap<>();
        params.path("context").path("arguments").properties().forEach(entry -> {
            if (entry.getValue().isString()) {
                values.put(entry.getKey(), entry.getValue().asString());
            }
        });
        return values;
    }

    /**
     * Asks the consumed MCP server {@code call} names for the completions of {@code argument}
     * ({@code McpClientAdapter#complete}), with the caller's claims for its credential, as a
     * {@code prompts/get} or read of the same item has, and answers with its values, at most
     * {@value #MAX_VALUES}, as they came: they are suggestions, which the client may ignore. A
     * legacy upstream, which Restlet's client asks no completion of, gives none; a failure is
     * answered with a reference to the log.
     */
    private HandlerResult forward(JsonNode idNode, String call, String argument, String typed,
            Map<String, String> context) {
        QualifiedName target = QualifiedName.parse(call);
        McpClientAdapter upstream = target == null ? null : consumed(target.namespace());
        if (upstream == null) {
            return new HandlerFailureResult(INTERNAL_ERROR, McpErrors.internalError(idNode,
                    "completion/complete", new IllegalStateException("No consumed MCP adapter"
                            + " for " + call)));
        }
        Map<String, Object> parameters = new HashMap<>();
        CallerClaims.putInto(parameters, CallerClaims.current());
        JsonNode completion;
        try {
            completion = upstream.complete(target.name(), argument, typed, context, parameters);
        } catch (RuntimeException e) {
            return new HandlerFailureResult(INTERNAL_ERROR, McpErrors.internalError(idNode,
                    "completion/complete of " + call, e));
        }
        List<String> values = new ArrayList<>();
        for (JsonNode value : completion.path("values")) {
            if (value.isString() && values.size() < MAX_VALUES) {
                values.add(value.asString());
            }
        }
        int received = completion.path("values").size();
        ObjectNode result = MAPPER.createObjectNode();
        ObjectNode completionNode = result.putObject("completion");
        values.forEach(completionNode.putArray("values")::add);
        if (completion.path("total").isIntegralNumber()) {
            completionNode.put("total", completion.path("total").asLong());
        }
        completionNode.put("hasMore", completion.path("hasMore").asBoolean(false)
                || received > values.size());
        result.put(McpResultType.FIELD, McpResultType.COMPLETE.wireValue());
        return new HandlerSuccessResult(result);
    }

    /** The consumed MCP adapter of {@code namespace}, or {@code null}. */
    private McpClientAdapter consumed(String namespace) {
        if (adapter.getCapability() == null
                || adapter.getCapability().getClientAdapters() == null) {
            return null;
        }
        for (ClientAdapter client : adapter.getCapability().getClientAdapters()) {
            if (client instanceof McpClientAdapter mcp && namespace.equals(mcp.getNamespace())) {
                return mcp;
            }
        }
        return null;
    }

    /**
     * The prompt named {@code name}, or null when the adapter declares none. Found as
     * {@code prompts/get} finds it ({@link io.ikanos.engine.exposes.mcp.PromptHandler#find}),
     * whose authorization {@code ProtocolDispatcher} checks for this request.
     */
    private McpServerPromptSpec prompt(String name) {
        return adapter.getPromptHandler().find(name);
    }

    /**
     * The resource template of {@code adapter} whose URI template is {@code uriTemplate}, as
     * {@code resources/templates/list} returns it, or null when none matches. The one lookup both
     * this handler and {@code ProtocolDispatcher}, which checks the template's authorization,
     * use: the template checked is the template served.
     */
    public static McpServerResourceSpec templateFor(McpServerSpec adapter, String uriTemplate) {
        for (McpServerResourceSpec resource : adapter.getResources().values()) {
            if (resource.isTemplate() && uriTemplate.equals(resource.getUri())) {
                return resource;
            }
        }
        return null;
    }

    /** The declared values that start with {@code typed}, ignoring case, in declared order. */
    static List<String> matching(McpCompletionSpec completion, String typed) {
        List<String> matches = new ArrayList<>();
        if (completion == null) {
            return matches;
        }
        String prefix = typed.toLowerCase(Locale.ROOT);
        for (String value : completion.getValues()) {
            if (value != null && value.toLowerCase(Locale.ROOT).startsWith(prefix)) {
                matches.add(value);
            }
        }
        return matches;
    }

    private static HandlerResult invalid(JsonNode idNode, String message) {
        return new HandlerFailureResult(INVALID_PARAMS, buildJsonRpcError(idNode,
                INVALID_PARAMS.getCode(), "Invalid params: " + message));
    }

    @Override
    public String getMethodName() {
        return METHOD_NAME;
    }
}
