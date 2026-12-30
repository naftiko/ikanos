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

import java.io.IOException;
import java.text.ParseException;
import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.ChallengeRequest;
import org.restlet.data.ChallengeScheme;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Protocol;
import org.restlet.data.Reference;
import org.restlet.data.Status;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.ikanos.spec.consumes.http.OAuth2AuthenticationSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Shared Restlet that implements OAuth 2.1 resource server authentication. Validates bearer tokens
 * (JWTs) issued by an external authorization server using JWKS-based signature verification.
 *
 * <p>Used directly by the REST adapter. Extended by {@code McpOAuth2Restlet} for
 * MCP-specific protocol behavior (Protected Resource Metadata, {@code resource_metadata} in
 * {@code WWW-Authenticate} headers).</p>
 */
public class OAuth2AuthenticationRestlet extends Restlet {

    private static final ObjectMapper JSON = IkanosMappers.json();

    private static final ChallengeScheme BEARER_SCHEME =
            ChallengeScheme.HTTP_OAUTH_BEARER;

    /**
     * Request attribute holding the {@link JWTClaimsSet} of a token that passed validation. Set
     * just before the request is handed to the next restlet, so downstream code can read who the
     * caller is (for example MCP {@code trust: verify}) without parsing the token again.
     */
    public static final String VALIDATED_CLAIMS_ATTRIBUTE = "io.ikanos.oauth2.validatedClaims";

    /** Request attribute holding the validated access token itself, set with its claims. */
    public static final String VALIDATED_TOKEN_ATTRIBUTE = "io.ikanos.oauth2.validatedToken";

    static final long JWKS_CACHE_TTL_MS = 5 * 60 * 1000L;
    static final long JWKS_MIN_REFRESH_MS = 30 * 1000L;

    /**
     * The {@code Retry-After}, in seconds, of a request whose token cannot be checked because the
     * authorization server gave no keys. Discovery is tried again at most this often (#1600).
     */
    static final int DISCOVERY_RETRY_AFTER_SECONDS = 30;

    private final OAuth2AuthenticationSpec spec;
    private final Restlet next;
    private final Client httpClient;

    /** The last key set read, or {@code null} before the first one. */
    private volatile CachedKeys cachedKeys;
    private volatile String discoveredJwksUri;
    /** When the key set was last asked for, whatever the outcome; 0 when it never was. */
    private volatile long lastJwkSetFetch;
    /** When the last discovery ended, whatever the outcome; 0 when none did. */
    private volatile long lastDiscovery;
    /** Set once discovery found the {@code jwks_uri} and read keys from it. */
    private volatile boolean initialized;

    final ReentrantLock discoveryLock = new ReentrantLock();
    private final ReentrantLock jwkRefreshLock = new ReentrantLock();

    /**
     * How long a request waits for a lookup that another request is making, when it cannot be
     * answered without it: long enough for a server that works, so the first calls after a start
     * all go through, and short enough that a slow one does not hold every request (#1600).
     */
    long lookupWaitMillis = 2_000L;

    /** What the intervals between lookups are counted with; replaced by tests. */
    LongSupplier clock = System::currentTimeMillis;

    public OAuth2AuthenticationRestlet(OAuth2AuthenticationSpec spec, Restlet next) {
        this(spec, next, null);
    }

    /**
     * Test constructor — allows injecting a pre-loaded JWK set to bypass AS metadata discovery.
     */
    protected OAuth2AuthenticationRestlet(OAuth2AuthenticationSpec spec, Restlet next, JWKSet jwkSet) {
        this.spec = spec;
        this.next = next;
        this.httpClient = new Client(Protocol.HTTP, Protocol.HTTPS);
        try {
            this.httpClient.start();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to start HTTP client", e);
        }

        if(jwkSet != null) {
            this.cachedKeys = new CachedKeys(jwkSet, System.currentTimeMillis());
            this.initialized = true;
        }
    }

    @Override
    public void stop() throws Exception {
        if (httpClient != null) {
            httpClient.stop();
        }
        super.stop();
    }

    @Override
    public void handle(Request request, Response response) {
        String token = extractBearerToken(request);
        if (token == null) {
            if (!spec.requiresCredential()
                    && !OptionalCredentialRestlet.hasAuthorizationHeader(request)) {
                handleAnonymous(request, response);
                return;
            }
            unauthorized(response, null, null);
            return;
        }

        try {
            ensureInitialized();
            validateAndDispatch(token, request, response);
        } catch (KeysUnavailableException e) {
            unavailable(response);
        } catch (Exception e) {
            Context.getCurrentLogger().log(Level.WARNING, "Token validation error", e);
            unauthorized(response, "invalid_token", "Token validation failed");
        }
    }

    void validateAndDispatch(String token, Request request, Response response)
            throws ParseException, JOSEException, KeysUnavailableException {
        String validationMode =
                spec.getTokenValidation() != null ? spec.getTokenValidation() : "jwks";

        if ("introspection".equals(validationMode)) {
            unauthorized(response, "invalid_request",
                    "Token introspection is not yet supported — use tokenValidation: jwks");
            return;
        }

        SignedJWT jwt = SignedJWT.parse(token);
        // Fails on a payload that is no claims set: a malformed token gets 401 even without keys
        jwt.getJWTClaimsSet();

        if (!verifySignature(jwt)) {
            unauthorized(response, "invalid_token", "Signature verification failed");
            return;
        }

        JWTClaimsSet claims = jwt.getJWTClaimsSet();
        String error = validateClaims(claims);
        if (error != null) {
            unauthorized(response, "invalid_token", error);
            return;
        }

        request.getAttributes().put(VALIDATED_CLAIMS_ATTRIBUTE, claims);
        request.getAttributes().put(VALIDATED_TOKEN_ATTRIBUTE, token);
        next.handle(request, response);

        // A resource, operation or tool refused the token for its 'authorization' (#999): answer with
        // the insufficient_scope challenge, built here so each adapter keeps its own parameters.
        if (response.getAttributes().get(AccessControl.DENIAL_ATTRIBUTE)
                instanceof AccessControl.Denial denial) {
            forbidden(response, denial);
        }
    }

    /**
     * Lets a request without a token through, when {@code authentication.required} is
     * {@code false} (#1291), and answers with the {@code 401} challenge a request without a token
     * gets otherwise when the call it reached needs one ({@link AccessControl#requireCredential}).
     * A request that sends an {@code Authorization} header of another scheme is not anonymous: it
     * is refused as before.
     */
    void handleAnonymous(Request request, Response response) {
        AccessControl.markAnonymous(request);
        next.handle(request, response);
        if (AccessControl.isChallengeRequired(response)) {
            unauthorized(response, null, null);
        }
    }

    String extractBearerToken(Request request) {
        if (request.getChallengeResponse() != null
                && request.getChallengeResponse().getRawValue() != null) {
            return request.getChallengeResponse().getRawValue();
        }

        String authorization = request.getHeaders().getFirstValue("Authorization", true);
        if (authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return authorization.substring(7).trim();
        }

        return null;
    }

    /**
     * Whether one of the authorization server's keys signed the token.
     *
     * @throws KeysUnavailableException when that cannot be told: there is no key at all, or the
     *         token names an unknown one and the server could not be asked for its current keys
     */
    boolean verifySignature(SignedJWT jwt) throws JOSEException, KeysUnavailableException {
        String kid = jwt.getHeader().getKeyID();

        CachedKeys cached = getCachedOrFetchJwkSet();
        JWK key = hasKeys(cached) ? findKey(cached.keys(), kid) : null;
        if (key == null) {
            cached = refreshJwkSet(lookupWaitMillis);
            key = hasKeys(cached) ? findKey(cached.keys(), kid) : null;
        }

        if (key == null) {
            if (!hasKeys(cached) || !isWithin(cached.readAt(), JWKS_MIN_REFRESH_MS)) {
                throw new KeysUnavailableException();
            }
            return false;
        }

        JWSVerifier verifier = buildVerifier(key);
        return verifier != null && jwt.verify(verifier);
    }

    String validateClaims(JWTClaimsSet claims) {
        if (claims.getExpirationTime() != null
                && claims.getExpirationTime().before(new Date())) {
            return "Token expired";
        }

        if (claims.getNotBeforeTime() != null
                && claims.getNotBeforeTime().after(new Date())) {
            return "Token not yet valid";
        }

        String expectedIssuer = spec.getAuthorizationServerUri();
        if (expectedIssuer != null) {
            String iss = claims.getIssuer();
            if (iss == null || !stripTrailingSlash(expectedIssuer).equals(stripTrailingSlash(iss))) {
                return "Invalid issuer";
            }
        }

        String expectedAudience =
                spec.getAudience() != null ? spec.getAudience() : spec.getResource();
        if (expectedAudience != null) {
            List<String> audiences = claims.getAudience();
            if (audiences == null || audiences.stream()
                    .noneMatch(audience -> sameResource(audience, expectedAudience))) {
                return "Invalid audience";
            }
        }

        // The adapter's 'scopes' are only the ones it recognizes: they are not required here.
        // Scopes and claims are required per adapter, resource, operation or tool with 'authorization',
        // checked by AccessControl once the request reaches them (#999).
        return null;
    }

    /**
     * Answers {@code 503} with {@code Retry-After} and no challenge: the token could not be checked,
     * so the request does not go through, but the client should keep a token that may be valid.
     * Restlet only writes {@code Retry-After} as a date.
     */
    void unavailable(Response response) {
        response.setStatus(Status.SERVER_ERROR_SERVICE_UNAVAILABLE);
        response.setRetryAfter(new Date(
                System.currentTimeMillis() + DISCOVERY_RETRY_AFTER_SECONDS * 1000L));
        response.setEntity("The authorization server is unavailable, try again later",
                MediaType.TEXT_PLAIN);
    }

    protected void unauthorized(Response response, String error, String description) {
        response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
        addBearerChallenge(response,
                buildBearerChallengeParams(error, description, null));
        response.setEntity("Unauthorized", MediaType.TEXT_PLAIN);
    }

    /**
     * Answers {@code 403} with an {@code insufficient_scope} challenge (RFC 6750 §3.1) whose
     * {@code scope} parameter lists the scopes the refused call requires, when it requires any.
     */
    protected void forbidden(Response response, AccessControl.Denial denial) {
        response.setStatus(Status.CLIENT_ERROR_FORBIDDEN);
        String scopeValue = denial.scopes().isEmpty() ? null : String.join(" ", denial.scopes());
        addBearerChallenge(response,
                buildBearerChallengeParams("insufficient_scope", denial.description(),
                        scopeValue));
        response.setEntity("Forbidden", MediaType.TEXT_PLAIN);
    }

    private void addBearerChallenge(Response response, String params) {
        ChallengeRequest cr = new ChallengeRequest(BEARER_SCHEME);
        if (params != null && !params.isEmpty()) {
            cr.setRawValue(params);
        }
        response.getChallengeRequests().add(cr);
    }

    private String escapeBearerChallengeParamValue(String value) {
        if (value == null) {
            return null;
        }
        return value
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\r", " ")
                .replace("\n", " ");
    }

    protected String buildBearerChallengeParams(String error, String description, String scope) {
        StringBuilder sb = new StringBuilder();
        boolean hasParams = false;

        if (error != null) {
            sb.append("error=\"").append(escapeBearerChallengeParamValue(error)).append("\"");
            hasParams = true;
        }
        if (description != null) {
            sb.append(hasParams ? ", " : "");
            sb.append("error_description=\"")
                    .append(escapeBearerChallengeParamValue(description))
                    .append("\"");
            hasParams = true;
        }
        if (scope != null) {
            sb.append(hasParams ? ", " : "");
            sb.append("scope=\"").append(escapeBearerChallengeParamValue(scope)).append("\"");
        }

        return sb.toString();
    }

    protected OAuth2AuthenticationSpec getSpec() {
        return spec;
    }

    protected Restlet getNext() {
        return next;
    }

    // ─── AS Metadata & JWKS Discovery ───────────────────────────────────────────

    /**
     * Discovers the {@code jwks_uri} and reads the keys, until that succeeds once. A failed attempt,
     * whatever the reason, is made again from the metadata on, at most every
     * {@value #DISCOVERY_RETRY_AFTER_SECONDS} seconds counted from when it ended (#1600). One request
     * makes the attempt: the others wait for the first one ever, for a short time, and never for a
     * later one.
     */
    void ensureInitialized() {
        if (initialized || discoveredRecently()) {
            return;
        }
        if (!acquire(discoveryLock, lastDiscovery == 0L ? lookupWaitMillis : 0L)) {
            return;
        }
        try {
            if (initialized || discoveredRecently()) {
                return;
            }
            try {
                discoverAsMetadata();
                if (discoveredJwksUri != null) {
                    fetchAndCacheJwkSet(discoveredJwksUri);
                }
                if (hasKeys(cachedKeys)) {
                    initialized = true;
                } else {
                    Context.getCurrentLogger().log(Level.WARNING,
                            "No keys from the authorization server {0} (jwks_uri: {1})",
                            new Object[] {spec.getAuthorizationServerUri(), discoveredJwksUri});
                }
            } catch (Exception e) {
                Context.getCurrentLogger().log(Level.WARNING, "AS metadata discovery failed", e);
            } finally {
                lastDiscovery = currentTimeMillis();
            }
        } finally {
            discoveryLock.unlock();
        }
    }

    private boolean discoveredRecently() {
        return isWithin(lastDiscovery, DISCOVERY_RETRY_AFTER_SECONDS * 1000L);
    }

    /** The time lookups are counted with. */
    long currentTimeMillis() {
        return clock.getAsLong();
    }

    /**
     * Whether {@code since} is less than {@code millis} ago. A time in the future, left by a clock
     * set back since, is not: it would hold off the next lookup for as long.
     */
    private boolean isWithin(long since, long millis) {
        long elapsed = currentTimeMillis() - since;
        return since != 0L && elapsed >= 0L && elapsed < millis;
    }

    /** Takes the lock, waiting at most {@code waitMillis} for the request that holds it. */
    private static boolean acquire(ReentrantLock lock, long waitMillis) {
        try {
            return lock.tryLock(waitMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    void discoverAsMetadata() throws IOException {
        String baseUri = spec.getAuthorizationServerUri();
        if (baseUri == null) {
            return;
        }

        String asMetadataUri = stripTrailingSlash(baseUri) + "/.well-known/oauth-authorization-server";
        String body = fetchUri(asMetadataUri);

        if (body == null) {
            String oidcUri = stripTrailingSlash(baseUri) + "/.well-known/openid-configuration";
            body = fetchUri(oidcUri);
        }

        if (body != null) {
            try {
                JsonNode metadata = JSON.readTree(body);
                if (metadata.hasNonNull("jwks_uri")) {
                    discoveredJwksUri = metadata.get("jwks_uri").asString();
                }
            } catch (JacksonException e) {
                Context.getCurrentLogger().log(Level.WARNING, "Failed to parse AS metadata", e);
            }
        }
    }

    /**
     * The cached keys, asked for again once they are older than the cache allows. While that
     * fails, or while another request is asking, the cached ones still apply.
     */
    CachedKeys getCachedOrFetchJwkSet() {
        CachedKeys cached = cachedKeys;
        if (cached == null || isWithin(cached.readAt(), JWKS_CACHE_TTL_MS)) {
            return cached;
        }
        return refreshJwkSet(0L);
    }

    /**
     * Asks for the keys again, at most every {@value #JWKS_MIN_REFRESH_MS} ms whether that succeeds
     * or not, and returns the cached ones. When the {@code jwks_uri} doesn't answer with keys, the
     * metadata is read again in case it names another one now. Only {@link #ensureInitialized}
     * reads the first keys.
     *
     * @param waitMillis how long to wait for another request that is already asking
     */
    CachedKeys refreshJwkSet(long waitMillis) {
        if (!initialized || discoveredJwksUri == null
                || isWithin(lastJwkSetFetch, JWKS_MIN_REFRESH_MS)
                || !acquire(jwkRefreshLock, waitMillis)) {
            return cachedKeys;
        }
        try {
            if (!isWithin(lastJwkSetFetch, JWKS_MIN_REFRESH_MS)) {
                String jwksUri = discoveredJwksUri;
                if (!refreshedFrom(jwksUri)) {
                    try {
                        discoverAsMetadata();
                    } finally {
                        lastJwkSetFetch = currentTimeMillis();
                    }
                    if (!jwksUri.equals(discoveredJwksUri)) {
                        fetchAndCacheJwkSet(discoveredJwksUri);
                    }
                }
            }
        } catch (IOException e) {
            Context.getCurrentLogger().log(Level.WARNING, "JWKS refresh failed", e);
        } finally {
            jwkRefreshLock.unlock();
        }
        return cachedKeys;
    }

    private boolean refreshedFrom(String jwksUri) {
        try {
            return fetchAndCacheJwkSet(jwksUri);
        } catch (IOException e) {
            Context.getCurrentLogger().log(Level.WARNING, "JWKS refresh failed", e);
            return false;
        }
    }

    /**
     * Reads the key set and caches it. An empty one replaces the cached keys too: the server no
     * longer vouches for them.
     *
     * @return whether a key set was read
     */
    boolean fetchAndCacheJwkSet(String jwksUri) throws IOException {
        JWKSet fetched = null;
        try {
            String body = fetchUri(jwksUri);
            if (body != null) {
                fetched = JWKSet.parse(body);
            }
        } catch (ParseException | RuntimeException e) {
            throw new IOException("Failed to parse JWKS", e);
        } finally {
            // The same time for both: keys just read are as recent as the last attempt
            long readAt = currentTimeMillis();
            if (fetched != null) {
                cachedKeys = new CachedKeys(fetched, readAt);
            }
            lastJwkSetFetch = readAt;
        }
        return fetched != null;
    }

    /**
     * HTTP GET a URI and return the response body, or null on failure. Protected for test
     * overriding.
     */
    protected String fetchUri(String uri) throws IOException {
        try {
            Request req = new Request(Method.GET, new Reference(uri));
            Response resp = httpClient.handle(req);

            if (resp.getStatus().equals(Status.SUCCESS_OK)
                    && resp.getEntity() != null) {
                return resp.getEntity().getText();
            }

            Context.getCurrentLogger().log(Level.WARNING,
                    "HTTP {0} from {1}", new Object[] {resp.getStatus().getCode(), uri});
            if (resp.getEntity() != null) {
                // Unread, it would keep its connection: one more on every retry
                resp.getEntity().release();
            }
            return null;
        } catch (Exception e) {
            throw new IOException("Failed to fetch " + uri, e);
        }
    }

    Client getHttpClient() {
        return httpClient;
    }

    // ─── JWK Helpers ────────────────────────────────────────────────────────────

    private static boolean hasKeys(CachedKeys cached) {
        return cached != null && !cached.keys().getKeys().isEmpty();
    }

    static JWK findKey(JWKSet jwkSet, String kid) {
        if (kid != null) {
            return jwkSet.getKeyByKeyId(kid);
        }
        List<JWK> keys = jwkSet.getKeys();
        return keys.isEmpty() ? null : keys.get(0);
    }

    static JWSVerifier buildVerifier(JWK key) throws JOSEException {
        if (key instanceof RSAKey rsaKey) {
            return new RSASSAVerifier(rsaKey);
        }
        if (key instanceof ECKey ecKey) {
            return new ECDSAVerifier(ecKey);
        }
        return null;
    }

    private static String stripTrailingSlash(String uri) {
        return uri.endsWith("/") ? uri.substring(0, uri.length() - 1) : uri;
    }

    /**
     * Whether a token's audience names the expected resource. They match as written, or as the
     * same resource identifier with an empty path, which RFC 3986 (6.2.3) makes equivalent to
     * {@code /}: an authorization server may bind the token to {@code https://mcp.example.org/}
     * when the capability declares {@code https://mcp.example.org}, as MCP enterprise-managed
     * authorization's examples do. A non-empty path is compared as written, since
     * {@code /mcp} and {@code /mcp/} may name different resources.
     */
    static boolean sameResource(String audience, String expected) {
        if (audience == null || expected == null) {
            return false;
        }
        return audience.equals(expected)
                || withRootPath(audience).equals(withRootPath(expected));
    }

    /** The URI with {@code /} as its path when it has an authority and an empty path. */
    private static String withRootPath(String uri) {
        try {
            java.net.URI parsed = new java.net.URI(uri);
            if (parsed.getRawAuthority() != null && (parsed.getRawPath() == null
                    || parsed.getRawPath().isEmpty())) {
                return parsed.getScheme() + "://" + parsed.getRawAuthority() + "/"
                        + (parsed.getRawQuery() != null ? "?" + parsed.getRawQuery() : "")
                        + (parsed.getRawFragment() != null ? "#" + parsed.getRawFragment() : "");
            }
        } catch (java.net.URISyntaxException e) {
            // Not a URI: compared as written.
        }
        return uri;
    }

    /**
     * A key set and when it was read, kept together so that a request judges the age of the very
     * keys it searched, even when another one replaces them meanwhile.
     */
    record CachedKeys(JWKSet keys, long readAt) {
    }

    /** The authorization server gave no key to check a token with, so nothing is known about it. */
    static final class KeysUnavailableException extends Exception {

        private static final long serialVersionUID = 1L;

        KeysUnavailableException() {
            super("No key from the authorization server to check the token with");
        }
    }

}
