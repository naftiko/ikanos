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
package io.ikanos.engine.consumes.oauth2;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.Form;
import org.slf4j.MDC;
import io.ikanos.engine.consumes.http.ConsumedAuthentication;
import io.ikanos.engine.consumes.http.ConsumedOAuth2Checks;
import io.ikanos.engine.execution.ClientState;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.engine.util.Digests;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.http.ConsumedTokenExchangeSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Gets, caches and renews the access token of one consumed {@code oauth2} adapter (#260).
 *
 * <p>One manager per adapter, created with it and never shared. The token is fetched on first
 * use, not at start-up, so a capability starts while its token endpoint is down; a consumed MCP
 * adapter with {@code discovery: verify} is the exception, since its start-up {@code tools/list}
 * needs the token, and fails to start as it does when the server is unreachable. Calls that arrive
 * while a token request is in flight wait for its result: one token request at a time per adapter.
 * The token is renewed when less than {@code min(refreshBeforeExpiry, expires_in / 2)} remains;
 * without {@code expires_in}, it is kept until {@link #renew} is told it failed.</p>
 *
 * <p>After a failed token request, the next one waits 1 s, then 2, 4… up to 30 s, so a broken
 * endpoint is not flooded by an adapter with one identity (with {@code propagation: exchange},
 * below, each caller has a wait of its own). While the current token has not expired, calls keep getting it: a
 * renewal that fails inside the refresh margin costs nothing. Once it has expired, calls in that
 * window fail at once with a {@link TokenUnavailableException} carrying the remaining wait.</p>
 *
 * <p>With {@code propagation: exchange} (#1631), the manager of the adapter gets no token itself:
 * {@link #forCaller} gives one manager per caller, or fails when there is none. Each is this class
 * with its own token, lock, back-off and learnt scopes, so one caller neither gets nor waits for
 * another's. An authorization server that is down thus gets up to one request per caller in each
 * wait: a shared one would let the failure of one caller hold up the others. Its token is what the authorization server gives for the one the caller came with
 * ({@link LiveCaller}), which it reads for the time of the exchange and never keeps. It stays in
 * memory only, whatever the durability mode, until it or the caller's own expires, for the
 * {@link #MAX_CALLERS} most recent callers. A caller dropped past that bound during its exchange
 * gets another manager on its next call, so it may exchange its token twice at once; both results
 * are its own. The managers share only what discovery found.</p>
 *
 * <p>Credentials and every other field render from the capability's bindings only, never from call
 * parameters or the caller's claims: they are the same for every caller of the adapter. Tokens and
 * secrets stay in memory, and are never logged, traced or written to an error. The endpoint's
 * response body is never logged either, since some providers echo the submitted secret in
 * {@code error_description}; only the RFC 6749 {@code error} code is.</p>
 *
 * <p>The grants are {@code clientCredentials}; {@code refreshToken}; {@code jwtBearer} (below); and
 * {@code authorizationCode} (#1336), whose sign-in {@code ikanos auth login} did beforehand
 * ({@link OAuth2Login}), so here it is the {@code refreshToken} grant with the client and the
 * issuer of that sign-in, or its access token as is when the server issued no refresh token. This
 * class never opens a browser, registers a client or asks. A refresh starts
 * from the bound refresh token and keeps a rotated one in memory (and in the durability store,
 * below), never in the bind, warning the operator to update the bind. The client authenticates
 * with {@code clientSecretBasic},
 * {@code clientSecretPost}, {@code privateKeyJwt} (a JWT client assertion, RFC 7523, signed with
 * nimbus-jose-jwt for every token request) or {@code none} (a public client).</p>
 *
 * <p>{@code jwtBearer} (#1611) trades a grant of an enterprise identity provider for the token
 * ({@link IdentityProvider}). Its sign-in is that of {@code authorizationCode}, at the provider:
 * its refresh token is the one kept and rotated here, and only the provider gets it.</p>
 *
 * <p>Under a durability mode ({@link #keepIn}), the access token and a rotated refresh token are
 * kept in the durability store too, sealed (#1506): a restarted process starts from them under
 * {@code local} or {@code distributed} (the {@code memory} store ends with the process), and the
 * replicas sharing a {@code distributed} store share them. One replica at a time requests a token,
 * under a lease of the store; the others keep serving the valid token they have, or wait a moment
 * for the new one ({@link #SHARED_WAIT}). The entries are keyed by a digest of what the token is
 * for (grant, client, endpoint, scopes, resource), so a changed configuration never picks up a
 * token issued for the old one. Under {@code none}, everything stays in memory, as above.</p>
 *
 * <p>In every mode, a token request runs on a thread of its own ({@link #uninterrupted}), so a
 * cancelled call never loses the refresh token the answer carries (#1596). That call then fails
 * rather than reach the API.</p>
 *
 * <p>A rotating refresh token is good once: sent again, it makes some servers revoke every token
 * of the family (RFC 9700 §4.14.2). So with {@code refreshToken}, a replica of a
 * {@code distributed} store requests a token only under a lease the store granted, with the refresh
 * token it read there under it, which it marks as being sent first ({@link #reserve}). While the
 * store does not answer, no replica refreshes: each serves the token it has until it expires, then
 * throws {@link TokenUnavailableException}. A rotated token the store could not take is written
 * again until it is ({@link #saveLater}), before any other refresh, and a replica that takes the
 * lease over from one that was sending waits a moment for it ({@link #OUTCOME_WAIT}). Under
 * {@code local} this process alone spends the token, so once it has read or got it, it goes on
 * refreshing without the store; it only refuses to start from the bind when it cannot read
 * whether an earlier run rotated it. {@code clientCredentials} spends nothing, and goes on
 * without the store in every mode.</p>
 */
public final class OAuth2TokenManager {

    /** Shortest time between two renewals made after the API refused a token. */
    static final Duration MIN_RENEWAL_INTERVAL = Duration.ofSeconds(5);

    /** Longest wait between two token requests after failures. */
    static final Duration MAX_BACKOFF = Duration.ofSeconds(30);

    /** Longest token endpoint answer read, far above any real token response. */
    static final int MAX_RESPONSE_CHARS = 64 * 1024;

    /** The error codes that refuse the client itself, not its refresh token. */
    private static final Set<String> CLIENT_REFUSED =
            Set.of("invalid_client", "unauthorized_client");

    private static final String GRANT_CLIENT_CREDENTIALS = "client_credentials";

    private static final String GRANT_REFRESH_TOKEN = "refresh_token";

    private static final String GRANT_JWT_BEARER = "urn:ietf:params:oauth:grant-type:jwt-bearer";

    /** {@code client_assertion_type} of a JWT client assertion (RFC 7523 §2.2). */
    static final String JWT_BEARER_ASSERTION =
            "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";

    private static final String GRANT_TOKEN_EXCHANGE =
            "urn:ietf:params:oauth:grant-type:token-exchange";

    /** The RFC 8693 §3 identifiers of the two kinds of token an exchange asks for and accepts. */
    static final String ACCESS_TOKEN_TYPE = "urn:ietf:params:oauth:token-type:access_token";

    static final String JWT_TOKEN_TYPE = "urn:ietf:params:oauth:token-type:jwt";

    /** The error codes that refuse the caller's token, whatever the protocol of the exchange. */
    private static final Set<String> CALLER_REFUSED = Set.of("invalid_grant", "access_denied",
            "interaction_required", "consent_required", "login_required");

    /** The most callers whose token is kept at once: past that, the least recent is dropped. */
    static final int MAX_CALLERS = 1000;

    /** How long a token is kept when neither it nor the caller's says when it expires. */
    static final Duration UNDATED_EXCHANGE = Duration.ofMinutes(5);

    /** How often the expired tokens of callers who do not come back are dropped, at most. */
    private static final Duration PURGE_INTERVAL = Duration.ofSeconds(1);

    /** Lifetime of a client assertion, the SMART Backend Services maximum. */
    static final Duration ASSERTION_LIFETIME = Duration.ofMinutes(5);

    /**
     * How long a replica holds the lease to request a token for every replica, so how long one
     * that died blocks the others. It is renewed every third while held, so a slower token
     * endpoint is no concern; and a replica stopped for longer (a long GC pause) finds it lost
     * before it sends anything, or, if it was sending, gets {@link #OUTCOME_WAIT} more.
     */
    static final Duration REFRESH_LEASE = Duration.ofSeconds(10);

    /**
     * How long a replica waits for the token another replica is requesting: longer than
     * {@link #REFRESH_LEASE}, so it takes over from one that died rather than fail its call.
     */
    static final Duration SHARED_WAIT = Duration.ofSeconds(12);

    /**
     * How long a replica that took the lease over waits for the one that was sending the refresh
     * token to say what came of it, before it sends that token too: enough for a replica cut off
     * from the store to reach it again once it is back (it tries every {@link #SAVE_RETRY}, 3 s at
     * most each time) and write the token it got. It starts again each time that replica says it
     * is still sending ({@link #SENDING_RENEWAL}).
     */
    static final Duration OUTCOME_WAIT = Duration.ofSeconds(7);

    /**
     * How often a replica waiting for the token endpoint says it is still sending the refresh
     * token, for one that took the lease over meanwhile, as after an outage of the store.
     */
    static final Duration SENDING_RENEWAL = Duration.ofSeconds(2);

    /** How often a rotated refresh token the store could not take is written again. */
    static final Duration SAVE_RETRY = Duration.ofMillis(500);

    /**
     * The most spent refresh tokens remembered, as digests: far more rotations than one outage of
     * the store sees, so the one it still holds is always among them.
     */
    private static final int MAX_SPENT = 512;

    /** How long scopes the authorization server refused are not asked for again (#1611). */
    static final Duration REFUSED_SCOPES_WAIT = Duration.ofMinutes(5);

    /** The most scopes learnt beyond the configured ones: the challenges come from the API. */
    static final int MAX_LEARNT_SCOPES = 64;

    /** The most refused scope sets remembered; past that, no other is tried until one ends. */
    static final int MAX_REFUSED_SCOPE_SETS = 8;

    /** How often a waiting replica looks for that token. */
    static final Duration SHARED_POLL = Duration.ofMillis(100);

    private final String namespace;
    private final ConsumedOAuth2AuthenticationSpec spec;
    private final Map<String, Object> bindings;
    private final String resource;
    private final Restlet client;
    private final Clock clock;
    private final ReentrantLock lock = new ReentrantLock();

    /** Written under {@link #lock}; read without it by calls that can use a still-valid token. */
    private volatile Token current;
    /** Guarded by {@link #lock}: no token request before this instant after a failure. */
    private Instant retryAt = Instant.MIN;
    /** Guarded by {@link #lock}: when a refusal last made {@link #renew} ask for a token. */
    private Instant lastRenewal = Instant.MIN;
    /** Guarded by {@link #lock}: failures since the last token obtained. */
    private int failures;
    /** Guarded by {@link #lock}: where {@code jwtBearer} gets its grant, else {@code null}. */
    private IdentityProvider identityProvider;
    /** Guarded by {@link #lock}: sends the client's credentials. */
    private final ClientAuthenticator authenticator;
    /**
     * Guarded by {@link #lock}: the refresh token the authorization server rotated to, kept in
     * memory (#1219), and in the durability store too under {@link #keepIn}; {@code null} while
     * the bound one is still current.
     */
    private String rotatedRefreshToken;
    /**
     * Guarded by {@link #lock}: whether this process knows the current refresh token, having read
     * the store since it started or been given one. Until then, the bound one may be a spent one.
     */
    private boolean refreshTokenKnown;
    /**
     * Guarded by {@link #lock}: digests of the refresh tokens this process saw replaced, so an
     * older one in the store is told from a newer one another replica wrote.
     */
    private final LinkedHashSet<String> spent = new LinkedHashSet<>();
    /** The rotated refresh token the store has not taken yet, if any. */
    private final AtomicReference<Unsaved> unsaved = new AtomicReference<>();
    /** Whether a thread is writing {@link #unsaved}. */
    private final AtomicBoolean saving = new AtomicBoolean();
    /**
     * Guarded by {@link #lock}: whether the store's entry says this replica is sending the refresh
     * token.
     */
    private boolean reserved;
    /** Whether the call that waits for the token was interrupted, so waiting for one is vain. */
    private volatile boolean callerGone;
    /** Guarded by {@link #lock}: the lease that must still be held when the request is sent. */
    private ClientState.Lease refreshLease;
    /** Guarded by {@link #lock}: no waiting for another replica again before this instant. */
    private Instant waitAgainAt = Instant.MIN;
    /** Guarded by {@link #lock}: whether a refresh was refused for want of the store, and logged. */
    private boolean storeMissed;
    /** {@link #SHARED_WAIT}, shorter in tests. */
    private Duration sharedWait = SHARED_WAIT;
    /** {@link #OUTCOME_WAIT}, shorter in tests. */
    private Duration outcomeWait = OUTCOME_WAIT;
    /**
     * The last token the API refused, never served from the store again: the store keeps it until
     * a new token replaces it, which a failing token endpoint delays.
     */
    private volatile String refusedToken;
    /** Guarded by {@link #lock}: what discovery found, once (#1220); credentials stay bound to it. */
    private volatile TokenEndpointDiscovery.Discovered discovered;
    /** Guarded by {@link #lock}: the client authentication method chosen with discovery. */
    private String discoveredMethod;
    /**
     * The scopes requested beyond the configured ones: those a challenge or a tool asked for
     * (#1611). Written under {@link #lock}; immutable.
     */
    private volatile List<String> learntScopes = List.of();
    /**
     * Guarded by {@link #lock}: the learnt scopes {@link #widen} is asking for, else {@code null}.
     * While it is, the current token, which others go on using, does not stand for the new one.
     */
    private List<String> widening;
    /** Guarded by {@link #lock}: the scopes tools declare that a {@code lazy} adapter asks for. */
    private final Set<String> scopesAwaited = new LinkedHashSet<>();
    /** Guarded by {@link #lock}: what the server said it granted when no scope was requested. */
    private List<String> defaultScopes = List.of();
    /** Guarded by {@link #lock}: learnt scope sets the server refused, and until when. */
    private final Map<Set<String>, Instant> refusedScopes = new LinkedHashMap<>();
    private final TokenEndpointDiscovery discovery;
    /**
     * Where the tokens are kept for every replica, under a durability mode; {@code null} under
     * {@code none}. Set once, before the first token request.
     */
    private volatile ClientState state;
    /** Guarded by {@link #lock}: what the sign-in of {@code authorizationCode} left, once read. */
    private volatile OAuth2Login login;
    /** Whether tokens are sent: at once, or, when {@code lazy}, since the API answered 401. */
    private volatile boolean challenged;
    /** Written under {@link #lock}: the challenge that made a {@code lazy} adapter send tokens. */
    private volatile Map<String, String> challenge = Map.of();
    /** Whose token this manager keeps; {@code null} for the one that has a manager per caller. */
    private final CallerKey owner;
    /** When the caller's own token expires, or {@code null}: not known, or no caller. */
    private final Instant ownerExpiresAt;
    /** The manager this caller's belongs to, or {@code null}. */
    private final OAuth2TokenManager adapter;
    /**
     * Guarded by itself: the manager of each caller, least recently used first; {@code null} but
     * for the adapter's manager under {@code propagation: exchange}.
     */
    private final Map<CallerKey, OAuth2TokenManager> callers;
    /** Guarded by {@link #callers}: when expired tokens were last dropped. */
    private Instant lastPurge = Instant.MIN;
    /** What discovery found for any caller: the server's metadata, nothing of the caller's. */
    private volatile Server server;
    /** Guarded by {@link #lock}: the caller's token, only while it is being exchanged. */
    private String subjectToken;
    /** Guarded by {@link #lock}: the code of the last refusal of the caller's token, if any. */
    private String callerRefusal;
    /** The digest the stored entries are keyed by, once computed; the same on every call. */
    private volatile String storeScope;

    /**
     * @param namespace the consumed adapter's namespace
     * @param spec      the adapter's {@code oauth2} authentication
     * @param bindings  the capability's bindings, which the credential templates render from
     * @param resource  the RFC 8707 resource indicator sent in every token request, or
     *                  {@code null} to send none (HTTP adapters)
     * @param client    the adapter's own Restlet client, so the token request uses its trust store
     *                  and proxy settings
     */
    public OAuth2TokenManager(String namespace, ConsumedOAuth2AuthenticationSpec spec,
            Map<String, Object> bindings, String resource, Restlet client) {
        this(namespace, spec, bindings, resource, client, Clock.systemUTC());
    }

    /** Constructor with an injectable clock, for tests. */
    OAuth2TokenManager(String namespace, ConsumedOAuth2AuthenticationSpec spec,
            Map<String, Object> bindings, String resource, Restlet client, Clock clock) {
        this(namespace, spec, bindings, resource, client, clock, null);
    }

    /**
     * Constructor of an adapter that declares no {@code tokenEndpoint} (#1220): the first token
     * request asks {@code discovery} for it.
     */
    public OAuth2TokenManager(String namespace, ConsumedOAuth2AuthenticationSpec spec,
            Map<String, Object> bindings, String resource, Restlet client,
            TokenEndpointDiscovery discovery) {
        this(namespace, spec, bindings, resource, client, Clock.systemUTC(), discovery);
    }

    /** Constructor with an injectable clock and discovery, for tests. */
    OAuth2TokenManager(String namespace, ConsumedOAuth2AuthenticationSpec spec,
            Map<String, Object> bindings, String resource, Restlet client, Clock clock,
            TokenEndpointDiscovery discovery) {
        this(namespace, spec, bindings, resource, client, clock, discovery, null, null, null);
    }

    /** One caller's manager, of the adapter's under {@code propagation: exchange}. */
    private OAuth2TokenManager(OAuth2TokenManager adapter, CallerKey owner,
            Instant ownerExpiresAt) {
        this(adapter.namespace, adapter.spec, adapter.bindings, adapter.resource, adapter.client,
                adapter.clock, adapter.discovery, adapter, owner, ownerExpiresAt);
    }

    private OAuth2TokenManager(String namespace, ConsumedOAuth2AuthenticationSpec spec,
            Map<String, Object> bindings, String resource, Restlet client, Clock clock,
            TokenEndpointDiscovery discovery, OAuth2TokenManager adapter, CallerKey owner,
            Instant ownerExpiresAt) {
        this.adapter = adapter;
        this.owner = spec.exchangesCallerToken() ? owner : CallerKey.SERVICE;
        this.ownerExpiresAt = ownerExpiresAt;
        this.callers = this.owner == null ? new LinkedHashMap<>(16, 0.75f, true) : null;
        this.discovery = discovery;
        this.namespace = namespace;
        this.spec = spec;
        this.bindings = bindings == null ? Map.of() : Map.copyOf(bindings);
        this.resource = resource;
        this.client = client;
        this.clock = clock;
        this.authenticator = new ClientAuthenticator(namespace, spec, this.bindings);
        this.challenged = !spec.waitsForChallenge();
        exchangingAt(null);
    }

    /** @return the consumed adapter's namespace */
    public String getNamespace() {
        return namespace;
    }

    /** @return whether each caller has its own token ({@code propagation: exchange}) */
    public boolean exchangesCallerToken() {
        return spec.exchangesCallerToken();
    }

    /** @return whose token this manager hands out; {@code null} when only {@link #forCaller} does */
    public CallerKey owner() {
        return owner;
    }

    /**
     * The manager to ask for a token on this thread: this one under {@code propagation: service},
     * and that of the caller being served ({@link LiveCaller#current}) under {@code exchange}.
     *
     * @throws CallerTokenException when no caller is being served, or its token cannot be used;
     *                              the adapter's own identity is never used instead
     */
    public OAuth2TokenManager forCaller() {
        if (!spec.exchangesCallerToken()) {
            return this;
        }
        LiveCaller caller = liveCaller();
        CallerKey key = caller.key(spec.getScopes());
        if (callers == null) {
            if (!key.equals(owner)) {
                throw new CallerTokenException(namespace, CallerTokenException.NO_CALLER);
            }
            return this;
        }
        synchronized (callers) {
            Instant now = clock.instant();
            if (!now.isBefore(lastPurge.plus(PURGE_INTERVAL))) {
                lastPurge = now;
                callers.values().removeIf(held -> held.dropExpired(now));
            }
            OAuth2TokenManager own = callers.get(key);
            if (own == null) {
                own = new OAuth2TokenManager(this, key, caller.expiresAt());
                callers.put(key, own);
                if (callers.size() > MAX_CALLERS) {
                    callers.remove(callers.keySet().iterator().next());
                }
            }
            return own;
        }
    }

    /** The caller being served, with a token that can be exchanged now. */
    private LiveCaller liveCaller() {
        LiveCaller caller = LiveCaller.current();
        String reason = caller == null ? CallerTokenException.NO_CALLER
                : !caller.isIdentified() ? CallerTokenException.NO_IDENTITY
                : caller.isExpired(clock.instant()) ? CallerTokenException.EXPIRED : null;
        if (reason != null) {
            throw new CallerTokenException(namespace, reason);
        }
        return caller;
    }

    /**
     * Forgets this caller's token once it expired.
     *
     * @return whether the caller's own expired, so nothing of this manager is of use any more
     */
    private boolean dropExpired(Instant now) {
        if (ownerExpiresAt != null && !now.isBefore(ownerExpiresAt)) {
            return true;
        }
        // Not when it is being replaced: that thread has it
        if (current != null && !stillValid(now) && lock.tryLock()) {
            try {
                if (!stillValid(now)) {
                    current = null;
                }
            } finally {
                lock.unlock();
            }
        }
        return false;
    }

    /** @return how many callers have a manager, for tests */
    int callerCount() {
        synchronized (callers) {
            return callers.size();
        }
    }

    /**
     * Keeps the tokens in {@code state} too: the access token, and the refresh token the server
     * rotates to. Called once by the adapter, before the first token request, under a durability
     * mode; never under {@code none}. Without effect under {@code propagation: exchange}: a
     * caller's token never leaves the memory.
     *
     * @param state the adapter's client state, or {@code null} to keep everything in memory
     * @return this manager
     */
    public OAuth2TokenManager keepIn(ClientState state) {
        this.state = spec.exchangesCallerToken() ? null : state;
        return this;
    }

    /**
     * Sets how the identity provider of {@code grant: jwtBearer} is found (#1611). Called once by
     * the adapter, before the first token request.
     *
     * @param provider reads its metadata, or {@code null} when its endpoints are declared
     * @return this manager
     */
    public OAuth2TokenManager exchangingAt(TokenEndpointDiscovery provider) {
        this.identityProvider = spec.exchangesIdentity() && spec.signInSpec() != null
                ? new IdentityProvider(namespace, spec.signInSpec(), bindings, provider,
                        this::send) : null;
        return this;
    }

    /** Replaces {@link #SHARED_WAIT} and {@link #OUTCOME_WAIT}, for tests. */
    OAuth2TokenManager waiting(Duration shared, Duration outcome) {
        this.sharedWait = shared;
        this.outcomeWait = outcome;
        return this;
    }

    /**
     * @return the scopes this adapter requests: declared, of the login, or found by discovery, then
     *         those learnt from a challenge or a tool; never null
     */
    public List<String> requestedScopes() {
        return withLearnt(learntScopes);
    }

    private List<String> withLearnt(List<String> learnt) {
        List<String> configured = configuredScopes();
        if (learnt.isEmpty()) {
            return configured;
        }
        Set<String> scopes = new LinkedHashSet<>(configured);
        scopes.addAll(learnt);
        return List.copyOf(scopes);
    }

    private List<String> configuredScopes() {
        if (spec.getScopes() != null && !spec.getScopes().isEmpty()) {
            return spec.getScopes();
        }
        OAuth2Login signedIn = spec.usesLogin() ? login : null;
        if (signedIn != null && !signedIn.scopes().isEmpty()) {
            return signedIn.scopes();
        }
        TokenEndpointDiscovery.Discovered found = discovered;
        return found != null ? found.scopes() : List.of();
    }

    /**
     * @return whether calls go without a token: the adapter is {@code lazy} (#1611) and the API
     *         has answered none with {@code 401} since the capability started
     */
    public boolean awaitsChallenge() {
        return !challenged;
    }

    /** From now on calls carry a token: the API answered one without with {@code challenge}. */
    void challenged(Map<String, String> challenge) {
        lock.lock();
        try {
            if (!challenged) {
                this.challenge = Map.copyOf(challenge);
                challenged = true;
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * The first token of a {@code lazy} adapter, with the scopes of the tools called so far.
     *
     * @throws TokenUnavailableException when no token can be obtained now
     */
    String tokenAfterChallenge() {
        List<String> awaited;
        lock.lock();
        try {
            awaited = List.copyOf(scopesAwaited);
            scopesAwaited.clear();
        } finally {
            lock.unlock();
        }
        require(owner, awaited);
        return token(owner);
    }

    /**
     * Whether this adapter can get a token with more scopes on its own (#1611). Not with a user's
     * refresh token, whose scopes the user granted (RFC 6749 §6): that takes the user again.
     */
    private boolean stepsUp() {
        return spec.exchangesCallerToken()
                || ConsumedOAuth2AuthenticationSpec.GRANT_CLIENT_CREDENTIALS.equals(spec.getGrant())
                || spec.exchangesIdentity();
    }

    /**
     * A token with the scopes the API asked for in a {@code 403} with {@code insufficient_scope},
     * beside those requested so far (MCP authorization, "Step-Up Authorization Flow", #1611). The
     * token is shared, so the next calls send it too. The caller retries once with it.
     *
     * <p>One token request per scope set: a set whose token the API still refuses is not requested
     * again while that token holds, nor is one the authorization server refused, for
     * {@link #REFUSED_SCOPES_WAIT}. A refused step-up leaves the current token in use.</p>
     *
     * @param key   whose token: that of {@link #owner}
     * @param sent  the token the API found insufficient
     * @param asked the scopes of its challenge
     * @return the token to retry with, or {@code null} when there is none to be had, so the refusal
     *         is the caller's to answer
     * @throws TokenUnavailableException when the call was cancelled meanwhile
     */
    public String stepUp(CallerKey key, String sent, List<String> asked) {
        requireOwner(key);
        if (asked.isEmpty() || !stepsUp()) {
            return null;
        }
        lock.lock();
        try {
            if (carries(asked)) {
                Token held = current;
                // Requested with them already: by another call since, or in vain
                return held.value().equals(sent) ? null : unlessCancelled(held.value());
            }
            return widen(asked);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Has the token carry {@code scopes}, which a tool declares, before it is called (#1611). When
     * the authorization server refuses them, the call goes on with the current token: the API
     * decides.
     *
     * @throws TokenUnavailableException when the call was cancelled meanwhile
     */
    public void require(CallerKey key, List<String> scopes) {
        requireOwner(key);
        if (scopes == null || !stepsUp() || carries(scopes)) {
            return;
        }
        lock.lock();
        try {
            if (awaitsChallenge()) {
                scopesAwaited.addAll(scopes);
            } else if (current == null ? !requestedScopes().containsAll(scopes)
                    : !carries(scopes)) {
                widen(scopes);
            }
        } finally {
            lock.unlock();
        }
    }

    /** Whether the token in use was requested with {@code scopes}, not only the next one. */
    private boolean carries(List<String> scopes) {
        Token held = current;
        return held != null && withLearnt(held.learnt()).containsAll(scopes)
                && clock.instant().isBefore(held.expiresAt());
    }

    /**
     * Requests a token with {@code scopes} beside the ones requested so far, and keeps the current
     * one when that fails. Called with {@link #lock} held.
     *
     * @return the new token, or {@code null}
     */
    private String widen(List<String> scopes) {
        Instant now = clock.instant();
        if (current == null && configuredScopes().isEmpty()) {
            // Without any scope first: that tells which ones discovery finds or the server gives
            // by default, which naming others alone would drop
            try {
                obtain(now, refusedToken);
            } catch (TokenUnavailableException e) {
                if (Thread.currentThread().isInterrupted()) {
                    throw e;
                }
                return null;
            }
            if (requestedScopes().containsAll(scopes)) {
                return current == null ? null : current.value();
            }
        }
        Set<String> learnt = new LinkedHashSet<>(learntScopes);
        List<String> configured = configuredScopes();
        if (configured.isEmpty()) {
            // Requested none so far: naming some would drop the ones the server gives by default
            learnt.addAll(defaultScopes);
        }
        scopes.stream().filter(scope -> !configured.contains(scope)).forEach(learnt::add);
        refusedScopes.values().removeIf(until -> !now.isBefore(until));
        if (learnt.size() > MAX_LEARNT_SCOPES || refusedScopes.containsKey(learnt)
                || refusedScopes.size() >= MAX_REFUSED_SCOPE_SETS || now.isBefore(retryAt)) {
            return null;
        }
        List<String> before = learntScopes;
        Token held = current;
        learntScopes = List.copyOf(learnt);
        widening = learntScopes;
        try {
            return obtain(now, held == null ? refusedToken : held.value());
        } catch (TokenUnavailableException e) {
            if (current == held && e.getCause() instanceof TokenRequestFailure failure
                    && failure.refusesScopes) {
                refusedScopes.put(learnt, now.plus(REFUSED_SCOPES_WAIT));
            }
            if (Thread.currentThread().isInterrupted()) {
                throw e;
            }
            return null;
        } finally {
            widening = null;
            if (current == held) {
                learntScopes = before;
            }
        }
    }

    /**
     * Logs that the API refused the token for want of {@code asked}, and what can be done about
     * it: only the operator can, when this is called (#1611).
     */
    void reportInsufficientScope(List<String> asked) {
        logger().log(Level.WARNING, "consumes '" + namespace + "': the API refused the access token"
                + " with insufficient_scope; it asks for scopes " + asked + ", the adapter requests "
                + requestedScopes() + ". " + scopeAdvice(asked));
    }

    private String scopeAdvice(List<String> asked) {
        if (asked.isEmpty()) {
            return "The API does not say which: see its documentation";
        }
        if (spec.usesLogin()) {
            OAuth2Login signedIn = login;
            if (signedIn == null) {
                return "The user's login lacks them";
            }
            List<String> missing = asked.stream()
                    .filter(scope -> !signedIn.requestedScopes().contains(scope)
                            && !signedIn.scopes().contains(scope)).toList();
            // Asked for at the sign-in already: another one would change nothing
            return missing.isEmpty() ? "The user's sign-in at " + signedIn.issuer() + " asked for"
                    + " them already: the user, or the client, may not be given them"
                    : "Only the user can grant them: sign in again with "
                            + OAuth2Login.command(namespace, missing)
                            + (missing.stream().allMatch(OAuth2Login::isSafeToPaste) ? ""
                                    : ", adding a --scope for each one it leaves out");
        }
        return stepsUp() ? "The authorization server gave no token with them that the API accepts:"
                + " have them granted to the client"
                : "A refresh token carries only the scopes the user granted: bind one obtained with"
                        + " them, and declare them in scopes";
    }

    /**
     * The access token to send for {@code key}, fetched or renewed when needed.
     *
     * @param key whose token: that of {@link #owner}
     * @return the access token, never {@code null}
     * @throws TokenUnavailableException when no token can be obtained now
     */
    public String token(CallerKey key) {
        requireOwner(key);
        Token snapshot = current;
        Instant now = clock.instant();
        if (snapshot != null && now.isBefore(snapshot.renewAt())) {
            return snapshot.value();
        }
        // Another replica, or this process before a restart, may have a fresh one
        String refused = refusedToken;
        Token shared = state == null ? null : stored(false);
        if (shared != null && now.isBefore(shared.renewAt())
                && !shared.value().equals(refused)) {
            keep(shared, snapshot);
            return shared.value();
        }
        if (snapshot != null && now.isBefore(snapshot.expiresAt())) {
            // In the refresh margin: one call renews, the others keep the valid token rather
            // than wait for a token endpoint that may be slow or hanging
            if (!lock.tryLock()) {
                return snapshot.value();
            }
        } else {
            lock.lock();
        }
        try {
            now = clock.instant();
            Token renewed = current;
            if (renewed != null && now.isBefore(renewed.renewAt())) {
                return unlessCancelled(renewed.value());
            }
            return obtain(now, refusedToken);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Keeps a token read from the store as the current one, so this replica still has it to serve
     * when the store goes. Only if nothing changed since {@code before} was the current one: a
     * renewal in between may have put a newer token there, or had this one refused. Never waits:
     * the next call reads it again.
     */
    private void keep(Token shared, Token before) {
        if (!lock.tryLock()) {
            return;
        }
        try {
            if (current == before && !shared.value().equals(refusedToken)) {
                take(shared);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Renews the token after the API refused {@code failedToken}, unless another call already
     * renewed it, and returns the token to retry with.
     *
     * <p>A renewal driven by a refusal is made at most once every {@link #MIN_RENEWAL_INTERVAL}:
     * an upstream that refuses every token (a revoked client, a wrong audience or scope) would
     * otherwise cost one token request per call, each rotating a rotating refresh token. Within
     * the interval, nothing is renewed and the result is {@code null}: the refusal is the
     * caller's to answer.</p>
     *
     * @param key         whose token: that of {@link #owner}
     * @param failedToken the token the API refused
     * @return the token to retry with, or {@code null} when a refusal renewed the token less than
     *         {@link #MIN_RENEWAL_INTERVAL} ago, so no retry should be made
     * @throws TokenUnavailableException when no token can be obtained now
     */
    public String renew(CallerKey key, String failedToken) {
        requireOwner(key);
        lock.lock();
        try {
            if (current != null && !current.value().equals(failedToken)) {
                return unlessCancelled(current.value());
            }
            Instant now = clock.instant();
            // Another replica may have renewed it already
            Token shared = state == null ? null : stored(true);
            if (shared != null && !shared.value().equals(failedToken)
                    && now.isBefore(shared.expiresAt())) {
                take(shared);
                return unlessCancelled(shared.value());
            }
            if (now.isBefore(lastRenewal.plus(MIN_RENEWAL_INTERVAL))) {
                return null;
            }
            lastRenewal = now;
            current = null;
            refusedToken = failedToken;
            return obtain(now, failedToken);
        } finally {
            lock.unlock();
        }
    }

    private void requireOwner(CallerKey key) {
        if (owner == null || !owner.equals(key)) {
            throw new IllegalArgumentException("consumes '" + namespace
                    + "': the token asked for belongs to another caller");
        }
    }

    /**
     * A new token, requested here, or, under a durability mode, by whichever replica holds the
     * refresh lease. Called with {@link #lock} held.
     *
     * @param refused the token the API refused, never taken from the store again, or {@code null}
     */
    private String obtain(Instant now, String refused) {
        if (!spec.exchangesCallerToken()) {
            return uninterrupted(() -> state == null ? fetch(now) : obtainShared(now, refused));
        }
        LiveCaller caller = liveCaller();
        if (!caller.key(spec.getScopes()).equals(owner)) {
            throw new CallerTokenException(namespace, CallerTokenException.NO_CALLER);
        }
        subjectToken = caller.token();
        try {
            return uninterrupted(() -> fetch(now));
        } finally {
            subjectToken = null;
        }
    }

    /**
     * Runs {@code work} on a thread of its own and waits for it, whatever interrupts the caller,
     * such as a cancelled task: an interrupt would drop the answer that carries the next refresh
     * token, or the write that keeps it, after the server spent the old one. Only the waits for
     * another replica end once the caller is gone ({@link #callerGone}). Called with {@link #lock}
     * held, which {@code work} runs under.
     *
     * @throws TokenUnavailableException when the caller was interrupted meanwhile
     */
    private String uninterrupted(Supplier<String> work) {
        callerGone = false;
        Context restlet = Context.getCurrent();
        Map<String, String> logContext = MDC.getCopyOfContextMap();
        CompletableFuture<String> result = new CompletableFuture<>();
        Thread.ofVirtual().name("ikanos-token-refresh")
                .start(io.opentelemetry.context.Context.current().wrap(() -> {
                    Context.setCurrent(restlet);
                    if (logContext != null) {
                        MDC.setContextMap(logContext);
                    }
                    try {
                        result.complete(work.get());
                    } catch (Throwable e) {
                        result.completeExceptionally(e);
                    }
                }));
        try {
            while (true) {
                try {
                    String token = result.get();
                    if (callerGone) {
                        // Before the check below, which reads the flag that get() cleared
                        Thread.currentThread().interrupt();
                    }
                    return unlessCancelled(token);
                } catch (InterruptedException e) {
                    callerGone = true;
                }
            }
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Error error) {
                throw error;
            }
            // Only unchecked exceptions: the work declares none
            throw (RuntimeException) e.getCause();
        } finally {
            if (callerGone) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * The token for a call that waited for it, its own request or another call's. A call cancelled
     * meanwhile must not reach the API, which could run it and have its answer dropped: the token
     * stays for the next one. Leaves the interrupt flag set.
     */
    private String unlessCancelled(String token) {
        if (Thread.currentThread().isInterrupted()) {
            throw new TokenUnavailableException(namespace, 1);
        }
        return token;
    }

    /** {@link #obtain} under a durability mode. */
    private String obtainShared(Instant now, String refused) {
        Token shared = stored(true);
        if (usable(shared, refused, now)) {
            take(shared);
            return shared.value();
        }
        ClientState.Lease lease = state.tryLease(storeKey("oauth2/refresh/"), REFRESH_LEASE);
        if (lease == null) {
            return awaitShared(now, refused);
        }
        return fetchUnder(lease, now, refused);
    }

    /**
     * Requests a token under the refresh lease, unless the replica before just stored one.
     * Releases the lease, once a rotated refresh token is saved.
     */
    private String fetchUnder(ClientState.Lease lease, Instant now, String refused) {
        try {
            Token shared = stored(true);
            if (usable(shared, refused, now)) {
                take(shared);
                return shared.value();
            }
            if (!isRefreshGrant() || now.isBefore(retryAt)) {
                return fetch(now);
            }
            return state.isShared() ? refreshShared(lease, now, refused)
                    : refreshOwn(now, refused);
        } finally {
            if (unsaved.get() == null || !saveLater(lease)) {
                lease.close();
            }
        }
    }

    /**
     * Refreshes with a token no other process spends ({@code local}, {@code memory}): the store
     * is only needed to learn whether an earlier run rotated it.
     */
    private String refreshOwn(Instant now, String refused) {
        ClientState.Lookup found = state.lookUp(refreshTokenKey(), false);
        if (found.answered()) {
            adopt(found);
            refreshTokenKnown = true;
        } else if (!refreshTokenKnown) {
            return withoutStore(now, refused);
        }
        return fetch(now);
    }

    /**
     * Refreshes with a token every replica shares: only under a lease the store granted, with the
     * token read there under it, marked as being sent. Anything else could send a token another
     * replica already spent.
     */
    private String refreshShared(ClientState.Lease lease, Instant now, String refused) {
        ClientState.Lookup found = lease.confirmed() ? state.lookUp(refreshTokenKey(), false)
                : null;
        if (found == null || !found.answered()) {
            return withoutStore(now, refused);
        }
        Instant at = now;
        if (sentByAnother(found)) {
            found = awaitOutcome(found);
            at = clock.instant();
            Token shared = found.answered() ? stored(true) : null;
            if (usable(shared, refused, at)) {
                take(shared);
                return shared.value();
            }
        }
        if (!found.answered() || !reserve(lease, found)) {
            return withoutStore(at, refused);
        }
        refreshLease = lease;
        CountDownLatch answered = new CountDownLatch(1);
        if (reserved) {
            Thread.ofVirtual().name("ikanos-refresh-token-sending")
                    .start(() -> keepReservation(answered));
        }
        try {
            return fetch(at);
        } finally {
            answered.countDown();
            refreshLease = null;
            clearReservation();
        }
    }

    /**
     * What a call gets when the refresh needs the store and it does not answer, or another
     * replica is still sending the refresh token: the current token
     * while it is valid and the API did not refuse it. Called with {@link #lock} held.
     */
    private String withoutStore(Instant now, String refused) {
        if (servesCurrent(now) && !current.value().equals(refused)) {
            return current.value();
        }
        if (!storeMissed && state.isFailing()) {
            storeMissed = true;
            logger().log(Level.WARNING, "consumes '" + namespace + "': the access token expired "
                    + "or was refused, and it is not refreshed while the durability store does "
                    + "not answer: the refresh token may have been rotated since, and sending "
                    + "an old one could revoke it");
        }
        TelemetryBootstrap.get().getMetrics().recordOAuth2TokenRequest(namespace,
                grantLabel(), "backoff");
        throw new TokenUnavailableException(namespace, state.retryAfterSeconds());
    }

    /** Whether the entry says another process is sending the refresh token. */
    private boolean sentByAnother(ClientState.Lookup found) {
        String sender = sender(found);
        return sender != null && !sender.equals(state.owner());
    }

    private static String sender(ClientState.Lookup found) {
        return found.value() == null ? null : found.value().path("sending").asString(null);
    }

    /**
     * Waits for the replica that was sending the refresh token when it lost the lease to write
     * what it got: it may have been cut off from the store, or stopped, rather than dead. After
     * {@link #OUTCOME_WAIT} without a sign of it, it is taken for dead.
     *
     * @return the entry as last read, or an unanswered one when nothing may be sent: the store
     *         stopped answering, that replica is still at it after twice that wait, or the caller
     *         is gone
     */
    private ClientState.Lookup awaitOutcome(ClientState.Lookup found) {
        ClientState.Lookup last = found;
        long silent = outcomeWait.toMillis() / SHARED_POLL.toMillis();
        long left = silent;
        for (long poll = 0; poll < 2 * silent; poll++) {
            if (left-- == 0 || !last.answered() || !sentByAnother(last)) {
                return last;
            }
            if (callerGone || !pause()) {
                break;
            }
            ClientState.Lookup next = state.lookUp(refreshTokenKey(), false);
            if (next.version() != last.version()) {
                left = silent;
            }
            last = next;
        }
        return new ClientState.Lookup(false, null, 0);
    }

    /** Waits {@link #SHARED_POLL}; returns whether it was not interrupted. */
    private static boolean pause() {
        try {
            Thread.sleep(SHARED_POLL.toMillis());
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Writes that this replica is sending the refresh token, before it does: whoever takes the
     * lease over then knows the token in the store may be spent. Writes the token too when this
     * replica holds a newer one than the store.
     *
     * @return whether the store has it; if not, nothing may be sent
     */
    private boolean reserve(ClientState.Lease lease, ClientState.Lookup found) {
        ClientState.Lookup last = found;
        // A replica that lost the lease can write in between, what it got
        for (int attempt = 0; attempt < 3; attempt++) {
            if (!lease.held() || attempt > 0 && sentByAnother(last)) {
                // The one that has the lease now, or that is still at it: its mark must stay
                return false;
            }
            adopt(last);
            if (last.unreadable()) {
                // Sealed under another key: left as it is until there is a rotated one to write
                return true;
            }
            ClientState.Swap swap = state.swap(refreshTokenKey(), last.version(),
                    refreshTokenEntry(rotatedRefreshToken, state.owner()), null, false);
            if (!swap.answered()) {
                return false;
            }
            if (swap.version().isPresent()) {
                reserved = true;
                unsaved.set(null);
                storeMissed = false;
                return true;
            }
            last = state.lookUp(refreshTokenKey(), false);
            if (!last.answered()) {
                return false;
            }
        }
        return false;
    }

    /**
     * Writes again, until {@code answered}, that this replica is sending the refresh token: the
     * entry gets a new version, which a replica waiting for the outcome takes for a sign of life.
     * Waits on a failing store: nothing else waits for this thread.
     */
    private void keepReservation(CountDownLatch answered) {
        try {
            while (!answered.await(SENDING_RENEWAL.toMillis(), TimeUnit.MILLISECONDS)) {
                ClientState.Lookup found = state.lookUp(refreshTokenKey(), true);
                if (found.answered() && !state.owner().equals(sender(found))) {
                    return;
                }
                if (found.answered()) {
                    state.swap(refreshTokenKey(), found.version(), found.value(), null, true);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Writes that the refresh token is not being sent any more, when the request did not rotate
     * it. Not written when the store fails: another replica then waits a moment for nothing.
     */
    private void clearReservation() {
        // Again when keepReservation wrote in between
        for (int attempt = 0; reserved && attempt < 3; attempt++) {
            ClientState.Lookup found = state.lookUp(refreshTokenKey(), false);
            if (!state.owner().equals(sender(found))) {
                break;
            }
            ClientState.Swap swap = state.swap(refreshTokenKey(), found.version(),
                    refreshTokenEntry(rotatedRefreshToken, null), null, false);
            if (!swap.answered() || swap.version().isPresent()) {
                break;
            }
        }
        reserved = false;
    }

    /**
     * While another replica requests the token: the valid token this one has, else the one that
     * replica stores within {@link #SHARED_WAIT}, else the lease once it is free. Called with
     * {@link #lock} held.
     */
    private String awaitShared(Instant now, String refused) {
        if (servesCurrent(now) && !current.value().equals(refused)) {
            return current.value();
        }
        if (now.isBefore(waitAgainAt)) {
            // Queued behind a call that waited in vain: its answer is this one's too
            throw sharedTokenMissing();
        }
        long polls = sharedWait.toMillis() / SHARED_POLL.toMillis();
        for (long poll = 0; poll < polls; poll++) {
            if (callerGone || !pause()) {
                // The calls behind this one wait for themselves
                throw sharedTokenMissing();
            }
            Instant at = clock.instant();
            Token shared = stored(true);
            if (shared != null && !shared.value().equals(refused)
                    && at.isBefore(shared.expiresAt())) {
                take(shared);
                return shared.value();
            }
            ClientState.Lease lease = state.tryLease(storeKey("oauth2/refresh/"), REFRESH_LEASE);
            if (lease != null) {
                return fetchUnder(lease, at, refused);
            }
        }
        waitAgainAt = clock.instant().plusSeconds(1);
        throw sharedTokenMissing();
    }

    private TokenUnavailableException sharedTokenMissing() {
        TelemetryBootstrap.get().getMetrics().recordOAuth2TokenRequest(namespace,
                grantLabel(), "backoff");
        return new TokenUnavailableException(namespace, 1);
    }

    private static boolean usable(Token token, String refused, Instant now) {
        return token != null && !token.value().equals(refused) && now.isBefore(token.renewAt());
    }

    /**
     * Makes a token read from the store the current one, with the scopes another replica learnt.
     * Called with {@link #lock} held.
     */
    private void take(Token shared) {
        current = shared;
        learntScopes = shared.learnt();
        if (!shared.defaults().isEmpty()) {
            defaultScopes = shared.defaults();
        }
    }

    /**
     * The access token kept in the store, or {@code null}: also when it was requested without a
     * scope this replica has learnt since.
     *
     * @param fresh whether to read the store rather than the client state's short cache; then
     *              called with {@link #lock} held
     */
    private Token stored(boolean fresh) {
        String key = storeKey("oauth2/token/");
        java.util.Optional<ClientState.Entry> entry = fresh ? state.readFresh(key)
                : state.read(key);
        if (entry.isEmpty()) {
            return null;
        }
        JsonNode node = entry.get().value();
        String value = node.path("accessToken").asString(null);
        if (value == null || value.isBlank()) {
            return null;
        }
        List<String> learnt = BearerChallenge.scopes(node.path("learntScopes").asString(null),
                MAX_LEARNT_SCOPES);
        boolean enough = learnt.containsAll(learntScopes);
        if (fresh) {
            learnFrom(learnt);
        }
        if (!enough) {
            return null;
        }
        return new Token(value, instant(node.get("renewAt")), instant(node.get("expiresAt")),
                List.copyOf(learnt), BearerChallenge.scopes(
                        node.path("defaultScopes").asString(null), MAX_LEARNT_SCOPES));
    }

    /**
     * Adds what another replica learnt to what this one did, so that the next token serves both
     * rather than each replacing the other's. Called with {@link #lock} held.
     */
    private void learnFrom(List<String> others) {
        Set<String> all = new LinkedHashSet<>(learntScopes);
        all.addAll(others);
        if (all.size() <= MAX_LEARNT_SCOPES && !refusedScopes.containsKey(all)) {
            learntScopes = List.copyOf(all);
        }
    }

    private static Instant instant(JsonNode millis) {
        return millis == null || !millis.isIntegralNumber() ? Instant.MAX
                : Instant.ofEpochMilli(millis.asLong());
    }

    /** Keeps a new access token for every replica, until it expires. */
    private void share(Token token, Instant now) {
        if (state == null) {
            return;
        }
        ObjectNode node = IkanosMappers.json().createObjectNode();
        node.put("accessToken", token.value());
        if (!token.learnt().isEmpty()) {
            node.put("learntScopes", String.join(" ", token.learnt()));
        }
        if (!token.defaults().isEmpty()) {
            node.put("defaultScopes", String.join(" ", token.defaults()));
        }
        Duration ttl = null;
        if (!Instant.MAX.equals(token.expiresAt())) {
            node.put("renewAt", token.renewAt().toEpochMilli());
            node.put("expiresAt", token.expiresAt().toEpochMilli());
            ttl = Duration.between(now, token.expiresAt());
        }
        state.write(storeKey("oauth2/token/"), node, ttl);
    }

    private String refreshTokenKey() {
        return storeKey("oauth2/refresh-token/");
    }

    /**
     * Takes the refresh token kept in the store, unless this process knows it was spent: the one
     * it has is then newer. Called with {@link #lock} held.
     */
    private void adopt(ClientState.Lookup found) {
        String stored = storedRefreshToken(found);
        if (stored != null && !spent.contains(Digests.sha256Hex(stored))) {
            rotatedRefreshToken = stored;
        }
    }

    /**
     * The rotated refresh token of an entry, or {@code null}: none, the bound one still current,
     * or rotated from another bind, since the operator then gave a newer one, which wins.
     */
    private String storedRefreshToken(ClientState.Lookup found) {
        if (found.value() == null) {
            return null;
        }
        String stored = found.value().path("refreshToken").asString(null);
        String bound = boundRefreshTokenDigest();
        return stored != null && !stored.isBlank() && bound != null
                && bound.equals(found.value().path("bound").asString(null)) ? stored : null;
    }

    /**
     * The entry of the refresh token: the rotated one, or none while the bound one is current
     * (the store never holds that one), and which process is sending it, if any.
     */
    private ObjectNode refreshTokenEntry(String rotated, String sender) {
        ObjectNode node = IkanosMappers.json().createObjectNode();
        if (rotated != null) {
            node.put("refreshToken", rotated);
        }
        node.put("bound", boundRefreshTokenDigest());
        if (sender != null) {
            node.put("sending", sender);
        }
        return node;
    }

    /**
     * Keeps a rotated refresh token for every replica and the next start, never expiring, unless
     * the store holds a newer one.
     *
     * @param insist whether to wait on a failing store: for the background thread
     * @return whether the store has it, or a newer one
     */
    private boolean save(Unsaved token, boolean insist) {
        for (int attempt = 0; attempt < 3; attempt++) {
            ClientState.Lookup found = state.lookUp(refreshTokenKey(), insist);
            if (!found.answered()) {
                return false;
            }
            String stored = storedRefreshToken(found);
            if (stored != null && (stored.equals(token.value())
                    || !token.spent().contains(Digests.sha256Hex(stored)))) {
                return true;
            }
            ClientState.Swap swap = state.swap(refreshTokenKey(), found.version(),
                    refreshTokenEntry(token.value(), null), null, insist);
            if (!swap.answered()) {
                return false;
            }
            if (swap.version().isPresent()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Writes {@link #unsaved} in the background until the store takes it, then releases
     * {@code lease}: while it is held, or the entry says the token is being sent, no other replica
     * sends the one this token replaced. Ends with the capability.
     *
     * @param lease the lease to release then, or {@code null}
     * @return whether it took the lease over; not when it is already writing
     */
    private boolean saveLater(ClientState.Lease lease) {
        if (!saving.compareAndSet(false, true)) {
            return false;
        }
        Thread.ofVirtual().name("ikanos-refresh-token-save").start(() -> {
            try {
                Unsaved token;
                while ((token = unsaved.get()) != null && !state.isClosed()) {
                    if (save(token, true)) {
                        unsaved.compareAndSet(token, null);
                    } else {
                        Thread.sleep(SAVE_RETRY.toMillis());
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                if (lease != null) {
                    lease.close();
                }
                saving.set(false);
            }
            if (unsaved.get() != null && !state.isClosed()
                    && !Thread.currentThread().isInterrupted()) {
                // Another rotation came just as this thread ended
                saveLater(null);
            }
        });
        return true;
    }

    /** The digest of the bound refresh token, or {@code null} when it does not render. */
    private String boundRefreshTokenDigest() {
        try {
            return Digests.sha256Hex(signsIn() && !login().renews()
                    ? login().unrenewed() : boundRefreshToken());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * {@code prefix} followed by the digest of what the token is for: the grant, the client, the
     * endpoint, the scopes, the resource, the extra token request parameters and the bound refresh
     * token, rendered. Two configurations never share a token.
     */
    String storeKey(String prefix) {
        if (storeScope == null) {
            StringBuilder scope = new StringBuilder().append(spec.getGrant()).append('\n');
            scope.append(spec.usesLogin() ? clientId()
                    : renderedOrDeclared(spec.getClientId(), "client ID")).append('\n');
            scope.append(spec.getTokenEndpoint() == null ? "discovered:"
                    + (spec.usesLogin() ? login().issuer() : spec.getIssuer())
                    : renderedOrDeclared(spec.getTokenEndpoint(), "token endpoint")).append('\n');
            scope.append(spec.getScopes() == null ? "" : String.join(" ", spec.getScopes()))
                    .append('\n');
            scope.append(resource == null ? "" : resource).append('\n');
            if (spec.getTokenRequestParameters() != null) {
                new java.util.TreeMap<>(spec.getTokenRequestParameters()).forEach((name, value) ->
                        scope.append(name).append('=')
                                .append(renderedOrDeclared(value, "token request parameter"))
                                .append('\n'));
            }
            if (spec.exchangesIdentity()) {
                scope.append(renderedOrDeclared(spec.getIssuer(), "issuer")).append('\n');
            }
            if (spec.getRefreshToken() != null || signsIn()) {
                // The bind, not a rotated token: a new bind starts from a new entry
                scope.append(String.valueOf(boundRefreshTokenDigest()));
            }
            storeScope = Digests.sha256Hex(scope.toString()).substring(0, 32);
        }
        return prefix + storeScope;
    }

    private String renderedOrDeclared(String template, String what) {
        try {
            return render(template, what);
        } catch (RuntimeException e) {
            return String.valueOf(template);
        }
    }

    /**
     * Called with {@link #lock} held. While the current token has not expired, a failed or
     * backed-off renewal keeps serving it: an outage of the token endpoint during the refresh
     * margin does not stop the calls. {@link #renew} drops the current token first, so a token
     * the API refused is never served again.
     */
    private String fetch(Instant now) {
        if (now.isBefore(retryAt)) {
            if (servesCurrent(now)) {
                return current.value();
            }
            // Counted only when the call fails: a call served the valid token made no request
            TelemetryBootstrap.get().getMetrics().recordOAuth2TokenRequest(namespace,
                    grantLabel(), "backoff");
            throw callerRefusal != null ? new CallerTokenException(namespace, callerRefusal)
                    : new TokenUnavailableException(namespace, secondsUntil(now, retryAt));
        }
        try {
            Token token = requestAllowed(now);
            current = token;
            share(token, now);
            failures = 0;
            callerRefusal = null;
            retryAt = Instant.MIN;
            return token.value();
        } catch (TokenRequestFailure failure) {
            if (widening != null && failure.refusesScopes) {
                // The endpoint works, and the token in use stays: no wait before the next request
                logger().log(Level.WARNING, "consumes '" + namespace + "': " + failure.getMessage()
                        + ", asked for scopes " + requestedScopes() + "; the adapter goes on"
                        + " without the new ones");
                TokenUnavailableException refused = new TokenUnavailableException(namespace, 1);
                refused.initCause(failure);
                throw refused;
            }
            callerRefusal = failure.callerCode;
            failures++;
            long delay = Math.min(MAX_BACKOFF.toSeconds(), 1L << Math.min(failures - 1, 5));
            retryAt = now.plusSeconds(delay);
            logger().log(failure.level, "consumes '" + namespace + "': " + failure.getMessage()
                    + "; next token request in " + delay + " s");
            if (servesCurrent(now)) {
                return current.value();
            }
            TokenUnavailableException unavailable = callerRefusal != null
                    ? new CallerTokenException(namespace, callerRefusal)
                    : new TokenUnavailableException(namespace, delay);
            unavailable.initCause(failure);
            throw unavailable;
        }
    }

    /**
     * {@link #request}, and once more without the scopes nobody asked for now when the server
     * refuses them: those learnt since the start, as when they were withdrawn, for the configured
     * ones must go on working; or those another replica learnt, when {@link #widen} asks for more.
     */
    private Token requestAllowed(Instant now) throws TokenRequestFailure {
        try {
            return request(now);
        } catch (TokenRequestFailure failure) {
            List<String> needed = widening == null ? List.of() : widening;
            if (!failure.refusesScopes || learntScopes.equals(needed)) {
                throw failure;
            }
            logger().log(Level.WARNING, "consumes '" + namespace + "': " + failure.getMessage()
                    + ", asked for scopes " + requestedScopes() + "; asking again with "
                    + withLearnt(needed));
            refusedScopes.put(new LinkedHashSet<>(learntScopes), now.plus(REFUSED_SCOPES_WAIT));
            learntScopes = needed;
            return request(now);
        }
    }

    /**
     * Whether the current token can answer in place of a new one: not when the new one is for more
     * scopes. Called with {@link #lock} held.
     */
    private boolean servesCurrent(Instant now) {
        return widening == null && stillValid(now);
    }

    /** Called with {@link #lock} held. */
    private boolean stillValid(Instant now) {
        return current != null && now.isBefore(current.expiresAt());
    }

    private static long secondsUntil(Instant now, Instant then) {
        long millis = Duration.between(now, then).toMillis();
        return Math.max(1, (millis + 999) / 1000);
    }

    /** One token, for one request or, with {@code jwtBearer}, those of the exchange before it. */
    private Token request(Instant now) throws TokenRequestFailure {
        if (spec.usesLogin() && !login().renews()) {
            return signedInToken(now);
        }
        String outcome = "error";
        try {
            String endpoint = tokenEndpoint();
            IdentityProvider.Grant grant = identityProvider == null ? null
                    : identityProvider.grant(login(), !login().renews() ? null
                            : rotatedRefreshToken != null ? rotatedRefreshToken
                                    : boundRefreshToken(),
                            this::rotate, render(spec.getIssuer(), "issuer"), resource(),
                            requestedScopes(), now);
            Token token = send(endpoint, () -> buildRequest(endpoint, grant, now), this::refusal,
                    body -> parse(body, now));
            outcome = "ok";
            return token;
        } catch (RuntimeException e) {
            // As in send: the class only, never a value
            throw new TokenRequestFailure(Level.WARNING,
                    "the token request failed (" + e.getClass().getSimpleName() + ")");
        } finally {
            TelemetryBootstrap.get().getMetrics().recordOAuth2TokenRequest(namespace,
                    grantLabel(), outcome);
        }
    }

    /** The token endpoint, found by discovery or declared. */
    private String tokenEndpoint() throws TokenRequestFailure {
        String endpoint = discover();
        if (endpoint != null) {
            return endpoint;
        }
        try {
            return render(spec.getTokenEndpoint(), "token endpoint");
        } catch (RuntimeException e) {
            throw new TokenRequestFailure(Level.SEVERE, "the token endpoint could not be rendered"
                    + " from the bindings");
        }
    }

    /** Sends one request to a token endpoint; never logs or keeps the response body. */
    private <T> T send(String endpoint, Supplier<Request> build, IdentityProvider.Refusal refusal,
            IdentityProvider.Answer<T> read) throws TokenRequestFailure {
        TelemetryBootstrap telemetry = TelemetryBootstrap.get();
        Span span = telemetry.startClientSpan("POST", endpoint, namespace);
        span.setAttribute("ikanos.oauth2.grant", grantLabel());
        try {
            Request request = build.get();
            if (refreshLease != null && !refreshLease.held()) {
                // Another replica may be sending this refresh token by now
                throw new TokenRequestFailure(Level.WARNING, "the lease to refresh the token was "
                        + "lost before the request was sent");
            }
            Response response = client.handle(request);
            int status = response.getStatus() != null ? response.getStatus().getCode() : 0;
            if (status > 0) {
                span.setAttribute(TelemetryBootstrap.ATTR_HTTP_STATUS_CODE, (long) status);
            }
            String body = ClientAuthenticator.readBody(response);
            if (status < 200 || status >= 300) {
                throw refusal.of(status, body);
            }
            return read.of(body);
        } catch (TokenRequestFailure failure) {
            span.setStatus(StatusCode.ERROR, failure.getMessage());
            throw failure;
        } catch (RuntimeException e) {
            // A rendering or transport problem: report the class only, never a value
            span.setStatus(StatusCode.ERROR, e.getClass().getSimpleName());
            throw new TokenRequestFailure(Level.WARNING,
                    "the token request failed (" + e.getClass().getSimpleName() + ")");
        } finally {
            TelemetryBootstrap.endSpan(span);
        }
    }

    /** The grant as metrics and spans name it. */
    private String grantLabel() {
        return !spec.exchangesCallerToken() ? spec.getGrant()
                : onBehalfOf() ? "onBehalfOf" : "tokenExchange";
    }

    /** Whether the caller's token is exchanged by the flow of Microsoft Entra ID. */
    private boolean onBehalfOf() {
        return spec.exchangesCallerToken() && ConsumedTokenExchangeSpec.ENTRA_ON_BEHALF_OF
                .equals(spec.effectiveTokenExchange().effectiveProtocol());
    }

    /**
     * The fields that trade the caller's token: RFC 8693 §2.1, or those of the on-behalf-of flow
     * of Microsoft Entra ID, which are RFC 7523's with {@code requested_token_use}.
     */
    private void addSubject(Form form) {
        if (subjectToken == null) {
            throw new IllegalStateException("no caller to exchange the token of");
        }
        if (onBehalfOf()) {
            form.add("assertion", subjectToken);
            form.add("requested_token_use", "on_behalf_of");
            return;
        }
        ConsumedTokenExchangeSpec exchange = spec.effectiveTokenExchange();
        form.add("subject_token", subjectToken);
        form.add("subject_token_type", ACCESS_TOKEN_TYPE);
        form.add("requested_token_type", ConsumedTokenExchangeSpec.JWT
                .equals(exchange.getRequestedTokenType()) ? JWT_TOKEN_TYPE : ACCESS_TOKEN_TYPE);
        if (exchange.getAudience() != null) {
            form.add("audience", render(exchange.getAudience(), "token exchange audience"));
        }
    }

    private Request buildRequest(String endpoint, IdentityProvider.Grant grant, Instant now) {
        String clientId = clientId();
        String method = discoveredMethod != null ? discoveredMethod
                : spec.effectiveClientAuthentication();
        Form form = new Form();
        boolean refresh = grant == null && isRefreshGrant();
        form.add("grant_type", grant != null || onBehalfOf() ? GRANT_JWT_BEARER
                : spec.exchangesCallerToken() ? GRANT_TOKEN_EXCHANGE
                : refresh ? GRANT_REFRESH_TOKEN : GRANT_CLIENT_CREDENTIALS);
        if (grant != null) {
            form.add("assertion", grant.assertion());
        }
        if (spec.exchangesCallerToken()) {
            addSubject(form);
        }
        if (refresh) {
            form.add("refresh_token", rotatedRefreshToken != null ? rotatedRefreshToken
                    : boundRefreshToken());
        }
        // Left out after a sign-in: the refresh then keeps the scopes the user granted (RFC 6749
        // §6), which may be fewer than the ones requested, and naming others would fail it
        boolean asksScopes = !spec.usesLogin();
        // The identity provider may have allowed fewer than asked for: more would be refused
        List<String> scopes = grant != null ? grant.scopes() : requestedScopes();
        if (asksScopes && !scopes.isEmpty()) {
            form.add("scope", String.join(" ", scopes));
        }
        String target = resource();
        if (target != null) {
            form.add("resource", target);
        }
        if (spec.getTokenRequestParameters() != null) {
            spec.getTokenRequestParameters().forEach((name, value) ->
                    form.add(name, render(value, "token request parameter '" + name + "'")));
        }

        boolean sendsSecret = ConsumedOAuth2AuthenticationSpec.CLIENT_SECRET_POST.equals(method)
                || ConsumedOAuth2AuthenticationSpec.CLIENT_SECRET_BASIC.equals(method);
        return authenticator.tokenRequest(endpoint, form, method, clientId,
                sendsSecret ? clientSecret() : null, now);
    }

    /** A new client assertion (#1102). Called with {@link #lock} held. */
    String assertion(String clientId, String endpoint, Instant now) {
        return authenticator.assertion(clientId, endpoint, now);
    }

    /** What the user's sign-in left in the bind, read once. Called with {@link #lock} held. */
    private OAuth2Login login() {
        if (login == null) {
            login = OAuth2Login.parse(render(spec.getLogin(), "login"));
        }
        return login;
    }

    private String clientId() {
        return spec.usesLogin() ? login().clientId() : render(spec.getClientId(), "client ID");
    }

    /** The declared secret, or the one of a client registered at sign-in. */
    private String clientSecret() {
        return spec.getClientSecret() == null && spec.usesLogin() ? login().clientSecret()
                : render(spec.getClientSecret(), "client secret");
    }

    /** The refresh token the grant starts from, before any rotation. */
    private String boundRefreshToken() {
        return signsIn() ? login().refreshToken()
                : render(spec.getRefreshToken(), "refresh token");
    }

    /**
     * The resource indicator: the declared one; else the one the user signed in for; else the
     * origin when the server's metadata names that; else the endpoint's canonical URI.
     */
    private String resource() {
        if (onBehalfOf()) {
            // The scopes name the API
            return null;
        }
        String target = spec.exchangesCallerToken() ? spec.effectiveTokenExchange().getResource()
                : null;
        if (target != null) {
            return render(target, "token exchange resource");
        }
        if (spec.getResource() != null) {
            return resource;
        }
        if (spec.usesLogin() && login().resource() != null) {
            return login().resource();
        }
        if (spec.exchangesIdentity() && discovered != null && discovered.published() != null) {
            // Unchanged: the identity provider compares it as text (ID-JAG draft §4.3)
            return discovered.published();
        }
        return discovered != null && discovered.resource() != null ? discovered.resource()
                : resource;
    }

    /**
     * The access token of a sign-in whose server issued no refresh token: good until it expires
     * or the API refuses it, then only the user can get another.
     */
    private Token signedInToken(Instant now) throws TokenRequestFailure {
        OAuth2Login kept = login();
        Instant expiresAt = kept.accessTokenExpiresAt() == null ? Instant.MAX
                : Instant.ofEpochSecond(kept.accessTokenExpiresAt());
        boolean refused = kept.accessToken().equals(refusedToken);
        if (refused || !now.isBefore(expiresAt)) {
            throw new TokenRequestFailure(Level.SEVERE, "the access token of its login at "
                    + kept.issuer() + (refused ? " was refused" : " expired") + ", and the"
                    + " authorization server issued no refresh token: sign in again with "
                    + OAuth2Login.command(namespace));
        }
        return new Token(kept.accessToken(), expiresAt, expiresAt, List.of(), List.of());
    }

    private String render(String template, String what) {
        return ConsumedAuthentication.render(template, bindings,
                namespace + " oauth2 " + what);
    }

    /**
     * Runs discovery once when the adapter declares no {@code tokenEndpoint} (#1220), and chooses
     * the client authentication method the authorization server accepts. Called with
     * {@link #lock} held.
     *
     * @return the token endpoint found, or {@code null} when the adapter declares its own
     */
    private String discover() throws TokenRequestFailure {
        if (spec.getTokenEndpoint() != null && !spec.getTokenEndpoint().isBlank()) {
            return null;
        }
        if (discovery == null) {
            throw new TokenRequestFailure(Level.SEVERE,
                    "the adapter declares no tokenEndpoint and cannot discover one");
        }
        // Not with the challenge of a call: it may name the scopes that one call needs
        boolean common = adapter != null && challenge.isEmpty();
        Server known = discovered == null && common ? adapter.server : null;
        if (known != null) {
            discoveredMethod = known.authentication();
            discovered = known.metadata();
        }
        if (discovered == null) {
            TokenEndpointDiscovery.Discovered found;
            try {
                found = discovery.discover(challenge);
            } catch (TokenEndpointDiscovery.DiscoveryException e) {
                // It may be the challenge that was wrong: the next attempt asks for another
                challenge = Map.of();
                throw new TokenRequestFailure(Level.SEVERE,
                        // It may quote an address the API or the server wrote
                        "authorization server discovery failed: " + ServerText.line(e.getMessage())
                                + (spec.usesLogin() ? ". The login belongs to " + login().issuer()
                                        + ": if the API moved to another authorization server, "
                                        + "sign in again with " + OAuth2Login.command(namespace)
                                        : ""));
            } catch (RuntimeException e) {
                throw new TokenRequestFailure(Level.WARNING, "authorization server discovery "
                        + "failed (" + e.getClass().getSimpleName() + ")");
            }
            if (spec.usesLogin() && !login().issuer().equals(found.issuer())) {
                throw new TokenRequestFailure(Level.SEVERE, "its login belongs to "
                        + login().issuer() + ", not to authorization server " + found.issuer()
                        + ": sign in again with " + OAuth2Login.command(namespace));
            }
            discoveredMethod = chooseMethod(found);
            discovered = found;
            if (common) {
                adapter.server = new Server(found, discoveredMethod);
            }
        }
        return discovered.tokenEndpoint();
    }

    /** The client authentication method the authorization server accepts. */
    private String chooseMethod(TokenEndpointDiscovery.Discovered found) throws TokenRequestFailure {
        if (spec.usesLogin() && login().registration() != OAuth2Login.Registration.DECLARED) {
            // Settled when the client was registered
            return login().clientAuthentication();
        }
        try {
            return ClientAuthenticator.chooseMethod(spec, found.issuer(), found.authMethods(),
                    found.signingAlgorithms());
        } catch (IllegalArgumentException e) {
            throw new TokenRequestFailure(Level.SEVERE, e.getMessage());
        }
    }

    /** The RFC 7591 name of a {@code clientAuthentication} value. */
    static String wireName(String method) {
        return switch (method) {
            case ConsumedOAuth2AuthenticationSpec.CLIENT_SECRET_BASIC -> "client_secret_basic";
            case ConsumedOAuth2AuthenticationSpec.CLIENT_SECRET_POST -> "client_secret_post";
            case ConsumedOAuth2AuthenticationSpec.PRIVATE_KEY_JWT -> "private_key_jwt";
            default -> "none";
        };
    }

    /** Whether a user signed in with {@code ikanos auth login}, here or at an identity provider. */
    private boolean signsIn() {
        return spec.usesLogin() || spec.exchangesIdentity();
    }

    /** Whether getting a token spends a refresh token, here or at an identity provider. */
    private boolean isRefreshGrant() {
        return ConsumedOAuth2AuthenticationSpec.GRANT_REFRESH_TOKEN.equals(spec.getGrant())
                || (signsIn() && login().renews());
    }

    /**
     * The failure of a non-2xx answer. An {@code invalid_grant} on a refresh token adds the
     * likely cause: a previous run had it rotated, and the bind still holds the old one.
     */
    private TokenRequestFailure refusal(int status, String body) {
        TokenRequestFailure failure = failure(status, body);
        String error = errorCode(body);
        if (spec.usesLogin() && error != null && CLIENT_REFUSED.contains(error)) {
            return new TokenRequestFailure(failure.level, failure.getMessage()
                    + "; " + login().issuer() + " refuses the client of the login: "
                    + switch (login().registration()) {
                        case DECLARED -> "check the declared clientId and its credentials";
                        case METADATA_DOCUMENT -> "check the document at " + clientId();
                        // The same client would be refused at the sign-in too
                        case DYNAMIC, ENTERED -> "sign in again with "
                                + OAuth2Login.command(namespace) + " --new-client";
                    });
        }
        if (spec.usesLogin() && "invalid_grant".equals(error)) {
            return new TokenRequestFailure(failure.level, failure.getMessage()
                    + "; the login at " + login().issuer() + " no longer holds (revoked, expired, or"
                    + " its refresh token was rotated in an earlier run): sign in again with "
                    + OAuth2Login.command(namespace));
        }
        if (spec.exchangesIdentity() && "invalid_grant".equals(error)) {
            return failure.because("the authorization server does not take the grant of the"
                    + " identity provider: it must trust that issuer, and know this client under"
                    + " the ID the provider writes in the grant", false);
        }
        // RFC 8693 §2.2.2: invalid_request is how a server refuses the subject token
        if (spec.exchangesCallerToken() && error != null && (CALLER_REFUSED.contains(error)
                || !onBehalfOf() && "invalid_request".equals(error))) {
            return failure.ofCaller(error);
        }
        if (isRefreshGrant() && "invalid_grant".equals(error)) {
            return new TokenRequestFailure(failure.level, failure.getMessage()
                    + "; if an earlier run had the refresh token rotated, update "
                    + refreshTokenBind() + " with the current one");
        }
        return failure;
    }

    /** The failure of a non-2xx answer, naming the RFC 6749 error code only. */
    private static TokenRequestFailure failure(int status, String body) {
        return failure(status, body, "the token endpoint");
    }

    /** @param who the server that answered, as the message names it */
    static TokenRequestFailure failure(int status, String body, String who) {
        if (status <= 0) {
            return new TokenRequestFailure(Level.WARNING,
                    who + " could not be reached");
        }
        if (status == 429 || status >= 500) {
            return new TokenRequestFailure(Level.WARNING,
                    who + " answered HTTP " + status);
        }
        String error = errorCode(body);
        return new TokenRequestFailure(Level.SEVERE, who + " refused the request (HTTP "
                + status + (error != null ? ", error " + error : "") + ")",
                error != null && !CLIENT_REFUSED.contains(error)
                        && !"invalid_grant".equals(error));
    }

    /** The {@code error} member of an RFC 6749 error answer, when it is a plain code. */
    static String errorCode(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            JsonNode node = IkanosMappers.json().readTree(body);
            String error = node.path("error").asString(null);
            // Only an ASCII code (RFC 6749 §5.2), so nothing the endpoint echoes is logged
            return error != null && error.matches("[A-Za-z0-9_.-]{1,64}") ? error : null;
        } catch (JacksonException e) {
            return null;
        }
    }

    private Token parse(String body, Instant now) throws TokenRequestFailure {
        JsonNode node;
        try {
            node = body == null ? null : IkanosMappers.json().readTree(body);
        } catch (JacksonException e) {
            node = null;
        }
        if (node == null || !node.isObject()) {
            throw new TokenRequestFailure(Level.SEVERE,
                    "the token endpoint's answer is not a JSON object");
        }
        // Kept first: the server already spent the old refresh token, even if the rest of
        // this answer is unusable, so losing the new one would lock the adapter out
        if (!spec.exchangesIdentity()) {
            // With jwtBearer, the refresh token is the identity provider's: this server's is not
            // for it, and not needed
            rotate(node.path("refresh_token").asString(null));
        }
        String accessToken = node.path("access_token").asString(null);
        if (accessToken == null || accessToken.isBlank()) {
            throw new TokenRequestFailure(Level.SEVERE,
                    "the token endpoint's answer has no access_token");
        }
        String tokenType = node.path("token_type").asString(null);
        if (tokenType == null || !"bearer".equalsIgnoreCase(tokenType)) {
            throw new TokenRequestFailure(Level.SEVERE, "the token endpoint issued a "
                    + (tokenType == null ? "token without token_type" : "token of a type other "
                            + "than Bearer")
                    + ", which this adapter cannot send");
        }
        if (spec.exchangesCallerToken()) {
            requireAccessToken(node.path("issued_token_type").asString(null));
        }
        Long expiresIn = expiresIn(node.get("expires_in"));
        Instant renewAt = Instant.MAX;
        Instant expiresAt = Instant.MAX;
        if (expiresIn != null) {
            long margin = Math.min(spec.effectiveRefreshBeforeExpiry(), expiresIn / 2);
            renewAt = now.plusSeconds(expiresIn - margin);
            expiresAt = now.plusSeconds(expiresIn);
        }
        if (spec.exchangesCallerToken()) {
            // Never beyond the caller's own token, nor for ever when neither says
            Instant end = ownerExpiresAt != null ? ownerExpiresAt
                    : expiresIn == null ? now.plus(UNDATED_EXCHANGE) : expiresAt;
            expiresAt = end.isBefore(expiresAt) ? end : expiresAt;
            renewAt = expiresAt.isBefore(renewAt) ? expiresAt : renewAt;
        }
        if (requestedScopes().isEmpty()) {
            defaultScopes = BearerChallenge.scopes(node.path("scope").asString(null));
        }
        return new Token(accessToken, renewAt, expiresAt, learntScopes, defaultScopes);
    }

    /**
     * Refuses an exchange that issued something else than a token for an API, such as a refresh
     * token or an ID token (RFC 8693 §2.2.1). Microsoft Entra ID does not say.
     */
    private void requireAccessToken(String issued) throws TokenRequestFailure {
        if (ACCESS_TOKEN_TYPE.equals(issued) || JWT_TOKEN_TYPE.equals(issued)
                || (issued == null && onBehalfOf())) {
            return;
        }
        throw new TokenRequestFailure(Level.SEVERE, "the token endpoint's answer to the exchange "
                + (issued == null ? "has no issued_token_type"
                        : "is neither an access token nor a JWT")
                + ", so this adapter cannot send it");
    }

    /**
     * Keeps a refresh token the authorization server rotated to (#1219), in memory and, under
     * {@link #keepIn}, in the durability store: the bind is never written. Each rotation logs a
     * warning naming the bind to update, since a new store or a changed sealing key starts again
     * from it, never a value, and is counted. Called with {@link #lock} held.
     */
    private void rotate(String issued) {
        if (!isRefreshGrant() || issued == null || issued.isBlank()) {
            return;
        }
        String sent = rotatedRefreshToken != null ? rotatedRefreshToken
                : boundRefreshToken();
        if (issued.equals(sent)) {
            return;
        }
        rotatedRefreshToken = issued;
        refreshTokenKnown = true;
        if (spent.size() >= MAX_SPENT) {
            spent.removeFirst();
        }
        spent.add(Digests.sha256Hex(sent));
        TelemetryBootstrap.get().getMetrics().recordOAuth2RefreshTokenRotation(namespace);
        if (state != null) {
            reserved = false;
            Unsaved token = new Unsaved(issued, Set.copyOf(spent));
            unsaved.set(token);
            boolean saved = save(token, false);
            if (saved) {
                unsaved.compareAndSet(token, null);
            }
            logger().log(Level.WARNING, "consumes '" + namespace + "': the authorization server "
                    + "rotated the refresh token. The new one is kept in "
                    + (saved ? "the durability store, " : "memory until the durability store, "
                            + "which does not answer, takes it, ")
                    + "sealed: " + (signsIn() ? "before starting with a new store, sign in "
                            + "again with " + OAuth2Login.command(namespace)
                            : "still update " + refreshTokenBind()
                                    + ", which a new store starts from"));
            return;
        }
        logger().log(Level.WARNING, "consumes '" + namespace + "': the authorization server "
                + "rotated the refresh token. The new one is kept in memory only: "
                + (signsIn() ? "after a restart, sign in again with "
                        + OAuth2Login.command(namespace)
                        : "update " + refreshTokenBind() + " before the capability restarts"));
    }

    /**
     * How a message names where the refresh token is bound: its {@code binds} reference, such
     * as {@code the bind {{secrets.NS_REFRESH_TOKEN}}}, and never the field's text otherwise,
     * which could be the token itself in a capability loaded without the schema.
     */
    private String refreshTokenBind() {
        String declared = spec.getRefreshToken();
        return ConsumedOAuth2Checks.isBindsReference(declared)
                ? "the bind " + declared : "the refreshToken bind";
    }

    /** {@code expires_in} as a number or a numeric string, or {@code null}. */
    static Long expiresIn(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isIntegralNumber()) {
            long value = node.asLong();
            return value > 0 ? value : null;
        }
        if (node.isString() && node.asString().matches("[0-9]{1,10}")) {
            long value = Long.parseLong(node.asString());
            return value > 0 ? value : null;
        }
        return null;
    }

    private static Logger logger() {
        return Context.getCurrentLogger();
    }

    /**
     * An access token, the instant from which it is renewed, and the scopes it was requested with
     * beyond the configured ones, and those the server gives when none is requested, if known.
     */
    private record Token(String value, Instant renewAt, Instant expiresAt, List<String> learnt,
            List<String> defaults) {

        @Override
        public String toString() {
            return "Token[renewAt=" + renewAt + ", expiresAt=" + expiresAt + "]";
        }
    }

    /** The authorization server discovery found, and how the client authenticates to it. */
    private record Server(TokenEndpointDiscovery.Discovered metadata, String authentication) {
    }

    /**
     * A rotated refresh token the store has not taken, with the digests of the ones it replaced:
     * what the writing thread needs, without {@link #lock}.
     */
    private record Unsaved(String value, Set<String> spent) {

        @Override
        public String toString() {
            return "Unsaved[]";
        }
    }

    /** Why a token request failed, with the log level of that reason. Never holds a value. */
    static final class TokenRequestFailure extends Exception {

        private static final long serialVersionUID = 1L;

        private final transient Level level;
        /** Whether an OAuth error refuses neither the client nor its grant: maybe the scopes. */
        private final boolean refusesScopes;
        /** The error code when it refuses the caller's token (#1631), else {@code null}. */
        private final String callerCode;

        TokenRequestFailure(Level level, String message) {
            this(level, message, false);
        }

        TokenRequestFailure(Level level, String message, boolean refusesScopes) {
            this(level, message, refusesScopes, null);
        }

        private TokenRequestFailure(Level level, String message, boolean refusesScopes,
                String callerCode) {
            super(message, null, false, false);
            this.level = level;
            this.refusesScopes = refusesScopes;
            this.callerCode = callerCode;
        }

        /** This failure, which is the caller's to solve: nothing is wrong with the adapter. */
        TokenRequestFailure ofCaller(String code) {
            return new TokenRequestFailure(Level.INFO, getMessage(), refusesScopes, code);
        }

        /** This failure, of a request that named no scope. */
        TokenRequestFailure whateverTheScopes() {
            return new TokenRequestFailure(level, getMessage());
        }

        /** This failure with its likely cause. */
        TokenRequestFailure because(String cause, boolean refusesScopes) {
            return new TokenRequestFailure(level, getMessage() + "; " + cause, refusesScopes);
        }
    }
}
