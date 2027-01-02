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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import org.restlet.Client;
import org.restlet.ext.mcp.McpProtocol;
import org.restlet.ext.mcp.McpTask;
import org.restlet.ext.mcp.McpTasksClient;
import io.modelcontextprotocol.modern.McpSchema;
import io.ikanos.engine.consumes.http.ConsumedAuthentication;
import io.ikanos.engine.consumes.oauth2.OAuth2TokenManager;
import io.ikanos.engine.consumes.oauth2.TokenUnavailableException;
import io.ikanos.engine.observability.OtelRestletBridge;
import io.ikanos.engine.util.McpClientCredentialsExtension;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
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
 * The upstream transport of a consumed MCP adapter, on Restlet's {@code org.restlet.ext.mcp}
 * client (#1256). It speaks the {@code 2026-07-28} revision only.
 *
 * <p>It serves {@code tools/list} and {@code tools/call}. A call's credential, rendered from its
 * own parameters, and the caller's trace context travel with the call as a Reactor context
 * ({@code contextWrite}), which Restlet hands to {@code setCallCustomizer} on the worker that sends
 * the request. What it serves and how it behaves:</p>
 * <ul>
 *   <li>A question of the upstream ({@code mayElicit}) is served: a call that declares
 *       {@code elicitation} declares it to the upstream, and each round, with the upstream's
 *       {@code requestState} and the answers, is one request.</li>
 *   <li>Upstream tasks are served through Restlet's {@code McpTasksClient}: a journaled call
 *       declares the {@code tasks} extension, the task it gets back is polled, answered and
 *       cancelled by Ikanos itself with {@code tasks/get}, {@code tasks/update} and
 *       {@code tasks/cancel}, each with the credential of its own call. The tasks client declares
 *       {@code elicitation} for every request it sends when it has a handler, so a tool that may
 *       ask goes through a second Restlet client, started on first use, whose handler never
 *       answers.</li>
 *   <li>The Restlet client is strict about a task: it needs its {@code status},
 *       {@code createdAt} and {@code lastUpdatedAt}, as the extension has them.</li>
 *   <li>Restlet words its own failures, and does not follow redirects.</li>
 * </ul>
 */
public final class RestletUpstreamTransport {

    /**
     * {@code _meta} key of the capabilities the client declares on a request (MCP 2026-07-28
     * requires it on every request). Empty unless the call declares its own, as
     * {@code UpstreamCall} does for the elicitation capability and the tasks extension.
     */
    static final String META_CLIENT_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities";

    /**
     * {@code _meta} key carrying the client's name and version, which MCP 2026-07-28 asks every
     * request to include (a SHOULD). Restlet's client sets none, so the call customizer adds it.
     */
    static final String META_CLIENT_INFO = "io.modelcontextprotocol/clientInfo";

    /** Name the client gives itself in {@value #META_CLIENT_INFO}. */
    static final String CLIENT_NAME = "ikanos";

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};
    private static final TextMapSetter<ObjectNode> META_SETTER =
            (carrier, key, value) -> carrier.put(key, value);

    /** The largest message either way: the engine's 10 MiB cap, as the default transport's. */
    static final int MAX_MESSAGE_BYTES =
            (int) io.ikanos.validation.BinarySize.DEFAULT_MAX_BINARY_SIZE_BYTES;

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
    /** The token manager of an {@code oauth2} adapter, or {@code null}. */
    private final OAuth2TokenManager tokens;
    private org.restlet.ext.mcp.McpClientAdapter restlet;
    private McpAsyncClient modern;
    private McpTasksClient tasks;
    /**
     * The start in flight, which the calls that come during it join, or {@code null}: they share
     * its outcome rather than each running a start of their own after it.
     */
    private CompletableFuture<McpAsyncClient> starting;
    /** Between {@link #open()} or {@link #start()} and {@link #stop()}: calls may connect. */
    private boolean open;
    /** The adapter whose tasks client declares {@code elicitation}, started on first use. */
    private volatile org.restlet.ext.mcp.McpClientAdapter askingRestlet;
    private volatile McpTasksClient askingTasks;
    /** Guards the start and the stop of the second adapter, apart from the transport's monitor. */
    private final Object askingLock = new Object();
    /**
     * Whether the transport is stopped, as {@link #stop()} left it: read under {@link #askingLock},
     * so a call that checked the transport was started, then raced a stop, starts no client that
     * nothing would stop.
     */
    private boolean stopped = true;
    /**
     * The definitions of the upstream's tools, read when a task call needs one, and kept: what a
     * task call takes from one, the arguments a tool mirrors in headers, is the tool's shape, as
     * the {@code outputSchema} that discovery caches at start. A tool the upstream does not list is
     * kept as absent. A call the upstream refuses with {@code HeaderMismatch} drops the tool's
     * entry, lists the tools again and is retried once, so a tool that gained or changed an
     * {@code x-mcp-header} annotation since is called with the headers it now asks for.
     */
    private final Map<String, Optional<McpSchema.Tool>> definitions = new ConcurrentHashMap<>();

    /**
     * @param client the Restlet connector, started by the adapter, not following redirects
     * @param endpoint the upstream's MCP endpoint
     * @param authentication the consumed authentication, or {@code null}
     * @param startTemplates what the credential's templates can read with no call: the bindings.
     *        Restlet probes {@code server/discover} when it starts, outside any call, and that
     *        request carries the credential only if these alone render it
     * @param tokens the token manager of an {@code oauth2} adapter (#260), or {@code null}
     * @param timeout the time limit of a request
     */
    public RestletUpstreamTransport(Client client, String endpoint,
            AuthenticationSpec authentication, Map<String, Object> startTemplates,
            OAuth2TokenManager tokens, Duration timeout) {
        this.client = client;
        this.tokens = tokens;
        this.endpoint = endpoint;
        this.authentication = authentication;
        this.startTemplates = startTemplates;
        this.timeout = timeout;
    }

    /** The upstream's endpoint, as resolved when the adapter was built. */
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
        synchronized (askingLock) {
            stopped = false;
        }
    }

    /**
     * Starts the Restlet client now, which probes {@code server/discover}: the connector must
     * already be started.
     *
     * @throws McpClientException when the upstream cannot be reached
     */
    public void start() {
        open();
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
                attempt.complete(started(newAdapter(false), attempt));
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
                tasks = adapter.getTasksClient();
                return modern;
            }
        }
        adapter.stop();
        throw new McpClientException("The Restlet MCP client for " + endpoint
                + " was stopped while it started");
    }

    /**
     * A started Restlet client. Its tasks client declares {@code elicitation} when it has an
     * elicitation handler, for every request it sends, so a call that may not ask goes through the
     * one without: the handler of the other never answers, as Ikanos passes the questions on
     * itself, and a result it leaves unanswered goes back as it is.
     */
    private org.restlet.ext.mcp.McpClientAdapter newAdapter(boolean asking) {
        org.restlet.ext.mcp.McpClientAdapter adapter =
                new org.restlet.ext.mcp.McpClientAdapter(connector(), endpoint);
        adapter.setProtocolVersion(McpProtocol.MODERN_VERSION);
        adapter.setRequestTimeout(timeout);
        // The engine's cap on a message, as the default transport's, not Restlet's 1 MiB
        adapter.setMaxMessageBytes(MAX_MESSAGE_BYTES);
        if (asking) {
            adapter.setFormElicitation(request -> Mono.empty());
        }
        adapter.setCallCustomizer((request, context) -> {
            CallState state = context.<CallState>getOrDefault(CALL_STATE, null);
            if (state == null) {
                // The probe of the start, which belongs to no call: only what the bindings fill
                boolean credential =
                        ConsumedAuthentication.canRender(authentication, startTemplates);
                if (credential) {
                    ConsumedAuthentication.apply(authentication, tokens, null, request,
                            endpoint, startTemplates);
                }
                completeMeta(request, credential);
                return;
            }
            ConsumedAuthentication.apply(state.withCredential() ? authentication : null,
                    tokens, null, request, endpoint, state.templates());
            completeMeta(request, state.withCredential());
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
            RuntimeException refused = authorizationFailure(e);
            if (refused != null) {
                throw refused;
            }
            Throwable cause = Exceptions.unwrap(e);
            throw new McpClientException("The Restlet MCP client cannot start on " + endpoint
                    + ": " + cause.getMessage(), cause);
        }
        return adapter;
    }

    /**
     * The tasks client that declares {@code elicitation}, from a second Restlet client started on
     * first use. Its start sends a request, so it runs under its own lock, not the transport's:
     * the other calls of the upstream do not wait for it. A stopped transport starts none.
     */
    private McpTasksClient askingTasks() {
        tasksStarted();
        synchronized (askingLock) {
            if (stopped) {
                throw new McpClientException("The Restlet MCP client for " + endpoint
                        + " is not started");
            }
            if (askingTasks == null) {
                org.restlet.ext.mcp.McpClientAdapter adapter = newAdapter(true);
                askingRestlet = adapter;
                askingTasks = adapter.getTasksClient();
            }
            return askingTasks;
        }
    }

    /**
     * What the Restlet client sends through: the adapter's connector, behind the client-side
     * filter of an {@code oauth2} adapter (#1218, #1220), which renews a refused token and sends
     * the request once more, and ends the call on {@code insufficient_scope}. Restlet's MCP client
     * takes a {@code Client}, not a {@code Restlet}, so the filter sits in a {@code Client} with
     * no connector of its own; each Restlet client of the transport gets one, over the same
     * connector and token manager.
     */
    private Client connector() {
        return tokens == null ? client : new AuthorizingClient(client, tokens);
    }

    /** A {@code Client} that sends through {@link McpAuthorizationFilter} to the connector. */
    static final class AuthorizingClient extends Client {

        private final Client next;
        private final org.restlet.Restlet filter;

        AuthorizingClient(Client next, OAuth2TokenManager tokens) {
            // No protocol: no connector of its own, the requests go to next
            super(next.getContext(), java.util.List.of());
            this.next = next;
            this.filter = new McpAuthorizationFilter(next, tokens);
        }

        @Override
        public boolean isStarted() {
            return next.isStarted();
        }

        @Override
        public synchronized void start() {
            // next is the adapter's to start
        }

        @Override
        public synchronized void stop() {
            // next is the adapter's to stop
        }

        @Override
        public void handle(org.restlet.Request request, org.restlet.Response response) {
            filter.handle(request, response);
        }
    }

    /**
     * The {@link TokenUnavailableException} or {@link InsufficientScopeException} in the cause
     * chain of {@code error}, which Restlet's client wraps when the filter or the credential
     * throws on its worker, or {@code null}.
     */
    static RuntimeException authorizationFailure(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof TokenUnavailableException
                    || cause instanceof InsufficientScopeException) {
                return (RuntimeException) cause;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return null;
    }

    /**
     * Completes the {@code _meta} of a request before the send, as Restlet 3.0.0-m4's client has
     * no setting for either: the client information ({@value #META_CLIENT_INFO}, {@code ikanos}
     * and the engine version) on every request, and, on a request that carries a credential
     * obtained with the {@code client_credentials} grant, the OAuth Client Credentials extension
     * (#1294) in {@code _meta["io.modelcontextprotocol/clientCapabilities"]}. A request without a
     * JSON-RPC {@code _meta}, such as a token request, is left as it is.
     *
     * @param request the request about to be sent
     * @param withCredential whether it carries the adapter's credential
     */
    void completeMeta(org.restlet.Request request, boolean withCredential) {
        if (request.getEntity() == null) {
            return;
        }
        String text = request.getEntityAsText();
        JsonNode body = text == null || text.isBlank() ? null : JSON.readTree(text);
        if (body instanceof ObjectNode message && message.path("params") instanceof ObjectNode params
                && params.path("_meta") instanceof ObjectNode meta) {
            if (!meta.has(META_CLIENT_INFO)) {
                meta.putObject(META_CLIENT_INFO).put("name", CLIENT_NAME)
                        .put("version", VersionHelper.getEngineVersion());
            }
            if (withCredential && McpClientCredentialsExtension.declaredBy(authentication)) {
                meta.withObjectProperty(META_CLIENT_CAPABILITIES).withObjectProperty("extensions")
                        .putObject(McpClientCredentialsExtension.EXTENSION_ID);
            }
            request.setEntity(new org.restlet.representation.StringRepresentation(
                    JSON.writeValueAsString(message), request.getEntity().getMediaType()));
        }
    }

    /** Stops the Restlet client; the connector is the adapter's to stop. */
    public synchronized void stop() {
        open = false;
        // A start in flight stops the adapter it started, as none is kept
        starting = null;
        synchronized (askingLock) {
            stopped = true;
            if (askingRestlet != null) {
                askingRestlet.stop();
                askingRestlet = null;
                askingTasks = null;
            }
        }
        if (restlet != null) {
            restlet.stop();
            restlet = null;
            modern = null;
            tasks = null;
        }
        definitions.clear();
    }

    /**
     * The tasks client of the started client, started now when no call started it yet: the start
     * runs outside the transport's monitor, which the start takes to keep its client.
     */
    private McpTasksClient tasksStarted() {
        connected();
        synchronized (this) {
            if (tasks == null) {
                throw new McpClientException("The Restlet MCP client for " + endpoint
                        + " is not started");
            }
            return tasks;
        }
    }

    /**
     * The events client (SEP-3415) of the started client, started now when no call started it
     * yet. Its requests belong to no call: they carry the credential only when the bindings alone
     * render it, as the start's {@code server/discover} probe does.
     */
    public org.restlet.ext.mcp.McpEventsClient eventsClient() {
        connected();
        synchronized (this) {
            if (restlet == null) {
                throw new McpClientException("The Restlet MCP client for " + endpoint
                        + " is not started");
            }
            return restlet.getEventsClient();
        }
    }

    /** {@link #call(String, String, ObjectNode, Map, boolean)} with the credential. */
    public JsonNode call(String method, String name, ObjectNode params,
            Map<String, Object> templates) {
        return call(method, name, params, templates, true);
    }

    /**
     * Sends one MCP request and returns its {@code result}.
     *
     * @param method the MCP method, e.g. {@code tools/call}
     * @param name the tool or task name, or {@code null}
     * @param params the request params (a {@code _meta} object is added)
     * @param templates parameters for credential templates (already merged with bindings)
     * @param withCredential {@code false} to send the request with no authentication
     * @return the JSON-RPC {@code result}
     * @throws McpClientException on transport, HTTP or JSON-RPC failure
     */
    public JsonNode call(String method, String name, ObjectNode params,
            Map<String, Object> templates, boolean withCredential) {
        CallState state = new CallState(templates, withCredential,
                io.opentelemetry.context.Context.current());
        Context context = Context.of(CALL_STATE, state);
        try {
            return switch (method) {
                case "tools/list" -> list(params, context);
                case "tools/call" -> callTool(params, context);
                case "tasks/get", "tasks/update", "tasks/cancel" -> task(method, params, context);
                default -> throw new McpClientException("Upstream MCP " + method
                        + " is not supported by the Restlet MCP client yet (#1256)");
            };
        } catch (RuntimeException e) {
            // A missing token or an insufficient scope keeps its type: the call answers them as
            // such, not as an upstream failure (UpstreamCall)
            RuntimeException refused = authorizationFailure(e);
            if (refused != null) {
                throw refused;
            }
            if (e instanceof McpClientException failure) {
                throw failure;
            }
            Throwable cause = Exceptions.unwrap(e);
            if (cause instanceof io.modelcontextprotocol.modern.McpException mcp
                    && mcp.error() != null
                    && Integer.valueOf(McpSchema.ErrorCodes.UNSUPPORTED_PROTOCOL_VERSION)
                            .equals(mcp.error().code())) {
                // The client already sent it once more when the upstream listed this version
                throw new McpClientException("Upstream MCP server at " + endpoint
                        + " does not support protocol " + McpProtocol.MODERN_VERSION + " ("
                        + mcp.error().message() + "). Only stateless upstreams are supported.",
                        cause);
            }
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
                .path(META_CLIENT_CAPABILITIES);
        Map<String, Object> arguments = JSON.convertValue(params.path("arguments"), MAP);
        if (capabilities.path("extensions").has(McpTask.EXTENSION_ID)) {
            return callToolAsTask(params, arguments, capabilities.has("elicitation"), context);
        }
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

    /**
     * One round of a {@code tools/call} the upstream may run as a task: the result is the tool's,
     * a question left unanswered, or a task, which Ikanos polls itself.
     */
    private JsonNode callToolAsTask(ObjectNode params, Map<String, Object> arguments,
            boolean asks, Context context) {
        String name = params.path("name").asString();
        JsonNode requestState = params.get("requestState");
        JsonNode responses = params.get("inputResponses");
        McpSchema.CallToolRequest request = new McpSchema.CallToolRequest(name,
                arguments == null ? Map.of() : arguments,
                responses != null && responses.isObject() ? JSON.convertValue(responses, MAP)
                        : null,
                requestState != null && requestState.isString() ? requestState.asString() : null,
                trace());
        McpTasksClient tasksClient = asks ? askingTasks() : tasksStarted();
        try {
            return result(tasksClient.callTool(request, definition(name, context))
                    .contextWrite(context).block(timeout));
        } catch (RuntimeException e) {
            if (!isHeaderMismatch(e)) {
                throw e;
            }
            // The definition kept may predate an x-mcp-header annotation of the tool: as the
            // Streamable HTTP transport asks of a client, list the tools again and retry once
            definitions.remove(name);
            return result(tasksClient.callTool(request, definition(name, context))
                    .contextWrite(context).block(timeout));
        }
    }

    /** Whether the upstream refused a request with {@code HeaderMismatch} ({@code -32020}). */
    static boolean isHeaderMismatch(Throwable error) {
        return Exceptions.unwrap(error) instanceof io.modelcontextprotocol.modern.McpException mcp
                && mcp.error() != null
                && Integer.valueOf(McpSchema.ErrorCodes.HEADER_MISMATCH).equals(mcp.error().code());
    }

    /** {@code tasks/get}, {@code tasks/update} and {@code tasks/cancel} of an upstream task. */
    private JsonNode task(String method, ObjectNode params, Context context) {
        String taskId = params.path("taskId").asString();
        McpTasksClient tasksClient = tasksStarted();
        return switch (method) {
            case "tasks/get" -> result(tasksClient.getTask(taskId).contextWrite(context)
                    .block(timeout).toFields());
            case "tasks/update" -> {
                Map<String, Object> responses =
                        JSON.convertValue(params.path("inputResponses"), MAP);
                tasksClient.updateTask(taskId, responses == null ? Map.of() : responses)
                        .contextWrite(context).block(timeout);
                yield JSON.createObjectNode();
            }
            default -> {
                tasksClient.cancelTask(taskId).contextWrite(context).block(timeout);
                yield JSON.createObjectNode();
            }
        };
    }

    /**
     * The definition of a tool, which the tasks client reads the {@code x-mcp-header} arguments
     * from: listed once, then kept until a call gets {@code HeaderMismatch}. A tool the upstream
     * does not list has none.
     */
    private McpSchema.Tool definition(String name, Context context) {
        Optional<McpSchema.Tool> known = definitions.get(name);
        if (known != null) {
            return known.orElse(null);
        }
        String cursor = null;
        Set<String> seen = new HashSet<>();
        for (int page = 0; page < McpClientAdapter.MAX_LIST_PAGES; page++) {
            McpSchema.ListToolsResult listed = connected().tools().cursor(cursor).meta(trace())
                    .list().contextWrite(context).block(timeout);
            if (listed == null || listed.tools() == null) {
                return null;
            }
            listed.tools().forEach(tool -> definitions.put(tool.name(), Optional.of(tool)));
            cursor = listed.nextCursor();
            if (definitions.containsKey(name) || cursor == null || !seen.add(cursor)) {
                break;
            }
        }
        return definitions.computeIfAbsent(name, ignored -> Optional.empty()).orElse(null);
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
