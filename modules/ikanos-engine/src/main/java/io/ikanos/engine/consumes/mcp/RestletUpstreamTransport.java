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

import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.restlet.Client;
import io.ikanos.engine.consumes.http.ConsumedAuthentication;
import io.ikanos.engine.observability.OtelRestletBridge;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.modern.client.McpAsyncClient;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapSetter;
import reactor.core.Exceptions;
import reactor.core.publisher.Mono;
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
 *   <li>A question of the upstream ({@code mayElicit}) is served: a call that declares
 *       {@code elicitation} declares it to the upstream, and each round, with the upstream's
 *       {@code requestState} and the answers, is one request. Upstream tasks are not served yet:
 *       the {@code tasks} extension that a journaled call declares is withheld, so a compliant
 *       upstream never starts a task for this client, and a task result that comes anyway fails
 *       the {@code tools/call} itself, as an unaccepted {@code resultType}.</li>
 *   <li>Restlet words its own failures, and does not follow redirects.</li>
 * </ul>
 */
public final class RestletUpstreamTransport implements UpstreamTransport {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};
    private static final TextMapSetter<ObjectNode> META_SETTER =
            (carrier, key, value) -> carrier.put(key, value);

    /** The largest message either way: the engine's 10 MiB cap, as the default transport's. */
    static final int MAX_MESSAGE_BYTES =
            (int) io.ikanos.engine.util.BinarySize.DEFAULT_MAX_BINARY_SIZE_BYTES;

    /** Reactor context key of the {@link CallState} of a call. */
    static final String CALL_STATE = "io.ikanos.mcp.call-state";

    /** What a request takes from its call: the credential's parameters, and the trace context. */
    record CallState(Map<String, Object> templates, boolean withCredential,
            io.opentelemetry.context.Context telemetry) {
    }

    private final Client client;
    private final String endpoint;
    private final AuthenticationSpec authentication;
    private final Map<String, Object> startTemplates;
    private final Duration timeout;
    private org.restlet.ext.mcp.McpClientAdapter restlet;
    private McpAsyncClient modern;
    /**
     * The start in flight, which the calls that come during it join, or {@code null}: they share
     * its outcome rather than each running a start of their own after it.
     */
    private CompletableFuture<McpAsyncClient> starting;
    /** Between {@link #open()} or {@link #start()} and {@link #stop()}: calls may connect. */
    private boolean open;

    /**
     * @param client the Restlet connector, started by the adapter, not following redirects
     * @param endpoint the upstream's MCP endpoint
     * @param authentication the consumed authentication, or {@code null}
     * @param startTemplates what the credential's templates can read with no call: the bindings.
     *        Restlet probes {@code server/discover} when it starts, outside any call, and that
     *        request carries the credential only if these alone render it
     * @param timeout the time limit of a request
     */
    public RestletUpstreamTransport(Client client, String endpoint,
            AuthenticationSpec authentication, Map<String, Object> startTemplates,
            Duration timeout) {
        this.client = client;
        this.endpoint = endpoint;
        this.authentication = authentication;
        this.startTemplates = startTemplates;
        this.timeout = timeout;
    }

    @Override
    public String getEndpoint() {
        return endpoint;
    }

    /**
     * Lets calls start the Restlet client, on the first one, with no request now: an upstream
     * with {@code discovery: off} may be unreachable when the capability starts. The connector
     * must already be started.
     */
    public synchronized void open() {
        open = true;
    }

    /**
     * Starts the Restlet client now, which probes {@code server/discover}: the connector must
     * already be started.
     *
     * @throws McpClientException when the upstream cannot be reached
     */
    public void start() {
        synchronized (this) {
            open = true;
        }
        connected();
    }

    /**
     * The started client, started now when no call started it yet. The start, a
     * {@code server/discover} probe bounded by the time limit of a request, runs outside the
     * transport's monitor, and the calls that come during it share it: they all get its failure,
     * at once, rather than each waiting for the one before to fail its own. A start that fails is
     * not kept: the next call tries again.
     */
    private McpAsyncClient connected() {
        CompletableFuture<McpAsyncClient> attempt;
        boolean mine = false;
        synchronized (this) {
            if (!open) {
                throw new McpClientException("The Restlet MCP client for " + endpoint
                        + " is not started");
            }
            if (modern != null) {
                return modern;
            }
            if (starting == null) {
                starting = new CompletableFuture<>();
                mine = true;
            }
            attempt = starting;
        }
        if (mine) {
            try {
                attempt.complete(started(newAdapter(), attempt));
            } catch (RuntimeException | Error e) {
                // Whatever ends the start ends the calls that joined it, never leaves them waiting
                synchronized (this) {
                    if (starting == attempt) {
                        starting = null;
                    }
                }
                attempt.completeExceptionally(e);
                throw e;
            }
        }
        try {
            return attempt.join();
        } catch (CompletionException e) {
            // The failure of the start this call joined, as its own caller got it
            throw e.getCause() instanceof RuntimeException failure ? failure : e;
        }
    }

    /**
     * Keeps a started adapter as the transport's client, unless {@link #stop()} came during its
     * start: then it is stopped, and the start fails.
     */
    private McpAsyncClient started(org.restlet.ext.mcp.McpClientAdapter adapter,
            CompletableFuture<McpAsyncClient> attempt) {
        synchronized (this) {
            if (starting == attempt) {
                starting = null;
                restlet = adapter;
                modern = adapter.getModernClient();
                return modern;
            }
        }
        adapter.stop();
        throw new McpClientException("The Restlet MCP client for " + endpoint
                + " was stopped while it started");
    }

    /** A started Restlet client. */
    private org.restlet.ext.mcp.McpClientAdapter newAdapter() {
        org.restlet.ext.mcp.McpClientAdapter adapter =
                new org.restlet.ext.mcp.McpClientAdapter(client, endpoint);
        adapter.setProtocolVersion(org.restlet.ext.mcp.McpProtocol.MODERN_VERSION);
        adapter.setRequestTimeout(timeout);
        // The engine's cap on a message, as the default transport's, not Restlet's 1 MiB
        adapter.setMaxMessageBytes(MAX_MESSAGE_BYTES);
        adapter.setCallCustomizer((request, context) -> {
            repeatable(request);
            CallState state = context.<CallState>getOrDefault(CALL_STATE, null);
            if (state == null) {
                // The probe of the start, which belongs to no call: only what the bindings fill
                if (ConsumedAuthentication.canRender(authentication, startTemplates)) {
                    ConsumedAuthentication.apply(authentication, null, request, endpoint,
                            startTemplates);
                }
                return;
            }
            ConsumedAuthentication.apply(state.withCredential() ? authentication : null,
                    null, request, endpoint, state.templates());
            try (Scope ignored = state.telemetry().makeCurrent()) {
                OtelRestletBridge.injectContext(request);
            }
        });
        try {
            adapter.start();
        } catch (RuntimeException e) {
            try {
                adapter.stop();
            } catch (RuntimeException stopFailure) {
                e.addSuppressed(stopFailure);
            }
            Throwable cause = Exceptions.unwrap(e);
            throw new McpClientException("The Restlet MCP client cannot start on " + endpoint
                    + ": " + cause.getMessage(), cause);
        }
        return adapter;
    }

    /**
     * Makes the entity of a request one that can be read again, before the credential is applied:
     * the signer of AWS Signature Version 4 hashes the body, and refuses a service other than S3,
     * or leaves an S3 body unsigned, when it is transient, as the one the Restlet MCP client sends.
     *
     * <p>TODO(Restlet M4, #1269): Restlet 3.0.0-m3 sends a {@code ByteArrayRepresentation}.
     * restlet-framework-java#1777 sends a repeatable entity: delete this method and its call.</p>
     */
    static void repeatable(org.restlet.Request request) {
        org.restlet.representation.Representation entity = request.getEntity();
        if (entity != null && entity.isAvailable() && entity.isTransient()) {
            try (java.io.InputStream in = entity.getStream()) {
                request.setEntity(new org.restlet.representation.StringRepresentation(
                        new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8),
                        entity.getMediaType()));
            } catch (java.io.IOException e) {
                throw new McpClientException("Upstream MCP request cannot be read: "
                        + e.getMessage(), e);
            }
        }
    }

    /** Stops the Restlet client; the connector is the adapter's to stop. */
    public synchronized void stop() {
        open = false;
        // A start in flight stops the adapter it started, as none is kept
        starting = null;
        if (restlet != null) {
            restlet.stop();
            restlet = null;
            modern = null;
        }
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
        return result(connected().tools()
                .cursor(cursor == null || cursor.isNull() ? null : cursor.asString())
                .meta(trace()).list().contextWrite(context).block(timeout));
    }

    /**
     * One round of {@code tools/call}: Ikanos drives the rounds itself, journaling each question
     * and passing it to its own caller, so the answers and the upstream's {@code requestState} come
     * in the params and an {@code input_required} result goes back as it is, not answered by a
     * handler of the Restlet client ({@code callOnce}).
     */
    private JsonNode callTool(ObjectNode params, Context context) {
        JsonNode capabilities = params.path("_meta")
                .path(McpStreamableHttpTransport.META_CLIENT_CAPABILITIES);
        Map<String, Object> arguments = JSON.convertValue(params.path("arguments"), MAP);
        McpAsyncClient.ToolSpec call = connected().tool(params.path("name").asString())
                .arguments(arguments == null ? Map.of() : arguments).meta(trace());
        JsonNode requestState = params.get("requestState");
        if (requestState != null && requestState.isString()) {
            call = call.requestState(requestState.asString());
        }
        JsonNode responses = params.get("inputResponses");
        if (responses != null && responses.isObject()) {
            call = call.inputResponses(JSON.convertValue(responses, MAP));
        }
        if (capabilities.has("elicitation")) {
            // Declares the capability to the upstream, for this call only; a round is never
            // answered here, so the handler is never run
            call = call.formElicitation(request -> Mono.error(new IllegalStateException(
                    "Ikanos answers the questions of an upstream itself, not the Restlet client")));
        }
        return result(call.callOnce().contextWrite(context).block(timeout));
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

    /** The result as it is on the wire: written by the SDK's own mapper, read by Ikanos's. */
    private static JsonNode result(Object value) {
        if (value == null) {
            throw new McpClientException("Upstream MCP returned no result");
        }
        try {
            return JSON.readTree(McpJsonDefaults.getMapper().writeValueAsString(value));
        } catch (IOException | IllegalArgumentException | JacksonException e) {
            throw new McpClientException("Cannot read the upstream MCP result", e);
        }
    }
}
