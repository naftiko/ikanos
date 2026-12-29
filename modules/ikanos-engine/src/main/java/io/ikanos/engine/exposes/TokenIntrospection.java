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
package io.ikanos.engine.exposes;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.ParseException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.ChallengeResponse;
import org.restlet.data.ChallengeScheme;
import org.restlet.data.CharacterSet;
import org.restlet.data.Form;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Preference;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import com.nimbusds.jwt.JWTClaimsSet;
import io.ikanos.engine.consumes.http.HttpClientAdapter;
import io.ikanos.engine.consumes.http.IkanosHttpClientHelper;
import io.ikanos.engine.util.BoundedReader;
import io.ikanos.engine.util.Secrets;
import io.ikanos.spec.consumes.http.OAuth2IntrospectionSpec;

/**
 * Asks an authorization server whether an access token is active, by token introspection
 * (RFC 7662), for an exposed {@code oauth2} authentication with
 * {@code tokenValidation: introspection} (#1444).
 *
 * <p>The token goes in a {@code POST} form to the introspection endpoint, authenticated with the
 * {@code introspection} block's client credentials in an HTTP Basic header
 * ({@code client_secret_basic}, both parts form-encoded as RFC 6749 §2.3.1 requires). The request
 * never follows a redirect, which would repeat the token and the secret elsewhere.</p>
 *
 * <p>An active answer is cached for {@code cacheTtl}, never past the token's {@code exp}, keyed by
 * the SHA-256 of the token so that the cache holds no token. Inactive answers are not cached: a
 * token that becomes active, or an answer misread once, is asked about again.</p>
 */
class TokenIntrospection {

    private static final Logger LOGGER = Logger.getLogger(TokenIntrospection.class.getName());

    /** Tokens whose active answer is cached at most; a new token is not cached past it. */
    static final int MAX_CACHED_TOKENS = 10_000;

    /** Longest introspection answer read, far above any real one; a longer one is unreadable. */
    static final int MAX_ANSWER_CHARS = 64 * 1024;

    /**
     * How long the client waits for a connection to the introspection endpoint, in
     * milliseconds. A request waits for the answer, so this is well below the connector's 15 s.
     */
    static final long CONNECT_TIMEOUT_MS = 5_000L;

    /**
     * How long the client waits on a silent connection, such as one where the authorization
     * server never answers, in milliseconds, before the request gets a 503. Below the
     * connector's 30 s default.
     */
    static final long IDLE_TIMEOUT_MS = 10_000L;

    /** How often a failing introspection endpoint is logged at most, in milliseconds. */
    static final long WARNING_INTERVAL_MS = 30_000L;

    /** What the authorization server answered about a token. */
    sealed interface Answer permits Active, Inactive, Unavailable {
    }

    /** The token is active: the members of the answer, read as claims. */
    record Active(JWTClaimsSet claims) implements Answer {
    }

    /** The token is not active, or the answer could not be read. */
    record Inactive(String reason) implements Answer {
    }

    /** The authorization server could not be reached, or answered with an error. */
    record Unavailable(String reason) implements Answer {
    }

    private record Cached(JWTClaimsSet claims, long expiresAtMillis) {
    }

    private final String clientId;
    private final String clientSecret;
    private final long cacheTtlMillis;
    /** Builds the client again when the adapter restarts; {@code null} for an injected one. */
    private final java.util.function.Supplier<Client> clients;
    private volatile Client client;
    private final LongSupplier clock;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private final AtomicLong lastWarning = new AtomicLong(Long.MIN_VALUE);

    /**
     * @param spec the {@code introspection} block
     * @param bindings the capability's bindings, which {@code clientId} and {@code clientSecret}
     *        render from
     */
    TokenIntrospection(OAuth2IntrospectionSpec spec, Map<String, Object> bindings) {
        this(spec, bindings, TokenIntrospection::newClient, newClient(), System::currentTimeMillis);
    }

    TokenIntrospection(OAuth2IntrospectionSpec spec, Map<String, Object> bindings, Client client,
            LongSupplier clock) {
        this(spec, bindings, null, client, clock);
    }

    private TokenIntrospection(OAuth2IntrospectionSpec spec, Map<String, Object> bindings,
            java.util.function.Supplier<Client> clients, Client client, LongSupplier clock) {
        Map<String, Object> values = bindings != null ? bindings : Map.of();
        this.clientId = Secrets.resolve(spec.getClientId(), values);
        this.clientSecret = Secrets.resolve(spec.getClientSecret(), values);
        this.cacheTtlMillis = Duration.parse(spec.cacheTtlOrDefault()).toMillis();
        this.clients = clients;
        this.client = client;
        this.clock = clock;
    }

    /**
     * A client of its own, built as a consumed adapter's, so that it never follows a redirect,
     * with timeouts of its own: a request waits on the answer.
     */
    static Client newClient() {
        IkanosHttpClientHelper.ensureRegistered();
        Client client = new Client(boundedContext(), List.of(Protocol.HTTP, Protocol.HTTPS),
                HttpClientAdapter.HTTP_CLIENT_HELPER_CLASS_NAME);
        try {
            client.start();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to start the token introspection client", e);
        }
        return client;
    }

    /**
     * A client context with {@link #CONNECT_TIMEOUT_MS} and {@link #IDLE_TIMEOUT_MS}, for the
     * calls a request waits on: introspection, and the metadata discovery that finds its endpoint.
     */
    static Context boundedContext() {
        Context context = new Context();
        context.getParameters().add("connectTimeout", Long.toString(CONNECT_TIMEOUT_MS));
        context.getParameters().add("idleTimeout", Long.toString(IDLE_TIMEOUT_MS));
        return context;
    }

    /** Starts the client again after {@link #stop()}, when the adapter restarts. */
    synchronized void start() throws Exception {
        if (client.isStopped()) {
            if (clients != null) {
                client = clients.get();
            } else {
                client.start();
            }
        }
    }

    /** Stops the client, with its connections and threads, when the adapter stops. */
    synchronized void stop() throws Exception {
        client.stop();
    }

    /**
     * What the authorization server says about {@code token}, from the cache when an active answer
     * about it is still fresh.
     *
     * @param endpoint the introspection endpoint
     * @param token the access token the caller sent
     */
    Answer introspect(String endpoint, String token) {
        String key = cacheKey(token);
        long now = clock.getAsLong();
        Cached cached = cache.get(key);
        if (cached != null) {
            if (cached.expiresAtMillis() > now) {
                return new Active(cached.claims());
            }
            cache.remove(key, cached);
        }
        Answer answer = ask(endpoint, token);
        if (answer instanceof Active active) {
            store(key, active.claims(), now);
        }
        return answer;
    }

    /** Sends the introspection request and reads its answer. */
    Answer ask(String endpoint, String token) {
        Request request = new Request(Method.POST, endpoint);
        request.getAttributes().put(IkanosHttpClientHelper.NO_REDIRECTS, Boolean.TRUE);
        ChallengeResponse basic = new ChallengeResponse(ChallengeScheme.HTTP_BASIC);
        basic.setIdentifier(formEncode(clientId));
        basic.setSecret(formEncode(clientSecret));
        request.setChallengeResponse(basic);
        Form form = new Form();
        form.add("token", token);
        form.add("token_type_hint", "access_token");
        request.setEntity(form.getWebRepresentation(CharacterSet.UTF_8));
        request.getClientInfo().getAcceptedMediaTypes()
                .add(new Preference<>(MediaType.APPLICATION_JSON));

        String body;
        try {
            Response response = client.handle(request);
            Status status = response.getStatus();
            // Read, bounded, and released whatever the status, so the connection is not held
            body = BoundedReader.readEntity(response.getEntity(), MAX_ANSWER_CHARS);
            if (!Status.SUCCESS_OK.equals(status)) {
                // The token may still be valid: the request is refused, never let through, and
                // the client is not told to drop its token
                return unavailable("the introspection endpoint answered HTTP " + status.getCode());
            }
        } catch (Exception e) {
            return unavailable("the introspection endpoint could not be reached ("
                    + e.getClass().getSimpleName() + ")");
        }
        return read(body);
    }

    /** Reads an introspection answer: active only when its {@code active} member is {@code true}. */
    static Answer read(String body) {
        if (body == null || body.isBlank()) {
            return new Inactive("Unreadable introspection answer");
        }
        JWTClaimsSet claims;
        Boolean active;
        try {
            claims = JWTClaimsSet.parse(body);
            active = claims.getBooleanClaim("active");
        } catch (ParseException e) {
            return new Inactive("Unreadable introspection answer");
        }
        return Boolean.TRUE.equals(active) ? new Active(claims)
                : new Inactive("Token is not active");
    }

    /** Caches an active answer for the TTL, never past the token's {@code exp}. */
    void store(String key, JWTClaimsSet claims, long now) {
        long ttl = cacheTtlMillis;
        if (claims.getExpirationTime() != null) {
            ttl = Math.min(ttl, claims.getExpirationTime().getTime() - now);
        }
        if (ttl <= 0) {
            return;
        }
        if (cache.size() >= MAX_CACHED_TOKENS) {
            cache.values().removeIf(entry -> entry.expiresAtMillis() <= now);
            if (cache.size() >= MAX_CACHED_TOKENS) {
                return;
            }
        }
        cache.put(key, new Cached(claims, now + ttl));
    }

    int cachedTokens() {
        return cache.size();
    }

    private Unavailable unavailable(String reason) {
        long now = clock.getAsLong();
        long last = lastWarning.get();
        if ((last == Long.MIN_VALUE || now - last >= WARNING_INTERVAL_MS)
                && lastWarning.compareAndSet(last, now)) {
            LOGGER.log(Level.WARNING, "Token introspection failed: {0}", reason);
        }
        return new Unavailable(reason);
    }

    /** The SHA-256 of the token, in hex: the cache never holds a token. */
    static String cacheKey(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static String formEncode(String value) {
        return URLEncoder.encode(value != null ? value : "", StandardCharsets.UTF_8);
    }

}
