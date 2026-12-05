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

import io.ikanos.engine.exposes.AccessControl;
import io.ikanos.engine.exposes.CallerClaims;
import io.ikanos.engine.exposes.mcp.handler.McpCallHandler;
import io.ikanos.engine.exposes.mcp.handler.ToolsCallHandler;
import io.ikanos.engine.exposes.mcp.model.HandlerFailureResult;
import io.ikanos.engine.exposes.mcp.model.HandlerResult;
import io.ikanos.engine.exposes.mcp.model.HandlerSuccessResult;
import io.ikanos.engine.exposes.mcp.model.McpResultType;
import io.ikanos.engine.exposes.mcp.model.RequestClientCapabilities;
import io.ikanos.engine.exposes.mcp.search.ToolSearchCatalog;
import io.ikanos.engine.exposes.mcp.search.ToolSearchMode;
import io.ikanos.spec.InfoSpec;
import io.ikanos.spec.exposes.AuthorizationSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.JsonRpc;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.ext.mcp.McpBlocking;
import org.restlet.ext.mcp.McpInterceptor;
import org.restlet.ext.mcp.McpServerAdapter;
import org.restlet.ext.mcp.McpToolFilter;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The MCP Streamable HTTP server on Restlet's {@code org.restlet.ext.mcp} (#838), selected with
 * {@link io.ikanos.engine.exposes.mcp.McpServerAdapter#SERVER_PROPERTY}. Restlet's adapter owns
 * the protocol: dispatch, {@code server/discover}, the header checks and the legacy
 * {@code 2025-11-25} edge. Ikanos registers its tools there, each answered by the same
 * {@link ToolsCallHandler} as the default server, within the same span, identity, owner and
 * caller claims, after the same {@code authorization} check.
 *
 * <p>Experimental, and partial: this server lists and calls tools, in listed tool search mode.
 * Resources, prompts, Skills, Apps, deferred tool search, tasks and stdio come in later steps of
 * #838, and a capability that declares them fails to start on this server until then.</p>
 */
final class RestletMcpServer {

    private static final ObjectMapper JSON = IkanosMappers.json();
    /** The request attribute that says whether its client renders MCP Apps views. */
    private static final String RENDERS_VIEWS = "io.ikanos.mcp.rendersViews";

    /** JSON-RPC Invalid Request, as the default server answers a bad tool search mode. */
    static final int INVALID_REQUEST = -32600;

    /** JSON-RPC Internal error. */
    static final int INTERNAL_ERROR = -32603;

    /**
     * The longest a call may run. The default server bounds none; Restlet's adapter requires a
     * bound, so this one is long enough never to cut a synchronous call short (a flow expected to
     * run longer is a task, which this server does not serve yet).
     */
    static final Duration REQUEST_TIMEOUT = Duration.ofDays(1);

    /** The info the {@code requestState} key is derived with from the capability's sealing key. */
    private static final byte[] REQUEST_STATE_KEY_INFO =
            "ikanos/restlet-mcp/request-state".getBytes(StandardCharsets.UTF_8);

    private RestletMcpServer() {
    }

    /**
     * Builds Restlet's MCP adapter for an Ikanos MCP adapter.
     *
     * @param adapter the Ikanos MCP adapter, whose tools are registered
     * @param dispatcher the dispatcher whose handlers, requirements and tracing the tools reuse
     * @param context the Restlet context of the server
     * @return Restlet's adapter, to start before the server and stop after it
     * @throws IllegalArgumentException when the capability declares what this server does not
     *         serve yet
     */
    static McpServerAdapter create(io.ikanos.engine.exposes.mcp.McpServerAdapter adapter,
            ProtocolDispatcher dispatcher, Context context) {
        List<String> unserved = unserved(adapter);
        if (!unserved.isEmpty()) {
            throw new IllegalArgumentException("MCP adapter '"
                    + adapter.getMcpServerSpec().getNamespace() + "' declares "
                    + String.join(", ", unserved) + ", which the Restlet MCP server ("
                    + io.ikanos.engine.exposes.mcp.McpServerAdapter.SERVER_PROPERTY + "="
                    + io.ikanos.engine.exposes.mcp.McpServerAdapter.RESTLET_SERVER
                    + ") does not serve yet (#838); start it on the default server");
        }
        McpServerAdapter server = new McpServerAdapter(context);
        McpJsonMapper mapper = McpJsonDefaults.getMapper();
        server.setServerInfo(serverInfo(adapter));
        if (adapter.getMcpServerSpec().getDescription() != null) {
            server.setInstructions(adapter.getMcpServerSpec().getDescription());
        }
        // The default server bounds neither calls in progress (the chain's limit does, in front of
        // both servers), nor the time of a call, nor the size of a message; allowedOrigins keeps
        // Restlet's empty default, a wire change #838 lists.
        server.setMaxConcurrentCalls(Integer.MAX_VALUE);
        server.setRequestTimeout(REQUEST_TIMEOUT);
        server.setMaxMessageBytes(Integer.MAX_VALUE - 1);
        // Restlet seals the requestState of input_required results again: under the capability's
        // key, as McpRequestState does, so a round can be answered by another replica
        server.setRequestStateKey(requestStateKey(adapter.getCapability().getSealingKey()));
        server.getInterceptors().add(authorization(dispatcher));
        // What the endpoint URL asks, read on every request as the default server does: Restlet
        // answers tools/list itself, so the tag filter is a tool filter there
        ToolSearchCatalog catalog = adapter.getToolSearchCatalog();
        server.getInterceptors().add(requestContext(catalog));
        server.getToolFilters().add(tagFilter(catalog, adapter.getToolTags()));
        server.getToolFilters().add(appOnlyFilter(appOnlyTools(adapter)));
        McpCallHandler calls = dispatcher.getMethodHandler(ToolsCallHandler.METHOD_NAME);
        for (io.modelcontextprotocol.spec.McpSchema.Tool tool : adapter.getTools()) {
            // Written as the default server lists it, the tool's title included
            McpSchema.Tool definition = mapper.convertValue(
                    McpToolJson.write(tool, adapter.getToolLabels(), JSON), McpSchema.Tool.class);
            server.getTools().add(McpBlocking.tool(McpSyncTool.of(definition,
                    (ctx, request) -> McpSyncResponse.result(
                            call(dispatcher, calls, mapper, request)))));
        }
        return server;
    }

    /**
     * What the capability declares that this server does not serve yet, empty when it serves it
     * all. A task tool is served synchronously when the capability keeps no executions, as on the
     * default server, so only a durable one counts.
     */
    static List<String> unserved(io.ikanos.engine.exposes.mcp.McpServerAdapter adapter) {
        McpServerSpec spec = adapter.getMcpServerSpec();
        List<String> unserved = new ArrayList<>();
        if (!spec.getResources().isEmpty()) {
            unserved.add("resources");
        }
        if (!spec.getPrompts().isEmpty()) {
            unserved.add("prompts");
        }
        if (!spec.getSkills().isEmpty()) {
            unserved.add("skills");
        }
        if (adapter.servesTasks()) {
            unserved.add("task tools");
        }
        if (adapter.getToolSearchCatalog() != null
                && adapter.getToolSearchCatalog().defaultMode() == ToolSearchMode.DEFERRED) {
            unserved.add("toolSearch mode deferred");
        }
        return unserved;
    }

    /** The name and version {@code server/discover} gives, as the default server's. */
    static McpSchema.Implementation serverInfo(
            io.ikanos.engine.exposes.mcp.McpServerAdapter adapter) {
        InfoSpec info = adapter.getCapability().getSpec().getInfo();
        String version = info != null && info.getVersion() != null ? info.getVersion()
                : "unspecified";
        return McpSchema.Implementation
                .builder(adapter.getMcpServerSpec().getNamespace(), version).build();
    }

    /**
     * The 32-byte key of Restlet's {@code requestState} codec, derived from the capability's
     * sealing key with HMAC-SHA256 so the two never share a key.
     */
    static byte[] requestStateKey(SecretKey sealingKey) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(sealingKey.getEncoded(), "HmacSHA256"));
            return mac.doFinal(REQUEST_STATE_KEY_INFO);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }

    /**
     * Refuses a request whose token falls short of what it calls requires, before the call, as
     * the default server does: the OAuth2 restlet in front turns the denial into a 403 with the
     * {@code insufficient_scope} challenge (#999), whatever this server answers. A notification
     * answers to the adapter's requirement, as on the default server, and gets no response.
     */
    static McpInterceptor authorization(ProtocolDispatcher dispatcher) {
        return (message, context, chain) -> {
            Request http = context.transportRequest().orElse(null);
            Response response = context.transportResponse().orElse(null);
            JsonNode body = message instanceof JsonRpc.JSONRPCRequest request
                    ? envelope(request.id(), request.method(), request.params())
                    : message instanceof JsonRpc.JSONRPCNotification notification
                            ? envelope(null, notification.method(), notification.params())
                            : null;
            if (body != null && http != null && response != null) {
                for (AuthorizationSpec requirement : dispatcher.requirementsFor(body, http)) {
                    if (!AccessControl.enforce(requirement, dispatcher.requiredScopes(), http,
                            response)) {
                        return message instanceof JsonRpc.JSONRPCRequest request
                                ? Mono.just(JsonRpc.JSONRPCResponse.error(request.id(),
                                        new JsonRpc.JSONRPCResponse.JSONRPCError(INVALID_REQUEST,
                                                "Forbidden")))
                                : Mono.empty();
                    }
                }
            }
            return chain.proceed(message, context);
        };
    }

    /**
     * Refuses a request whose endpoint URL selects an unknown tool search mode, whatever its
     * method, as the default server does: a client configuration error is said loudly rather than
     * answered with every tool.
     */
    static McpInterceptor requestContext(ToolSearchCatalog catalog) {
        return (message, context, chain) -> {
            Request http = context.transportRequest().orElse(null);
            if (message instanceof JsonRpc.JSONRPCRequest request) {
                // What the client renders, for the tool filters, which see no request body
                context.attributes().put(RENDERS_VIEWS, McpAppsMetadata.rendersViews(
                        RequestClientCapabilities.from(request.params() == null ? null
                                : JSON.valueToTree(request.params()))));
            }
            if (message instanceof JsonRpc.JSONRPCRequest request && http != null) {
                try {
                    io.ikanos.engine.exposes.mcp.model.McpRequestContext.from(http, catalog);
                } catch (IllegalArgumentException e) {
                    return Mono.just(JsonRpc.JSONRPCResponse.error(request.id(),
                            new JsonRpc.JSONRPCResponse.JSONRPCError(INVALID_REQUEST,
                                    "Invalid Request: " + e.getMessage())));
                }
            }
            return chain.proceed(message, context);
        };
    }

    /**
     * Lists only the tools that carry one of the tags the endpoint URL asks for
     * ({@code ?tags=a,b}), as {@code ToolsListHandler} does. The filter limits discovery, not
     * access: {@code tools/call} still calls a tool it leaves out.
     */
    static McpToolFilter tagFilter(ToolSearchCatalog catalog, Map<String, List<String>> tags) {
        return (context, tool) -> {
            Request http = context.transportRequest().orElse(null);
            io.ikanos.engine.exposes.mcp.model.McpRequestContext request;
            try {
                request = io.ikanos.engine.exposes.mcp.model.McpRequestContext.from(http,
                        catalog);
            } catch (IllegalArgumentException e) {
                return Mono.just(true); // refused by requestContext before listing
            }
            return Mono.just(request.acceptsTags(tags.getOrDefault(tool.name(), List.of())));
        };
    }

    /** The names of the tools whose MCP Apps {@code visibility} leaves out {@code model}. */
    static java.util.Set<String> appOnlyTools(
            io.ikanos.engine.exposes.mcp.McpServerAdapter adapter) {
        java.util.Set<String> names = new java.util.HashSet<>();
        adapter.getMcpServerSpec().getTools().values().forEach(tool -> {
            if (McpAppsMetadata.isAppOnly(tool.getUi())) {
                names.add(tool.getName());
            }
        });
        return names;
    }

    /**
     * Lists an app-only tool only to a client whose request declares the MCP Apps extension, as
     * {@code ToolsListHandler} does: a client that renders no views would show it to its model.
     * Like the tag filter, it limits discovery, not access.
     */
    static McpToolFilter appOnlyFilter(java.util.Set<String> appOnly) {
        return (context, tool) -> Mono.just(!appOnly.contains(tool.name())
                || Boolean.TRUE.equals(context.attributes().get(RENDERS_VIEWS)));
    }

    /** A request as the JSON-RPC envelope Ikanos reads. */
    static JsonNode envelope(Object id, String method, Object params) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("jsonrpc", ProtocolDispatcher.JSONRPC_VERSION);
        if (id != null) {
            envelope.put("id", id);
        }
        envelope.put("method", method);
        envelope.put("params", params);
        return JSON.valueToTree(envelope);
    }

    /**
     * Answers a {@code tools/call} with the Ikanos handler, within the request's span, identity,
     * owner and caller claims.
     */
    static McpSchema.CallToolOutcome call(ProtocolDispatcher dispatcher, McpCallHandler calls,
            McpJsonMapper mapper, McpSchema.CallToolRequest request) {
        ObjectNode body = JSON.createObjectNode();
        body.put("jsonrpc", ProtocolDispatcher.JSONRPC_VERSION);
        body.put("id", 0);
        body.put("method", ToolsCallHandler.METHOD_NAME);
        body.set("params", JSON.valueToTree(mapper.convertValue(request, Map.class)));
        Request http = Request.getCurrent();
        // The caller's validated claims, for {{auth.claims...}} templates (#998), as the default
        // server binds them around its dispatch
        HandlerResult result = CallerClaims.runAs(CallerClaims.of(http),
                () -> dispatcher.traced(body, http, context -> calls.handle(body, context), e -> {
                    throw new McpException(INVALID_REQUEST, "Invalid Request: " + e.getMessage());
                }));
        return outcome(result, mapper);
    }

    /**
     * The SDK's form of a handler result: a tool result, or the input a tool asks for. A handler
     * failure becomes the same JSON-RPC error.
     */
    static McpSchema.CallToolOutcome outcome(HandlerResult result, McpJsonMapper mapper) {
        return switch (result) {
            case HandlerFailureResult failure -> throw error(failure.body());
            case HandlerSuccessResult success -> {
                ObjectNode value = success.result();
                McpResultType type = McpResultType
                        .fromWire(value.path(McpResultType.FIELD).asString(null));
                Map<?, ?> fields = JSON.treeToValue(value, Map.class);
                yield switch (type) {
                    case COMPLETE -> mapper.convertValue(fields, McpSchema.CallToolResult.class);
                    case INPUT_REQUIRED ->
                            mapper.convertValue(fields, McpSchema.InputRequiredResult.class);
                    // Unreachable: a capability whose tools may become tasks does not start here
                    case TASK -> throw new McpException(INTERNAL_ERROR,
                            "Tasks are not served by the Restlet MCP server yet (#838)");
                    // The out-of-band upload round of the files extension, which the SDK has
                    // no type for: written as the handler wrote it
                    case UPLOAD_REQUIRED -> new PassThroughResult(asFields(fields));
                };
            }
        };
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asFields(Map<?, ?> fields) {
        return (Map<String, Object>) fields;
    }

    /**
     * A tool result the SDK has no type for, such as the {@code upload_required} round of the
     * files extension: its fields are written as they are, {@code resultType} included.
     */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties({"fields", "resultType", "meta"})
    record PassThroughResult(Map<String, Object> fields) implements McpSchema.CallToolOutcome {

        @Override
        @com.fasterxml.jackson.annotation.JsonAnyGetter
        public Map<String, Object> fields() {
            return fields;
        }

        @Override
        public String resultType() {
            return String.valueOf(fields.get(McpResultType.FIELD));
        }

        @Override
        @SuppressWarnings("unchecked")
        public Map<String, Object> meta() {
            return fields.get("_meta") instanceof Map<?, ?> meta ? (Map<String, Object>) meta
                    : null;
        }
    }

    /** The JSON-RPC error of a failure's response body. */
    static McpException error(ObjectNode body) {
        JsonNode error = body != null ? body.path("error") : JSON.missingNode();
        Object data = error.has("data") ? JSON.treeToValue(error.get("data"), Object.class)
                : null;
        return new McpException(error.path("code").asInt(INTERNAL_ERROR),
                error.path("message").asString("Internal error"), data);
    }
}
