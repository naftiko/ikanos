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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.security.PrivateKey;
import java.security.interfaces.ECPrivateKey;
import java.util.Date;
import java.util.HexFormat;
import java.util.UUID;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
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
import io.ikanos.engine.consumes.http.ConsumedAuthentication;
import io.ikanos.engine.consumes.http.ConsumedOAuth2Checks;
import io.ikanos.engine.consumes.http.IkanosHttpClientHelper;
import io.ikanos.engine.execution.ClientState;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.engine.util.BoundedReader;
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

    /** How long a replica holds the lease to request a token for every replica. */
    static final Duration REFRESH_LEASE = Duration.ofSeconds(30);

    /** How long a replica waits for the token another replica is requesting. */
    static final Duration SHARED_WAIT = Duration.ofSeconds(5);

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
     * Guarded by {@link #lock}: whether {@link #rotatedRefreshToken} failed to reach the store, so
     * the store's entry is older and must not replace it.
     */
    private boolean refreshTokenUnshared;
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
            // Not kept in current outside the lock: a renewal under it may have just replaced it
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
                return renewed.value();
            }
            return obtain(now, refusedToken);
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
                return current.value();
            }
            Instant now = clock.instant();
            // Another replica may have renewed it already
            Token shared = state == null ? null : stored(true);
            if (shared != null && !shared.value().equals(failedToken)
                    && now.isBefore(shared.expiresAt())) {
                current = shared;
                return shared.value();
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
        if (state == null) {
            return fetch(now);
        }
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

    /** Requests a token under the refresh lease, unless the replica before just stored one. */
    private String fetchUnder(ClientState.Lease lease, Instant now, String refused) {
        try (lease) {
            Token shared = stored(true);
            if (usable(shared, refused, now)) {
                current = shared;
                return shared.value();
            }
            adoptStoredRefreshToken();
            return fetch(now);
        }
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
        long polls = SHARED_WAIT.toMillis() / SHARED_POLL.toMillis();
        for (long poll = 0; poll < polls; poll++) {
            try {
                Thread.sleep(SHARED_POLL.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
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
        TelemetryBootstrap.get().getMetrics().recordOAuth2TokenRequest(namespace,
                spec.getGrant(), "backoff");
        throw new TokenUnavailableException(namespace, 1);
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

    /**
     * Takes the refresh token kept in the store, when it was rotated from the one bound now: a
     * changed bind means the operator gave a newer one, which wins. Called under the lease.
     */
    private void adoptStoredRefreshToken() {
        if (!isRefreshGrant()) {
            return;
        }
        if (refreshTokenUnshared) {
            // The store holds an older one: this replica's rotated token is the newest known
            shareRefreshToken(rotatedRefreshToken);
            return;
        }
        java.util.Optional<ClientState.Entry> entry =
                state.readFresh(storeKey("oauth2/refresh-token/"));
        if (entry.isEmpty()) {
            return;
        }
        JsonNode node = entry.get().value();
        String stored = node.path("refreshToken").asString(null);
        String bound = boundRefreshTokenDigest();
        if (stored != null && !stored.isBlank() && bound != null
                && bound.equals(node.path("bound").asString(null))) {
            rotatedRefreshToken = stored;
        }
    }

    /** Keeps a rotated refresh token for every replica and the next start, never expiring. */
    private void shareRefreshToken(String rotated) {
        String bound = boundRefreshTokenDigest();
        if (state == null || bound == null) {
            return;
        }
        ObjectNode node = IkanosMappers.json().createObjectNode();
        node.put("refreshToken", rotated);
        node.put("bound", bound);
        refreshTokenUnshared = !state.write(storeKey("oauth2/refresh-token/"), node, null);
    }

    /** The digest of the bound refresh token, or {@code null} when it does not render. */
    private String boundRefreshTokenDigest() {
        try {
            return sha256(render(spec.getRefreshToken(), "refresh token"));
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
            storeScope = sha256(scope.toString()).substring(0, 32);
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

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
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
        TelemetryBootstrap.get().getMetrics().recordOAuth2RefreshTokenRotation(namespace);
        if (state != null) {
            shareRefreshToken(issued);
            logger().log(Level.WARNING, "consumes '" + namespace + "': the authorization server "
                    + "rotated the refresh token. The new one is kept in the durability store, "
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
