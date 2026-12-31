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

import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.restlet.Client;
import org.restlet.ext.mcp.McpProtocol;
import org.restlet.ext.mcp.McpTasksClient;
import io.modelcontextprotocol.modern.McpSchema;
import io.ikanos.engine.consumes.http.ConsumedAuthentication;
import io.ikanos.engine.consumes.oauth2.LiveCaller;
import io.ikanos.engine.consumes.oauth2.OAuth2TokenManager;
import io.ikanos.engine.consumes.oauth2.TokenUnavailableException;
import io.ikanos.engine.execution.StepOutcomes;
import io.ikanos.engine.observability.OtelRestletBridge;
import io.ikanos.engine.util.McpClientCredentialsExtension;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.modelcontextprotocol.modern.client.McpAsyncClient;
import io.opentelemetry.context.Scope;
import reactor.core.Exceptions;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The upstream transport of a consumed MCP adapter, on Restlet's {@code org.restlet.ext.mcp}
 * client (#1256): its lifecycle, its credentials and the revision it speaks. What each MCP method
 * sends is {@link UpstreamMethods}'.
 *
 * <p>The revision is {@code protocolVersion}'s: {@code 2026-07-28} ({@code modern}), the legacy
 * revisions ({@code legacy}, {@code 2025-11-25} and earlier, with an {@code initialize} handshake
 * and the session the server opens), or whichever the server speaks ({@code auto}: Restlet probes
 * {@code server/discover} and falls back to the handshake, remembering the era of the endpoint
 * until the process ends). A legacy session is kept by this transport; under durability {@code local}
 * or {@code distributed} its id is also kept in the store, one per consumed adapter, never per caller ({@link #SESSION_KEY}),
 * and offered when the client starts again, after a crash or on another replica: the upstream that
 * refuses it, or answers later that it expired, gets a new one. A session this transport opened
 * is ended by Restlet when it stops, so a graceful stop drops it from the store too.</p>
 *
 * <p>A call's credential, rendered from its own parameters, and the caller's trace context travel
 * with the call. In {@code 2026-07-28}, as a Reactor context ({@code contextWrite}), which Restlet
 * hands to {@code setCallCustomizer} on the worker that sends the request. A legacy request gets
 * no such context, so the legacy calls of a transport are sent one at a time, each bound to its
 * thread and to the threads that send for it, where the request customizer reads it
 * ({@link #legacy(CallState, Supplier)}).
 * What it serves and how it behaves:</p>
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
 *   <li>A legacy upstream serves tools, resources and prompts through Restlet's era-neutral
 *       methods: no task, no question, no progress, and no listing of resources or prompts.</li>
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

    /** {@code _meta} key of the revision, which every {@code 2026-07-28} request carries. */
    static final String META_PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion";

    /** Name the client gives itself in {@value #META_CLIENT_INFO}. */
    static final String CLIENT_NAME = "ikanos";

    /** The legacy revisions' error code of a resource that does not exist. */
    static final int LEGACY_RESOURCE_NOT_FOUND = -32002;

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final java.util.logging.Logger LOGGER =
            java.util.logging.Logger.getLogger(RestletUpstreamTransport.class.getName());

    /** The MCP Enterprise-Managed Authorization extension ({@code grant: jwtBearer}, #1611). */
    static final String ENTERPRISE_EXTENSION =
            "io.modelcontextprotocol/enterprise-managed-authorization";

    /** The largest message either way: the engine's 10 MiB cap, as the default transport's. */
    static final int MAX_MESSAGE_BYTES =
            (int) io.ikanos.validation.BinarySize.DEFAULT_MAX_BINARY_SIZE_BYTES;

    /** Reactor context key of the {@link CallState} of a call. */
    static final String CALL_STATE = "io.ikanos.mcp.call-state";

    /**
     * What a request takes from its call: the credential's parameters, the caller whose token
     * {@code propagation: exchange} trades (#1631), and the trace context. It lives as long as
     * the call.
     */
    record CallState(Map<String, Object> templates, boolean withCredential, LiveCaller caller,
            io.opentelemetry.context.Context telemetry) {
    }

    /**
     * A legacy call: its state, and whether it has ended, so nothing waits for its result. A thread
     * created during the call can outlive it and keep this object, but not the state, dropped a
     * delay after the call ended ({@link #end}).
     */
    private static final class LegacyCall {

        private volatile CallState state;
        private volatile boolean ended;

        LegacyCall(CallState state) {
            this.state = state;
        }

        void end(Duration keep) {
            ended = true;
            // Weak: a call that no thread kept goes at once, whatever its size
            WeakReference<LegacyCall> kept = new WeakReference<>(this);
            CompletableFuture.delayedExecutor(keep.toMillis(), TimeUnit.MILLISECONDS, Runnable::run)
                    .execute(() -> {
                        LegacyCall call = kept.get();
                        if (call != null) {
                            call.state = null;
                        }
                    });
        }
    }

    /** A legacy request that was not sent, as its thread belongs to no call in progress. */
    private static final class NoCallException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        NoCallException() {
            super("The request was not sent: no call in progress asks for it", null, false,
                    false);
        }
    }

    private final Client client;
    private final String endpoint;
    private final String namespace;
    private final AuthenticationSpec authentication;
    private final Map<String, Object> startTemplates;
    private final Duration timeout;
    /** The revision asked of Restlet: {@code MODERN_VERSION}, {@code VERSION} or {@code AUTO}. */
    private final String protocol;
    /** The token manager of an {@code oauth2} adapter, or {@code null}. */
    private final OAuth2TokenManager tokens;
    /** What each MCP method sends. */
    private final UpstreamMethods methods;
    private org.restlet.ext.mcp.McpClientAdapter restlet;
    /** The {@code 2026-07-28} client, or {@code null} when the upstream is a legacy one. */
    private McpAsyncClient modern;
    private McpTasksClient tasks;
    /**
     * The start in flight, which the calls that come during it join, or {@code null}: they share
     * its outcome rather than each running a start of their own after it.
     */
    private CompletableFuture<org.restlet.ext.mcp.McpClientAdapter> starting;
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
     * The words of the failure Restlet 3.0.0-m4 raises for a request whose caller-owned legacy
     * session expired ({@code RestletMcpClientTransport.exchange}: {@code "MCP session " + id +
     * " expired"}), which carries no type or status of its own.
     */
    static final String SESSION_EXPIRED_PREFIX = "MCP session ";
    static final String SESSION_EXPIRED_SUFFIX = " expired";

    /** The store entry of the upstream's legacy session: {@code id}. */
    static final String SESSION_KEY = "mcp/legacy-session";

    /** How long a legacy session id is kept in the store, unless the upstream drops it first. */
    static final Duration SESSION_TTL = Duration.ofHours(24);

    /** Where the legacy session id is kept under {@code local} or {@code distributed}, or null. */
    private volatile io.ikanos.engine.execution.ClientState sessions;
    /**
     * The stored session id the client was started with, which Restlet sends but never renews,
     * or {@code null} when the client opened its own (or none).
     */
    private volatile String ownedSession;
    /** The session id this transport last wrote to the store, or {@code null}. */
    private volatile String keptSession;

    /** Sends the legacy calls one at a time: a legacy request carries no context of its call. */
    private final ReentrantLock legacyLock = new ReentrantLock();
    /**
     * The legacy call of the current thread, which the request customizer reads, or none.
     *
     * <p>It relies on Restlet 3.0.0-m4 sending each request on a new thread, started by the one
     * that asks for it ({@code McpWorkers}, a virtual thread per task): the caller's, or the one of
     * the exchange it follows, for a reply or a handshake. To check again with 3.0.0-m5, which
     * also sends a request again after an expired session, and to drop once Restlet hands a legacy
     * request the context of its call.</p>
     */
    private final InheritableThreadLocal<LegacyCall> legacyCall = new InheritableThreadLocal<>();

    /**
     * A transport that speaks {@code 2026-07-28} only, for an unnamed namespace.
     *
     * @see #RestletUpstreamTransport(Client, String, String, AuthenticationSpec, Map,
     *      OAuth2TokenManager, Duration, String)
     */
    public RestletUpstreamTransport(Client client, String endpoint,
            AuthenticationSpec authentication, Map<String, Object> startTemplates,
            OAuth2TokenManager tokens, Duration timeout) {
        this(client, null, endpoint, authentication, startTemplates, tokens, timeout,
                McpProtocol.MODERN_VERSION);
    }

    /**
     * @param client the Restlet connector, started by the adapter, not following redirects
     * @param namespace the consumed namespace, which names the upstream in what is relayed from
     *        it, or {@code null}
     * @param endpoint the upstream's MCP endpoint
     * @param authentication the consumed authentication, or {@code null}
     * @param startTemplates what the credential's templates can read with no call: the bindings.
     *        Restlet probes {@code server/discover} (or sends {@code initialize} to a legacy
     *        upstream) when it starts, outside any call, and that request carries the credential
     *        only if these alone render it
     * @param tokens the token manager of an {@code oauth2} adapter (#260), or {@code null}
     * @param timeout the time limit of a request
     * @param protocol {@link McpProtocol#MODERN_VERSION}, {@link McpProtocol#VERSION} (legacy) or
     *        {@link McpProtocol#AUTO}
     */
    public RestletUpstreamTransport(Client client, String namespace, String endpoint,
            AuthenticationSpec authentication, Map<String, Object> startTemplates,
            OAuth2TokenManager tokens, Duration timeout, String protocol) {
        this.client = client;
        this.namespace = namespace;
        this.tokens = tokens;
        this.endpoint = endpoint;
        this.authentication = authentication;
        this.startTemplates = startTemplates;
        this.timeout = timeout;
        this.protocol = protocol;
        this.methods = new UpstreamMethods(this);
    }

    /** The upstream's endpoint, as resolved when the adapter was built. */
    public String getEndpoint() {
        return endpoint;
    }

    /** The consumed namespace, or {@code null}. */
    String namespace() {
        return namespace;
    }

    /** The time limit of a request. */
    Duration timeout() {
        return timeout;
    }

    /** What each MCP method sends, for the tests. */
    UpstreamMethods methods() {
        return methods;
    }

    /**
     * Keeps what is read of the upstream, its tool listing ({@link UpstreamMethods#keepIn}) and
     * its legacy session id, in the durability store. Called once by the adapter, under
     * durability {@code local} or {@code distributed}.
     *
     * @return this transport
     */
    RestletUpstreamTransport keepIn(io.ikanos.engine.execution.ClientState state) {
        methods.keepIn(state);
        this.sessions = state;
        return this;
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
     * Starts the Restlet client now, which probes {@code server/discover} (or sends
     * {@code initialize} to a legacy upstream): the connector must already be started.
     *
     * @throws McpClientException when the upstream cannot be reached
     */
    public void start() {
        open();
        connected();
    }

    /**
     * The started client, started now when no call started it yet. The start, a
     * {@code server/discover} probe or an {@code initialize} handshake bounded by the time limit of
     * a request, runs outside the transport's monitor, and the calls that come during it share it:
     * they all get its failure, at once, rather than each waiting for the one before to fail its
     * own. A start that fails is not kept: the next call tries again.
     */
    org.restlet.ext.mcp.McpClientAdapter connected() {
        CompletableFuture<org.restlet.ext.mcp.McpClientAdapter> attempt;
        boolean mine = false;
        synchronized (this) {
            if (!open) {
                throw new McpClientException("The Restlet MCP client for " + endpoint
                        + " is not started");
            }
            if (restlet != null) {
                return restlet;
            }
            if (starting == null) {
                starting = new CompletableFuture<>();
                mine = true;
            }
            attempt = starting;
        }
        if (mine) {
            try {
                attempt.complete(started(startClient(), attempt));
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
    private org.restlet.ext.mcp.McpClientAdapter started(
            org.restlet.ext.mcp.McpClientAdapter adapter,
            CompletableFuture<org.restlet.ext.mcp.McpClientAdapter> attempt) {
        synchronized (this) {
            if (starting == attempt) {
                starting = null;
                restlet = adapter;
                if (McpProtocol.MODERN_VERSION.equals(adapter.getNegotiatedVersion())) {
                    modern = adapter.getModernClient();
                    tasks = adapter.getTasksClient();
                }
                return adapter;
            }
        }
        // Stopped while it started: Restlet ends a session it opened, so no start may offer it
        String opened = ownedSession == null ? adapter.getLegacySessionId() : null;
        adapter.stop();
        dropSession(opened);
        ownedSession = null;
        throw new McpClientException("The Restlet MCP client for " + endpoint
                + " was stopped while it started");
    }

    /**
     * The {@code 2026-07-28} client, started now when no call started it yet, or {@code null} when
     * the upstream is a legacy one.
     */
    McpAsyncClient modern() {
        connected();
        synchronized (this) {
            return modern;
        }
    }

    /** Whether the upstream speaks a legacy revision, starting the client when no call did. */
    boolean isLegacy() {
        return modern() == null;
    }

    /** The revision spoken with the upstream, once started, or {@code null}. */
    synchronized String negotiatedVersion() {
        return restlet == null ? null : restlet.getNegotiatedVersion();
    }

    /**
     * A started Restlet client. Its tasks client declares {@code elicitation} when it has an
     * elicitation handler, for every request it sends, so a call that may not ask goes through the
     * one without: the handler of the other never answers, as Ikanos passes the questions on
     * itself, and a result it leaves unanswered goes back as it is. The asking client is only
     * started for a {@code 2026-07-28} upstream, so it speaks that revision.
     */
    private org.restlet.ext.mcp.McpClientAdapter newAdapter(boolean asking) {
        return newAdapter(asking, null);
    }

    /**
     * The client of the transport, started: offered the legacy session id the durability store
     * keeps, if any, and else opening its own, which the store then keeps. A start that fails
     * with the stored session starts once more without it (the upstream may have ended it, or
     * refuse a second {@code initialize} on it), unless it timed out, which a second start would
     * only repeat; the stored session is replaced only once a start without it succeeds, so an
     * upstream that is down does not cost the replicas their session.
     */
    private org.restlet.ext.mcp.McpClientAdapter startClient() {
        String stored = storedSession();
        if (stored != null) {
            try {
                org.restlet.ext.mcp.McpClientAdapter adapter = newAdapter(false, stored);
                if (McpProtocol.MODERN_VERSION.equals(adapter.getNegotiatedVersion())) {
                    // The upstream speaks 2026-07-28 now, which has no session
                    dropSession(stored);
                    ownedSession = null;
                } else {
                    ownedSession = stored;
                    keptSession = stored;
                }
                return adapter;
            } catch (McpClientException refused) {
                if (timedOut(refused)) {
                    throw refused;
                }
                LOGGER.fine(() -> "consumes '" + namespace + "': the upstream refused the kept"
                        + " legacy session; opening a new one");
            }
        }
        ownedSession = null;
        org.restlet.ext.mcp.McpClientAdapter adapter = newAdapter(false, null);
        if (!keepSession(adapter)) {
            dropSession(stored);
        }
        return adapter;
    }

    /** Whether {@code failure} comes from a request that timed out. */
    private static boolean timedOut(Throwable failure) {
        for (Throwable cause = failure; cause != null && cause.getCause() != cause;
                cause = cause.getCause()) {
            if (cause instanceof java.util.concurrent.TimeoutException
                    || cause instanceof java.net.SocketTimeoutException) {
                return true;
            }
        }
        return false;
    }

    /** The legacy session id the durability store keeps, or {@code null}. */
    private String storedSession() {
        io.ikanos.engine.execution.ClientState store = sessions;
        if (store == null || McpProtocol.MODERN_VERSION.equals(protocol)) {
            return null;
        }
        return store.readFresh(SESSION_KEY).map(entry -> entry.value().path("id").asString(null))
                .orElse(null);
    }

    /**
     * Keeps the session a legacy upstream opened for {@code adapter} in the store, unless it is
     * the one kept already.
     *
     * @return whether the adapter has a legacy session (kept now or before)
     */
    private boolean keepSession(org.restlet.ext.mcp.McpClientAdapter adapter) {
        io.ikanos.engine.execution.ClientState store = sessions;
        String id = adapter.getLegacySessionId();
        if (store == null || id == null
                || McpProtocol.MODERN_VERSION.equals(adapter.getNegotiatedVersion())) {
            return false;
        }
        if (!id.equals(keptSession)) {
            tools.jackson.databind.node.ObjectNode entry = JSON.createObjectNode();
            entry.put("id", id);
            if (store.write(SESSION_KEY, entry, SESSION_TTL)) {
                keptSession = id;
            }
        }
        return true;
    }

    /** Drops {@code id} from the store, unless another session replaced it there. */
    private void dropSession(String id) {
        if (id != null && id.equals(keptSession)) {
            keptSession = null;
        }
        io.ikanos.engine.execution.ClientState store = sessions;
        if (store != null && id != null && id.equals(store.readFresh(SESSION_KEY)
                .map(entry -> entry.value().path("id").asString(null)).orElse(null))) {
            store.delete(SESSION_KEY);
        }
    }

    /**
     * Whether {@code failure} says the stored session the client was started with expired:
     * Restlet fails such a request rather than opening a new session, as it does for its own.
     */
    private static boolean sessionExpired(Throwable failure, String owned) {
        String expired = SESSION_EXPIRED_PREFIX + owned + SESSION_EXPIRED_SUFFIX;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause.getMessage() != null && cause.getMessage().contains(expired)) {
                return true;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return false;
    }

    /** Writes the session the client now uses to the store, when Restlet renewed it. */
    private void renewedSession() {
        org.restlet.ext.mcp.McpClientAdapter current;
        synchronized (this) {
            current = restlet;
        }
        if (current != null && sessions != null) {
            keepSession(current);
        }
    }

    /**
     * Drops the stored session that expired and the client started with it, so the next call
     * starts a client that opens a new one.
     */
    private void renewSession(String owned) {
        dropSession(owned);
        org.restlet.ext.mcp.McpClientAdapter expired;
        synchronized (this) {
            if (!owned.equals(ownedSession) || restlet == null) {
                return;
            }
            expired = restlet;
            restlet = null;
            modern = null;
            tasks = null;
            ownedSession = null;
        }
        // A session the client did not open is never deleted by it
        expired.stop();
    }

    private org.restlet.ext.mcp.McpClientAdapter newAdapter(boolean asking, String session) {
        org.restlet.ext.mcp.McpClientAdapter adapter =
                new org.restlet.ext.mcp.McpClientAdapter(connector(), endpoint);
        adapter.setProtocolVersion(asking ? McpProtocol.MODERN_VERSION : protocol);
        // A legacy server may open a session on initialize: kept, sent, renewed when it expires
        // and deleted at stop. No effect on a 2026-07-28 server
        adapter.setLegacySessions(true);
        if (session != null) {
            // A session kept in the durability store: sent, never renewed nor deleted by Restlet
            adapter.setLegacySessionId(session);
        }
        adapter.setRequestTimeout(timeout);
        // The engine's cap on a message, as the default transport's, not Restlet's 1 MiB
        adapter.setMaxMessageBytes(MAX_MESSAGE_BYTES);
        if (asking) {
            adapter.setFormElicitation(request -> Mono.empty());
        }
        if (!asking && !McpProtocol.MODERN_VERSION.equals(protocol)) {
            // Only a client that may speak the legacy revision has legacy requests to customize
            adapter.setRequestCustomizer(this::customizeLegacy);
        }
        // Whoever starts the client, while it starts: its caller's token is kept no longer
        AtomicReference<LiveCaller> starter = new AtomicReference<>(exchangedCaller());
        adapter.setCallCustomizer((request, context) -> {
            CallState state = context.<CallState>getOrDefault(CALL_STATE, null);
            if (state == null) {
                // The probe of the start, which belongs to no call: only what the bindings fill
                LiveCaller.runAs(starter.get(), () -> applyStartCredential(request));
                return;
            }
            apply(request, state);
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
        } finally {
            starter.set(null);
        }
        return adapter;
    }

    /** The state of a call this thread makes. */
    CallState stateOf(Map<String, Object> templates, boolean withCredential) {
        return new CallState(templates, withCredential, exchangedCaller(),
                io.opentelemetry.context.Context.current());
    }

    /**
     * The caller of this thread when its token is exchanged for the upstream's
     * ({@code propagation: exchange}, never on a legacy upstream), or {@code null}: no other
     * upstream reads it.
     */
    private LiveCaller exchangedCaller() {
        return tokens != null && tokens.exchangesCallerToken() ? LiveCaller.current() : null;
    }

    /** What a request of a call gets: its credential, its {@code _meta} and its trace context. */
    private void apply(org.restlet.Request request, CallState state) {
        LiveCaller.runAs(state.caller(), () -> ConsumedAuthentication.apply(
                state.withCredential() ? authentication : null,
                tokens, null, request, endpoint, state.templates()));
        completeMeta(request, state.withCredential());
        try (Scope ignored = state.telemetry().makeCurrent()) {
            OtelRestletBridge.injectContext(request);
        }
    }

    /** What a request that belongs to no call gets: the credential the bindings alone render. */
    private void applyStartCredential(org.restlet.Request request) {
        boolean credential = ConsumedAuthentication.canRender(authentication, startTemplates);
        if (credential) {
            ConsumedAuthentication.apply(authentication, tokens, null, request, endpoint,
                    startTemplates);
        }
        completeMeta(request, credential);
    }

    /**
     * Restlet's request customizer, which runs before the call customizer on a
     * {@code 2026-07-28} request, and alone on a legacy one. A {@code 2026-07-28} request, which
     * names its revision in its {@code _meta}, is left to the call customizer. A legacy request
     * gets what its own legacy call carries ({@link #legacy}), or, outside a call (the
     * {@code initialize} handshake of the start, the deletion of the session at stop), the
     * credential the bindings alone render. What follows from a call may be sent after it ended,
     * and still gets its state: a reply to the server, or the handshake after an expired session.
     * The state is kept for twice the request timeout, enough for one handshake and what follows
     * it; a request sent later still gets what one outside a call does.
     * Any other request whose thread belongs to no call in progress is not sent: its caller has
     * stopped waiting for it, or it is the next call's, which {@link #legacy} then runs once more
     * from its own thread.
     */
    void customizeLegacy(org.restlet.Request request) {
        JsonNode message = message(request);
        if (message.path("params").path("_meta").has(META_PROTOCOL_VERSION)) {
            return;
        }
        LegacyCall call = legacyCall.get();
        if ((call == null || call.ended) && message.has("id") && message.has("method")
                && !"initialize".equals(message.path("method").asString(""))) {
            throw new NoCallException();
        }
        CallState state = call == null ? null : call.state;
        if (state == null) {
            applyStartCredential(request);
        } else {
            apply(request, state);
        }
    }

    /** The JSON-RPC message of {@code request}, or a missing node when it has none. */
    private static JsonNode message(org.restlet.Request request) {
        String text = request.getEntity() == null ? null : request.getEntityAsText();
        if (text == null || text.isBlank()) {
            return JSON.missingNode();
        }
        try {
            return JSON.readTree(text);
        } catch (RuntimeException notJson) {
            return JSON.missingNode();
        }
    }

    /**
     * Runs a legacy call with {@code state} where the request customizer reads it. The legacy
     * calls of a transport take turns, and each request keeps the credential and the trace context
     * of its own call, and so does the handshake Restlet sends again when the session expired.
     * A call the upstream did not take, as the stored session it was sent on had expired, is sent
     * once more, on a new session.
     */
    <T> T legacy(CallState state, Supplier<T> call) {
        legacyLock.lock();
        try {
            String owned = ownedSession;
            try {
                T result = boundOnce(state, call);
                if (owned == null) {
                    // Restlet renews a session it opened when it expires: keep the new one
                    renewedSession();
                }
                return result;
            } catch (RuntimeException e) {
                if (owned == null || !sessionExpired(e, owned)) {
                    throw e;
                }
                // The upstream did not take the request: sent once more, on a new session
                renewSession(owned);
                return boundOnce(state, call);
            }
        } finally {
            legacyLock.unlock();
        }
    }

    /**
     * Runs {@code call} bound to its state, and sends it once.
     *
     * <p>A call that comes during a new handshake waits for it, and Restlet then sends it from the
     * thread of the handshake, which belongs to the call before, or to none. The customizer refuses
     * it, so it runs once more, from its own thread now that the handshake is done.</p>
     */
    private <T> T boundOnce(CallState state, Supplier<T> call) {
        try {
            return bound(state, call);
        } catch (RuntimeException e) {
            if (!isNotSent(e)) {
                throw e;
            }
            return bound(state, call);
        }
    }

    /** Runs {@code call} with its state bound to this thread and to those started for it. */
    private <T> T bound(CallState state, Supplier<T> call) {
        LegacyCall current = new LegacyCall(state);
        legacyCall.set(current);
        try {
            return call.get();
        } finally {
            legacyCall.remove();
            current.end(timeout.multipliedBy(2));
        }
    }

    /** Whether {@code error} is, or comes from, a {@link NoCallException}. */
    private static boolean isNotSent(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof NoCallException) {
                return true;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return false;
    }

    /**
     * The tasks client that declares {@code elicitation}, from a second Restlet client started on
     * first use. Its start sends a request, so it runs under its own lock, not the transport's:
     * the other calls of the upstream do not wait for it. A stopped transport starts none.
     */
    McpTasksClient askingTasks() {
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
     * filter of an {@code oauth2} adapter (#1218, #1220, #1611), which gets another token when the
     * upstream refuses the one sent, and sends the request once more. Restlet's MCP client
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
     * (#1294), or with {@code jwtBearer} the Enterprise-Managed Authorization one (#1611), in
     * {@code _meta["io.modelcontextprotocol/clientCapabilities"]}. A request without a
     * JSON-RPC {@code _meta}, such as a token request or a legacy request, is left as it is.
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
            String extension = !withCredential ? null
                    : McpClientCredentialsExtension.declaredBy(authentication)
                            ? McpClientCredentialsExtension.EXTENSION_ID
                            : authentication instanceof ConsumedOAuth2AuthenticationSpec oauth2
                                    && oauth2.exchangesIdentity() ? ENTERPRISE_EXTENSION : null;
            if (extension != null) {
                meta.withObjectProperty(META_CLIENT_CAPABILITIES).withObjectProperty("extensions")
                        .putObject(extension);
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
            // Restlet ends a session the client opened when it stops: no other start may offer it
            String opened = ownedSession == null ? restlet.getLegacySessionId() : null;
            restlet.stop();
            dropSession(opened);
            ownedSession = null;
            restlet = null;
            modern = null;
            tasks = null;
        }
        methods.clear();
    }

    /**
     * The tasks client of the started client, started now when no call started it yet: the start
     * runs outside the transport's monitor, which the start takes to keep its client.
     */
    McpTasksClient tasksStarted() {
        connected();
        synchronized (this) {
            if (restlet != null && modern == null) {
                throw new McpClientException(legacyRefusal("runs no task"));
            }
            if (tasks == null) {
                throw new McpClientException("The Restlet MCP client for " + endpoint
                        + " is not started");
            }
            return tasks;
        }
    }

    /** Why a legacy upstream cannot serve something: {@code what} it does not do. */
    String legacyRefusal(String what) {
        return "Upstream MCP server at " + endpoint + " speaks the legacy revision "
                + negotiatedVersion() + ", which " + what + " (MCP " + McpProtocol.MODERN_VERSION
                + " only)";
    }

    /** Has the token of an {@code oauth2} adapter carry the scopes a tool declares (#1611). */
    void requireScopes(List<String> scopes) {
        if (tokens != null) {
            OAuth2TokenManager own = tokens.forCaller();
            own.require(own.owner(), scopes);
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
     * @param name the tool, resource, prompt or task name, or {@code null}
     * @param params the request params (a {@code _meta} object is added)
     * @param templates parameters for credential templates (already merged with bindings)
     * @param withCredential {@code false} to send the request with no authentication
     * @return the JSON-RPC {@code result}
     * @throws McpClientException on transport, HTTP or JSON-RPC failure; a read of a resource the
     *         upstream says does not exist with the {@code not-found} outcome
     */
    public JsonNode call(String method, String name, ObjectNode params,
            Map<String, Object> templates, boolean withCredential) {
        CallState state = stateOf(templates, withCredential);
        try {
            return methods.call(method, params, state);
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
            Integer code = errorCode(cause);
            if (Integer.valueOf(McpSchema.ErrorCodes.UNSUPPORTED_PROTOCOL_VERSION).equals(code)) {
                // The client already sent it once more when the upstream listed this version
                throw new McpClientException("Upstream MCP server at " + endpoint
                        + " does not support protocol " + McpProtocol.MODERN_VERSION + " ("
                        + cause.getMessage() + "). Declare protocolVersion: auto or legacy to"
                        + " reach a server of an earlier revision.", cause);
            }
            throw new McpClientException("Upstream MCP " + method + " failed: "
                    + cause.getMessage(), cause,
                    UpstreamMethods.RESOURCES_READ.equals(method) && isNotFound(code)
                            ? StepOutcomes.NOT_FOUND : StepOutcomes.FAILURE);
        }
    }

    /**
     * Whether a read failed with the error of a resource that does not exist: invalid params in
     * {@code 2026-07-28}, whose only param is the URI, or the legacy revisions' own code.
     */
    static boolean isNotFound(Integer code) {
        return code != null && (code == McpSchema.ErrorCodes.INVALID_PARAMS
                || code == LEGACY_RESOURCE_NOT_FOUND);
    }

    /**
     * The JSON-RPC error code of an upstream's error answer, in either era, or {@code null} for
     * any other failure.
     */
    static Integer errorCode(Throwable cause) {
        if (cause instanceof io.modelcontextprotocol.modern.McpException mcp) {
            return mcp.error() == null ? null : mcp.error().code();
        }
        if (cause instanceof io.modelcontextprotocol.spec.McpError legacy) {
            return legacy.getJsonRpcError() == null ? null : legacy.getJsonRpcError().code();
        }
        return null;
    }
}
