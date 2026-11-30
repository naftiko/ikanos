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
package io.ikanos.engine.consumes.mcp;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.restlet.Client;
import io.ikanos.engine.consumes.http.ConsumedAuthentication;
import io.ikanos.engine.consumes.oauth2.OAuth2TokenManager;
import io.ikanos.engine.observability.OtelRestletBridge;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.modelcontextprotocol.modern.client.McpAsyncClient;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapSetter;
import reactor.core.Exceptions;
import reactor.util.context.Context;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The upstream transport on Restlet's {@code org.restlet.ext.mcp} client, selected with
 * {@code -Dikanos.mcp.client=restlet} (experimental, #1256). It speaks the {@code 2026-07-28}
 * revision only, as the default transport does.
 *
 * <p>It serves {@code tools/list} and {@code tools/call}. A call's credential, rendered from its
 * own parameters, and the caller's trace context travel with the call as a Reactor context
 * ({@code contextWrite}), which Restlet hands to {@code setCallCustomizer} on the worker that sends
 * the request. Differences from the default transport:</p>
 * <ul>
 *   <li>Upstream tasks and questions passed through ({@code mayElicit}) are not served yet: a call
 *       that declares {@code elicitation} fails at once, and a task result fails the call.</li>
 *   <li>Restlet words its own failures, and does not follow redirects.</li>
 * </ul>
 */
public final class RestletUpstreamTransport implements UpstreamTransport {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};
    private static final TextMapSetter<ObjectNode> META_SETTER =
            (carrier, key, value) -> carrier.put(key, value);

    /** Reactor context key of the {@link CallState} of a call. */
    static final String CALL_STATE = "io.ikanos.mcp.call-state";

    /** What a request takes from its call: the credential's parameters, and the trace context. */
    record CallState(Map<String, Object> templates, boolean withCredential,
            io.opentelemetry.context.Context telemetry) {
    }

    private final Client client;
    private final String endpoint;
    private final AuthenticationSpec authentication;
    private final OAuth2TokenManager tokens;
    private final Duration timeout;
    private org.restlet.ext.mcp.McpClientAdapter restlet;
    private McpAsyncClient modern;

    /**
     * @param client the Restlet connector, started by the adapter, not following redirects
     * @param endpoint the upstream's MCP endpoint
     * @param authentication the consumed authentication, or {@code null}
     * @param tokens the token manager of an {@code oauth2} adapter, or {@code null}
     * @param timeout the time limit of a request
     */
    public RestletUpstreamTransport(Client client, String endpoint,
            AuthenticationSpec authentication, OAuth2TokenManager tokens, Duration timeout) {
        this.client = client;
        this.endpoint = endpoint;
        this.authentication = authentication;
        this.tokens = tokens;
        this.timeout = timeout;
    }

    @Override
    public String getEndpoint() {
        return endpoint;
    }

    /** Starts the Restlet client: the connector must already be started. */
    public synchronized void start() {
        if (restlet != null) {
            return;
        }
        org.restlet.ext.mcp.McpClientAdapter adapter =
                new org.restlet.ext.mcp.McpClientAdapter(client, endpoint);
        adapter.setProtocolVersion(org.restlet.ext.mcp.McpProtocol.MODERN_VERSION);
        adapter.setRequestTimeout(timeout);
        adapter.setCallCustomizer((request, context) -> context.<CallState>getOrEmpty(CALL_STATE)
                .ifPresent(state -> {
                    ConsumedAuthentication.apply(state.withCredential() ? authentication : null,
                            tokens, null, request, endpoint, state.templates());
                    try (Scope ignored = state.telemetry().makeCurrent()) {
                        OtelRestletBridge.injectContext(request);
                    }
                }));
        adapter.start();
        restlet = adapter;
        modern = adapter.getModernClient();
    }

    /** Stops the Restlet client; the connector is the adapter's to stop. */
    public synchronized void stop() {
        if (restlet != null) {
            restlet.stop();
            restlet = null;
            modern = null;
        }
    }

    private synchronized McpAsyncClient started() {
        if (modern == null) {
            throw new McpClientException("The Restlet MCP client for " + endpoint
                    + " is not started");
        }
        return modern;
    }

    @Override
    public JsonNode call(String method, String name, ObjectNode params,
            Map<String, Object> templates, boolean withCredential) {
        CallState state = new CallState(templates, withCredential,
                io.opentelemetry.context.Context.current());
        Context context = Context.of(CALL_STATE, state);
        try {
            return switch (method) {
                case "tools/list" -> list(params, context);
                case "tools/call" -> callTool(params, context);
                default -> throw new McpClientException("Upstream MCP " + method
                        + " is not supported by the Restlet MCP client yet (#1256)");
            };
        } catch (McpClientException e) {
            throw e;
        } catch (RuntimeException e) {
            Throwable cause = Exceptions.unwrap(e);
            throw new McpClientException("Upstream MCP " + method + " failed: "
                    + cause.getMessage(), cause);
        }
    }

    private JsonNode list(ObjectNode params, Context context) {
        JsonNode cursor = params.get("cursor");
        return result(started().tools()
                .cursor(cursor == null || cursor.isNull() ? null : cursor.asString())
                .meta(trace()).list().contextWrite(context).block(timeout));
    }

    private JsonNode callTool(ObjectNode params, Context context) {
        JsonNode capabilities = params.path("_meta")
                .path(McpStreamableHttpTransport.META_CLIENT_CAPABILITIES);
        if (capabilities.has("elicitation")) {
            throw new McpClientException("An upstream tool that may ask questions (mayElicit)"
                    + " is not supported by the Restlet MCP client yet (#1256)");
        }
        Map<String, Object> arguments = JSON.convertValue(params.path("arguments"), MAP);
        return result(started().tool(params.path("name").asString())
                .arguments(arguments == null ? Map.of() : arguments)
                .meta(trace()).call().contextWrite(context).block(timeout));
    }

    /** The W3C trace context of the current span, as the {@code _meta} of the request. */
    private static Map<String, Object> trace() {
        ObjectNode meta = JSON.createObjectNode();
        TelemetryBootstrap.get().getOpenTelemetry().getPropagators().getTextMapPropagator()
                .inject(OtelRestletBridge.currentContext(), meta, META_SETTER);
        Map<String, Object> carried = new LinkedHashMap<>();
        meta.properties().forEach(entry -> carried.put(entry.getKey(), entry.getValue().asString()));
        return carried;
    }

    private static JsonNode result(Object value) {
        if (value == null) {
            throw new McpClientException("Upstream MCP returned no result");
        }
        try {
            return JSON.valueToTree(value);
        } catch (IllegalArgumentException | JacksonException e) {
            throw new McpClientException("Cannot read the upstream MCP result", e);
        }
    }
}
