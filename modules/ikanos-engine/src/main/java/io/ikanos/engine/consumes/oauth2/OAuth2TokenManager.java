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

import java.io.IOException;
import java.io.Reader;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.security.PrivateKey;
import java.security.interfaces.ECPrivateKey;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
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
import org.restlet.data.ChallengeResponse;
import org.restlet.data.ChallengeScheme;
import org.restlet.data.CharacterSet;
import org.restlet.data.Form;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Preference;
import org.restlet.representation.Representation;
import org.slf4j.MDC;
import io.ikanos.engine.consumes.http.ConsumedAuthentication;
import io.ikanos.engine.consumes.http.ConsumedOAuth2Checks;
import io.ikanos.engine.consumes.http.IkanosHttpClientHelper;
import io.ikanos.engine.execution.ClientState;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.engine.util.BoundedReader;
import io.ikanos.engine.util.Digests;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.ikanos.spec.util.IkanosMappers;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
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
 * endpoint is not flooded. While the current token has not expired, calls keep getting it: a
 * renewal that fails inside the refresh margin costs nothing. Once it has expired, calls in that
 * window fail at once with a {@link TokenUnavailableException} carrying the remaining wait.</p>
 *
 * <p>Credentials and every other field render from the capability's bindings only, never from call
 * parameters or the caller's claims: the token is shared by every caller of the adapter. Tokens and
 * secrets stay in memory, and are never logged, traced or written to an error. The endpoint's
 * response body is never logged either, since some providers echo the submitted secret in
 * {@code error_description}; only the RFC 6749 {@code error} code is.</p>
 *
 * <p>Both grants are supported: {@code clientCredentials}, and {@code refreshToken}, which starts
 * from the bound refresh token and keeps a rotated one in memory (and in the durability store,
 * below), never in the bind, warning the operator to update the bind. The client authenticates
 * with {@code clientSecretBasic},
 * {@code clientSecretPost}, {@code privateKeyJwt} (a JWT client assertion, RFC 7523, signed with
 * nimbus-jose-jwt for every token request) or {@code none} (a public client).</p>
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

    private static final String GRANT_CLIENT_CREDENTIALS = "client_credentials";

    private static final String GRANT_REFRESH_TOKEN = "refresh_token";

    /** {@code client_assertion_type} of a JWT client assertion (RFC 7523 §2.2). */
    static final String JWT_BEARER_ASSERTION =
            "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";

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
    /** Guarded by {@link #lock}: the parsed key of {@code privateKeyJwt}; the PEM is not kept. */
    private PrivateKey signingKey;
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
    private final TokenEndpointDiscovery discovery;
    /**
     * Where the tokens are kept for every replica, under a durability mode; {@code null} under
     * {@code none}. Set once, before the first token request.
     */
    private volatile ClientState state;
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
        this.discovery = discovery;
        this.namespace = namespace;
        this.spec = spec;
        this.bindings = bindings == null ? Map.of() : Map.copyOf(bindings);
        this.resource = resource;
        this.client = client;
        this.clock = clock;
    }

    /** @return the consumed adapter's namespace */
    public String getNamespace() {
        return namespace;
    }

    /**
     * Keeps the tokens in {@code state} too: the access token, and the refresh token the server
     * rotates to. Called once by the adapter, before the first token request, under a durability
     * mode; never under {@code none}.
     *
     * @param state the adapter's client state, or {@code null} to keep everything in memory
     * @return this manager
     */
    public OAuth2TokenManager keepIn(ClientState state) {
        this.state = state;
        return this;
    }

    /** Replaces {@link #SHARED_WAIT} and {@link #OUTCOME_WAIT}, for tests. */
    OAuth2TokenManager waiting(Duration shared, Duration outcome) {
        this.sharedWait = shared;
        this.outcomeWait = outcome;
        return this;
    }

    /** @return the scopes this adapter requests: declared, or found by discovery; never null */
    public List<String> requestedScopes() {
        if (spec.getScopes() != null && !spec.getScopes().isEmpty()) {
            return spec.getScopes();
        }
        TokenEndpointDiscovery.Discovered found = discovered;
        return found != null ? found.scopes() : List.of();
    }

    /**
     * The access token to send for {@code key}, fetched or renewed when needed.
     *
     * @param key whose token; only {@link CallerKey#SERVICE} today
     * @return the access token, never {@code null}
     * @throws TokenUnavailableException when no token can be obtained now
     */
    public String token(CallerKey key) {
        requireService(key);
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
                current = shared;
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
     * @param key         whose token; only {@link CallerKey#SERVICE} today
     * @param failedToken the token the API refused
     * @return the token to retry with, or {@code null} when a refusal renewed the token less than
     *         {@link #MIN_RENEWAL_INTERVAL} ago, so no retry should be made
     * @throws TokenUnavailableException when no token can be obtained now
     */
    public String renew(CallerKey key, String failedToken) {
        requireService(key);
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
                current = shared;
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

    private static void requireService(CallerKey key) {
        if (key == null || !key.isService()) {
            throw new IllegalArgumentException(
                    "Only propagation: service is supported: one token per adapter");
        }
    }

    /**
     * A new token, requested here, or, under a durability mode, by whichever replica holds the
     * refresh lease. Called with {@link #lock} held.
     *
     * @param refused the token the API refused, never taken from the store again, or {@code null}
     */
    private String obtain(Instant now, String refused) {
        return uninterrupted(() -> state == null ? fetch(now) : obtainShared(now, refused));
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
            current = shared;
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
                current = shared;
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
                current = shared;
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
        if (stillValid(now) && !current.value().equals(refused)) {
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
                spec.getGrant(), "backoff");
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
        if (stillValid(now) && !current.value().equals(refused)) {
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
                current = shared;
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
                spec.getGrant(), "backoff");
        return new TokenUnavailableException(namespace, 1);
    }

    private static boolean usable(Token token, String refused, Instant now) {
        return token != null && !token.value().equals(refused) && now.isBefore(token.renewAt());
    }

    /**
     * The access token kept in the store, or {@code null}.
     *
     * @param fresh whether to read the store rather than the client state's short cache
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
        return new Token(value, instant(node.get("renewAt")), instant(node.get("expiresAt")));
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
            return Digests.sha256Hex(render(spec.getRefreshToken(), "refresh token"));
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
            scope.append(renderedOrDeclared(spec.getClientId(), "client ID")).append('\n');
            scope.append(spec.getTokenEndpoint() == null ? "discovered:" + spec.getIssuer()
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
            if (spec.getRefreshToken() != null) {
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
            if (stillValid(now)) {
                return current.value();
            }
            // Counted only when the call fails: a call served the valid token made no request
            TelemetryBootstrap.get().getMetrics().recordOAuth2TokenRequest(namespace,
                    spec.getGrant(), "backoff");
            throw new TokenUnavailableException(namespace, secondsUntil(now, retryAt));
        }
        try {
            Token token = request(now);
            current = token;
            share(token, now);
            failures = 0;
            retryAt = Instant.MIN;
            return token.value();
        } catch (TokenRequestFailure failure) {
            failures++;
            long delay = Math.min(MAX_BACKOFF.toSeconds(), 1L << Math.min(failures - 1, 5));
            retryAt = now.plusSeconds(delay);
            logger().log(failure.level, "consumes '" + namespace + "': " + failure.getMessage()
                    + "; next token request in " + delay + " s");
            if (stillValid(now)) {
                return current.value();
            }
            TokenUnavailableException unavailable =
                    new TokenUnavailableException(namespace, delay);
            unavailable.initCause(failure);
            throw unavailable;
        }
    }

    /** Called with {@link #lock} held. */
    private boolean stillValid(Instant now) {
        return current != null && now.isBefore(current.expiresAt());
    }

    private static long secondsUntil(Instant now, Instant then) {
        long millis = Duration.between(now, then).toMillis();
        return Math.max(1, (millis + 999) / 1000);
    }

    /** One token request; never logs or keeps the response body. */
    private Token request(Instant now) throws TokenRequestFailure {
        String endpoint;
        try {
            endpoint = discover();
        } catch (TokenRequestFailure failure) {
            TelemetryBootstrap.get().getMetrics().recordOAuth2TokenRequest(namespace,
                    spec.getGrant(), "error");
            throw failure;
        }
        try {
            endpoint = endpoint != null ? endpoint
                    : render(spec.getTokenEndpoint(), "token endpoint");
        } catch (RuntimeException e) {
            TelemetryBootstrap.get().getMetrics().recordOAuth2TokenRequest(namespace,
                    spec.getGrant(), "error");
            throw new TokenRequestFailure(Level.SEVERE, "the token endpoint could not be rendered"
                    + " from the bindings");
        }
        TelemetryBootstrap telemetry = TelemetryBootstrap.get();
        Span span = telemetry.startClientSpan("POST", endpoint, namespace);
        span.setAttribute("ikanos.oauth2.grant", spec.getGrant());
        String outcome = "error";
        try {
            Request request = buildRequest(endpoint, now);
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
            String body = readBody(response);
            if (status < 200 || status >= 300) {
                throw refusal(status, body);
            }
            Token token = parse(body, now);
            outcome = "ok";
            return token;
        } catch (TokenRequestFailure failure) {
            span.setStatus(StatusCode.ERROR, failure.getMessage());
            throw failure;
        } catch (RuntimeException e) {
            // A rendering or transport problem: report the class only, never a value
            span.setStatus(StatusCode.ERROR, e.getClass().getSimpleName());
            throw new TokenRequestFailure(Level.WARNING,
                    "the token request failed (" + e.getClass().getSimpleName() + ")");
        } finally {
            telemetry.getMetrics().recordOAuth2TokenRequest(namespace, spec.getGrant(), outcome);
            TelemetryBootstrap.endSpan(span);
        }
    }

    private Request buildRequest(String endpoint, Instant now) {
        String clientId = render(spec.getClientId(), "client ID");
        String method = discoveredMethod != null ? discoveredMethod
                : spec.effectiveClientAuthentication();
        Form form = new Form();
        boolean refresh = isRefreshGrant();
        form.add("grant_type", refresh ? GRANT_REFRESH_TOKEN : GRANT_CLIENT_CREDENTIALS);
        if (refresh) {
            form.add("refresh_token", rotatedRefreshToken != null ? rotatedRefreshToken
                    : render(spec.getRefreshToken(), "refresh token"));
        }
        if (spec.getScopes() != null && !spec.getScopes().isEmpty()) {
            form.add("scope", String.join(" ", spec.getScopes()));
        } else if (discovered != null && !discovered.scopes().isEmpty()) {
            // Left out: what the server's challenge asked for, then its scopes_supported
            form.add("scope", String.join(" ", discovered.scopes()));
        }
        if (resource != null) {
            form.add("resource", resource);
        }
        if (spec.getTokenRequestParameters() != null) {
            spec.getTokenRequestParameters().forEach((name, value) ->
                    form.add(name, render(value, "token request parameter '" + name + "'")));
        }

        Request request = new Request(Method.POST, endpoint);
        // Never followed: a 307 or 308 would repeat the form, with the client secret, at whatever
        // Location the endpoint names, and a 3xx fails the token request instead
        request.getAttributes().put(IkanosHttpClientHelper.NO_REDIRECTS, Boolean.TRUE);
        if (ConsumedOAuth2AuthenticationSpec.CLIENT_SECRET_POST.equals(method)) {
            form.add("client_id", clientId);
            form.add("client_secret", render(spec.getClientSecret(), "client secret"));
        } else if (ConsumedOAuth2AuthenticationSpec.PRIVATE_KEY_JWT.equals(method)) {
            // No client_id in the body: the assertion's sub carries it (RFC 7523 §3)
            form.add("client_assertion_type", JWT_BEARER_ASSERTION);
            form.add("client_assertion", assertion(clientId, endpoint, now));
        } else if (ConsumedOAuth2AuthenticationSpec.NONE.equals(method)) {
            // A public client identifies itself and proves nothing (RFC 6749 §3.2.1)
            form.add("client_id", clientId);
        } else {
            // clientSecretBasic: RFC 6749 §2.3.1 form-encodes both parts before Base64
            ChallengeResponse basic = new ChallengeResponse(ChallengeScheme.HTTP_BASIC);
            basic.setIdentifier(formEncode(clientId));
            basic.setSecret(formEncode(render(spec.getClientSecret(), "client secret")));
            request.setChallengeResponse(basic);
        }
        request.setEntity(form.getWebRepresentation(CharacterSet.UTF_8));
        request.getClientInfo().getAcceptedMediaTypes()
                .add(new Preference<>(MediaType.APPLICATION_JSON));
        return request;
    }

    /**
     * A new client assertion (#1102): {@code iss} and {@code sub} the client ID, {@code aud} the
     * declared {@code assertionAudience} or the token endpoint, a random {@code jti}, issued now
     * and valid for {@link #ASSERTION_LIFETIME}. Called with {@link #lock} held.
     */
    String assertion(String clientId, String endpoint, Instant now) {
        PrivateKey key = signingKey();
        String audience = spec.getAssertionAudience() != null
                ? render(spec.getAssertionAudience(), "assertion audience") : endpoint;
        JWSHeader.Builder header =
                new JWSHeader.Builder(JWSAlgorithm.parse(spec.getSigningAlgorithm()))
                        .type(JOSEObjectType.JWT);
        if (spec.getKeyId() != null) {
            header.keyID(render(spec.getKeyId(), "key ID"));
        }
        JWTClaimsSet claims = new JWTClaimsSet.Builder().issuer(clientId).subject(clientId)
                .audience(audience).jwtID(UUID.randomUUID().toString())
                .issueTime(Date.from(now)).expirationTime(Date.from(now.plus(ASSERTION_LIFETIME)))
                .build();
        SignedJWT jwt = new SignedJWT(header.build(), claims);
        try {
            jwt.sign(key instanceof ECPrivateKey ec ? new ECDSASigner(ec)
                    : new RSASSASigner(key));
        } catch (JOSEException e) {
            // The class only: a JOSE message may describe the key
            throw new IllegalStateException(
                    "could not sign the client assertion (" + e.getClass().getSimpleName() + ")");
        }
        return jwt.serialize();
    }

    /** The parsed key, read from the bindings on first use. Called with {@link #lock} held. */
    private PrivateKey signingKey() {
        if (signingKey == null) {
            signingKey = ClientAssertionKeys.read(render(spec.getPrivateKey(), "private key"),
                    spec.getSigningAlgorithm());
        }
        return signingKey;
    }

    private static String formEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private String render(String template, String what) {
        return ConsumedAuthentication.render(template, bindings,
                namespace + " oauth2 " + what);
    }

    private static String readBody(Response response) {
        Representation entity = response.getEntity();
        if (entity == null) {
            return null;
        }
        try {
            if (entity.getSize() > MAX_RESPONSE_CHARS) {
                return null;
            }
            Reader reader = entity.getReader();
            // Bounded while reading: a chunked answer has no size to check first
            return reader == null ? null : BoundedReader.readAll(reader, MAX_RESPONSE_CHARS);
        } catch (IOException e) {
            return null;
        } finally {
            entity.release();
        }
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
        if (discovered == null) {
            TokenEndpointDiscovery.Discovered found;
            try {
                found = discovery.discover();
            } catch (TokenEndpointDiscovery.DiscoveryException e) {
                throw new TokenRequestFailure(Level.SEVERE,
                        "authorization server discovery failed: " + e.getMessage());
            } catch (RuntimeException e) {
                throw new TokenRequestFailure(Level.WARNING, "authorization server discovery "
                        + "failed (" + e.getClass().getSimpleName() + ")");
            }
            discoveredMethod = chooseMethod(found);
            discovered = found;
        }
        return discovered.tokenEndpoint();
    }

    /**
     * The client authentication method for {@code found}: the declared one, which the server must
     * list (with its signing algorithm), or, when left out, the first of {@code privateKeyJwt}
     * (a key is bound), {@code clientSecretBasic} and {@code clientSecretPost} that it lists.
     */
    private String chooseMethod(TokenEndpointDiscovery.Discovered found) throws TokenRequestFailure {
        List<String> listed = found.authMethods();
        String declared = spec.getClientAuthentication();
        String method = declared;
        if (declared == null) {
            boolean key = spec.getPrivateKey() != null;
            boolean secret = spec.getClientSecret() != null;
            if (key && listed.contains("private_key_jwt")) {
                method = ConsumedOAuth2AuthenticationSpec.PRIVATE_KEY_JWT;
            } else if (secret && listed.contains("client_secret_basic")) {
                method = ConsumedOAuth2AuthenticationSpec.CLIENT_SECRET_BASIC;
            } else if (secret && listed.contains("client_secret_post")) {
                method = ConsumedOAuth2AuthenticationSpec.CLIENT_SECRET_POST;
            } else {
                throw new TokenRequestFailure(Level.SEVERE, "authorization server "
                        + found.issuer() + " accepts none of the client authentication methods "
                        + "this adapter has credentials for (it lists " + listed + ")");
            }
        } else if (!listed.contains(wireName(declared))) {
            throw new TokenRequestFailure(Level.SEVERE, "authorization server " + found.issuer()
                    + " does not accept clientAuthentication " + declared + " (it lists "
                    + listed + ")");
        }
        if (ConsumedOAuth2AuthenticationSpec.PRIVATE_KEY_JWT.equals(method)
                && !found.signingAlgorithms().isEmpty()
                && !found.signingAlgorithms().contains(spec.getSigningAlgorithm())) {
            throw new TokenRequestFailure(Level.SEVERE, "authorization server " + found.issuer()
                    + " does not accept signingAlgorithm " + spec.getSigningAlgorithm()
                    + " (it lists " + found.signingAlgorithms() + ")");
        }
        return method;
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

    private boolean isRefreshGrant() {
        return ConsumedOAuth2AuthenticationSpec.GRANT_REFRESH_TOKEN.equals(spec.getGrant());
    }

    /**
     * The failure of a non-2xx answer. An {@code invalid_grant} on a refresh token adds the
     * likely cause: a previous run had it rotated, and the bind still holds the old one.
     */
    private TokenRequestFailure refusal(int status, String body) {
        TokenRequestFailure failure = failure(status, body);
        if (isRefreshGrant() && "invalid_grant".equals(errorCode(body))) {
            return new TokenRequestFailure(failure.level, failure.getMessage()
                    + "; if an earlier run had the refresh token rotated, update "
                    + refreshTokenBind() + " with the current one");
        }
        return failure;
    }

    /** The failure of a non-2xx answer, naming the RFC 6749 error code only. */
    private static TokenRequestFailure failure(int status, String body) {
        if (status <= 0) {
            return new TokenRequestFailure(Level.WARNING,
                    "the token endpoint could not be reached");
        }
        if (status == 429 || status >= 500) {
            return new TokenRequestFailure(Level.WARNING,
                    "the token endpoint answered HTTP " + status);
        }
        String error = errorCode(body);
        return new TokenRequestFailure(Level.SEVERE, "the token endpoint refused the request (HTTP "
                + status + (error != null ? ", error " + error : "") + ")");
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
        rotate(node.path("refresh_token").asString(null));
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
        Long expiresIn = expiresIn(node.get("expires_in"));
        Instant renewAt = Instant.MAX;
        Instant expiresAt = Instant.MAX;
        if (expiresIn != null) {
            long margin = Math.min(spec.effectiveRefreshBeforeExpiry(), expiresIn / 2);
            renewAt = now.plusSeconds(expiresIn - margin);
            expiresAt = now.plusSeconds(expiresIn);
        }
        return new Token(accessToken, renewAt, expiresAt);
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
                : render(spec.getRefreshToken(), "refresh token");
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
                    + "sealed: still update " + refreshTokenBind() + ", which a new store starts "
                    + "from");
            return;
        }
        logger().log(Level.WARNING, "consumes '" + namespace + "': the authorization server "
                + "rotated the refresh token. The new one is kept in memory only: update "
                + refreshTokenBind() + " before the capability restarts");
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
    private static Long expiresIn(JsonNode node) {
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

    /** An access token and the instant from which it is renewed. */
    private record Token(String value, Instant renewAt, Instant expiresAt) {

        @Override
        public String toString() {
            return "Token[renewAt=" + renewAt + ", expiresAt=" + expiresAt + "]";
        }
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
    private static final class TokenRequestFailure extends Exception {

        private static final long serialVersionUID = 1L;

        private final transient Level level;

        TokenRequestFailure(Level level, String message) {
            super(message, null, false, false);
            this.level = level;
        }
    }
}
