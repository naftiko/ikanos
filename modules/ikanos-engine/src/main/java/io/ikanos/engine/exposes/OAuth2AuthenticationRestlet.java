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
import java.util.Map;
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
import io.ikanos.engine.consumes.http.HttpClientAdapter;
import io.ikanos.engine.consumes.http.IkanosHttpClientHelper;
import io.ikanos.engine.util.SecureUris;
import io.ikanos.engine.util.Secrets;
import io.ikanos.spec.consumes.http.OAuth2AuthenticationSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Shared Restlet that implements OAuth 2.1 resource server authentication. Validates bearer tokens
 * issued by an external authorization server: JWTs against its JWKS ({@code tokenValidation: jwks},
 * the default), or any token by asking its introspection endpoint
 * ({@code tokenValidation: introspection}, RFC 7662, see {@link TokenIntrospection}).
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
     * The {@code Retry-After} of a request refused because the authorization server could not
     * answer an introspection, in seconds. Discovery of its metadata is retried at most this often.
     */
    static final int INTROSPECTION_RETRY_AFTER_SECONDS = 30;

    private final OAuth2AuthenticationSpec spec;
    private final Restlet next;
    /** Fetches the metadata and the JWKS; built again when the adapter restarts. */
    private volatile Client httpClient;

    private volatile JWKSet cachedJwkSet;
    private volatile long jwkSetTimestamp;
    private volatile String discoveredJwksUri;
    private volatile String discoveredIntrospectionEndpoint;
    private volatile long lastIntrospectionDiscovery;
    private volatile boolean initialized;

    /** With {@code tokenValidation: introspection}, what asks about tokens; {@code null} otherwise. */
    private final TokenIntrospection introspection;

    /** The declared {@code introspection.endpoint}, rendered from the bindings, or {@code null}. */
    private final String declaredIntrospectionEndpoint;

    private final Object initLock = new Object();
    /**
     * Held while the introspection endpoint is discovered. A request that finds it held gets a
     * 503 at once instead of waiting: requests never queue one discovery each (#1444).
     */
    private final java.util.concurrent.locks.ReentrantLock introspectionDiscovery =
            new java.util.concurrent.locks.ReentrantLock();

    /** Longest metadata document read in introspection mode, in bytes. */
    static final int MAX_METADATA_BYTES = 256 * 1024;
    private final Object jwkRefreshLock = new Object();

    public OAuth2AuthenticationRestlet(OAuth2AuthenticationSpec spec, Restlet next) {
        this(spec, next, Map.of(), null);
    }

    /**
     * @param bindings the capability's bindings, which the {@code introspection} credentials and
     *        endpoint render from
     */
    public OAuth2AuthenticationRestlet(OAuth2AuthenticationSpec spec, Restlet next,
            Map<String, Object> bindings) {
        this(spec, next, bindings, null);
    }

    /**
     * Test constructor — allows injecting a pre-loaded JWK set to bypass AS metadata discovery.
     */
    protected OAuth2AuthenticationRestlet(OAuth2AuthenticationSpec spec, Restlet next, JWKSet jwkSet) {
        this(spec, next, Map.of(), jwkSet);
    }

    protected OAuth2AuthenticationRestlet(OAuth2AuthenticationSpec spec, Restlet next,
            Map<String, Object> bindings, JWKSet jwkSet) {
        this(spec, next, bindings, jwkSet, null);
    }

    /**
     * Test constructor — allows injecting the {@link TokenIntrospection} of an introspection spec.
     */
    OAuth2AuthenticationRestlet(OAuth2AuthenticationSpec spec, Restlet next,
            Map<String, Object> bindings, JWKSet jwkSet, TokenIntrospection introspection) {
        this.spec = spec;
        this.next = next;
        this.httpClient = newHttpClient();

        if(jwkSet != null) {
            this.cachedJwkSet = jwkSet;
            this.jwkSetTimestamp = System.currentTimeMillis();
            this.initialized = true;
        }

        Map<String, Object> values = bindings != null ? bindings : Map.of();
        if (spec.usesIntrospection() && spec.getIntrospection() != null) {
            this.introspection = introspection != null ? introspection
                    : new TokenIntrospection(spec.getIntrospection(), values);
            this.declaredIntrospectionEndpoint =
                    Secrets.resolve(spec.getIntrospection().getEndpoint(), values);
        } else {
            this.introspection = null;
            this.declaredIntrospectionEndpoint = null;
        }
    }

    /**
     * The client that fetches the metadata and the JWKS. With introspection, a request waits on
     * the metadata discovery that finds the endpoint, holding the lock every other request
     * waits on, so it gets the introspection client's timeouts (#1444).
     */
    private Client newHttpClient() {
        Client client;
        if (spec.usesIntrospection()) {
            // The helper that can leave a redirect unfollowed, as the introspection client
            IkanosHttpClientHelper.ensureRegistered();
            client = new Client(TokenIntrospection.boundedContext(),
                    List.of(Protocol.HTTP, Protocol.HTTPS),
                    HttpClientAdapter.HTTP_CLIENT_HELPER_CLASS_NAME);
        } else {
            client = new Client(Protocol.HTTP, Protocol.HTTPS);
        }
        try {
            client.start();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to start HTTP client", e);
        }
        return client;
    }

    /**
     * Starts the clients again after {@link #stop()}: the adapter stops and starts this restlet
     * with its listener, so a restarted adapter validates tokens as before.
     */
    @Override
    public synchronized void start() throws Exception {
        if (httpClient == null || httpClient.isStopped()) {
            httpClient = newHttpClient();
        }
        if (introspection != null) {
            introspection.start();
        }
        super.start();
    }

    /** Stops the clients, with their connections and threads, when the adapter stops. */
    @Override
    public synchronized void stop() throws Exception {
        try {
            if (httpClient != null) {
                httpClient.stop();
            }
        } finally {
            if (introspection != null) {
                introspection.stop();
            }
            super.stop();
        }
    }

    @Override
    public void handle(Request request, Response response) {
        String token = extractBearerToken(request);
        if (token == null && request.getChallengeResponse() != null) {
            // A credential of another scheme is not used, nor kept on the request (#1444)
            request.setChallengeResponse(null);
        }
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
        } catch (Exception e) {
            Context.getCurrentLogger().log(Level.WARNING, "Token validation error", e);
            unauthorized(response, "invalid_token", "Token validation failed");
        }
    }

    void validateAndDispatch(String token, Request request, Response response)
            throws ParseException, JOSEException {
        String validationMode =
                spec.getTokenValidation() != null ? spec.getTokenValidation() : "jwks";

        if (OAuth2AuthenticationSpec.TOKEN_VALIDATION_INTROSPECTION.equals(validationMode)) {
            introspectAndDispatch(token, request, response);
            return;
        }

        SignedJWT jwt = SignedJWT.parse(token);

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

        dispatch(claims, token, request, response);
    }

    /**
     * Validates the token by introspection (RFC 7662, #1444): an active token goes through the
     * same claims checks as a JWT, and its answer's members are the claims the next restlet reads.
     * An inactive token, or an unreadable answer, gets {@code 401 invalid_token}; an authorization
     * server that cannot answer gets {@code 503} with {@code Retry-After}, so that the client keeps a
     * token that may still be valid, and the request never goes through.
     */
    void introspectAndDispatch(String token, Request request, Response response) {
        String endpoint = introspectionEndpoint();
        if (introspection == null || endpoint == null) {
            unavailable(response);
            return;
        }
        TokenIntrospection.Answer answer = introspection.introspect(endpoint, token);
        if (answer instanceof TokenIntrospection.Unavailable) {
            unavailable(response);
        } else if (answer instanceof TokenIntrospection.Inactive inactive) {
            unauthorized(response, "invalid_token", inactive.reason());
        } else if (answer instanceof TokenIntrospection.Active active) {
            String error = validateClaims(active.claims());
            if (error != null) {
                unauthorized(response, "invalid_token", error);
                return;
            }
            dispatch(active.claims(), token, request, response);
        }
    }

    /** Hands a request whose token passed validation to the next restlet. */
    private void dispatch(JWTClaimsSet claims, String token, Request request, Response response) {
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
        // Only a Bearer credential is a token: one of another scheme, such as a Basic password,
        // is never parsed, nor sent to an introspection endpoint (#1444)
        if (request.getChallengeResponse() != null
                && request.getChallengeResponse().getRawValue() != null) {
            ChallengeScheme scheme = request.getChallengeResponse().getScheme();
            if (scheme == null || !"Bearer".equalsIgnoreCase(scheme.getTechnicalName())) {
                return null;
            }
            String token = request.getChallengeResponse().getRawValue().trim();
            return token.isEmpty() ? null : token;
        }

        String authorization = request.getHeaders().getFirstValue("Authorization", true);
        if (authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String token = authorization.substring(7).trim();
            return token.isEmpty() ? null : token;
        }

        return null;
    }

    boolean verifySignature(SignedJWT jwt) throws JOSEException {
        String kid = jwt.getHeader().getKeyID();

        JWKSet keys = getCachedOrFetchJwkSet();
        if (keys == null) {
            return false;
        }

        JWK key = findKey(keys, kid);
        if (key == null) {
            keys = refreshJwkSet();
            if (keys != null) {
                key = findKey(keys, kid);
            }
        }

        if (key == null) {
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
     * Answers {@code 503} with {@code Retry-After}: the authorization server could not tell whether
     * the token is active. Restlet only writes {@code Retry-After} as a date.
     */
    void unavailable(Response response) {
        response.setStatus(Status.SERVER_ERROR_SERVICE_UNAVAILABLE);
        response.setRetryAfter(new Date(
                System.currentTimeMillis() + INTROSPECTION_RETRY_AFTER_SECONDS * 1000L));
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
        // Never a bare scheme: Restlet drops a challenge with nothing after it, so a request
        // without a Bearer token would get its 401 without WWW-Authenticate. A realm (RFC 6750
        // section 3) names the resource instead
        cr.setRawValue(params != null && !params.isEmpty() ? params
                : "realm=\"" + escapeBearerChallengeParamValue(
                        spec.getResource() != null ? spec.getResource() : "ikanos") + "\"");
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

    void ensureInitialized() {
        if (initialized) {
            return;
        }
        if (introspection != null) {
            initializeIntrospection();
            return;
        }
        synchronized (initLock) {
            if (initialized) {
                return;
            }
            try {
                discoverAsMetadata();
                if (discoveredJwksUri != null) {
                    fetchAndCacheJwkSet(discoveredJwksUri);
                }
                initialized = true;
            } catch (Exception e) {
                Context.getCurrentLogger().log(Level.WARNING, "AS metadata discovery failed", e);
            }
        }
    }

    /**
     * Discovers the introspection endpoint, unless one is declared. Until the metadata gives
     * one, discovery is tried at most once every {@value #INTROSPECTION_RETRY_AFTER_SECONDS}
     * seconds, counted from when the last attempt ended, and requests get {@code 503} meanwhile.
     * A request that comes while a discovery runs gets its {@code 503} at once.
     */
    private void initializeIntrospection() {
        if (declaredIntrospectionEndpoint != null) {
            initialized = true;
            return;
        }
        if (!introspectionDiscovery.tryLock()) {
            return;
        }
        try {
            if (initialized) {
                return;
            }
            long last = lastIntrospectionDiscovery;
            if (last != 0L
                    && currentTimeMillis() - last < INTROSPECTION_RETRY_AFTER_SECONDS * 1000L) {
                return;
            }
            try {
                discoverAsMetadata();
            } catch (IOException e) {
                Context.getCurrentLogger().log(Level.WARNING, "AS metadata discovery failed", e);
            } finally {
                lastIntrospectionDiscovery = currentTimeMillis();
            }
            if (discoveredIntrospectionEndpoint != null) {
                initialized = true;
            } else {
                Context.getCurrentLogger().log(Level.WARNING,
                        "No introspection_endpoint in the metadata of {0}",
                        spec.getAuthorizationServerUri());
            }
        } finally {
            introspectionDiscovery.unlock();
        }
    }

    /** The time discovery attempts are counted with; overridden by tests. */
    long currentTimeMillis() {
        return System.currentTimeMillis();
    }

    /**
     * Whether a discovered {@code introspection_endpoint} may receive the tokens and the client
     * secret, as {@link #isSafeIntrospectionEndpoint} decides.
     */
    boolean acceptsDiscoveredIntrospectionEndpoint(String endpoint) {
        return isSafeIntrospectionEndpoint(endpoint, spec.getAuthorizationServerUri());
    }

    /**
     * Whether an introspection endpoint, declared or discovered, may receive the tokens and the
     * client secret: {@code https://}, {@code http://} on the loopback interface, or on the same
     * origin (scheme, host and port) as {@code authorizationServerUri}, which the capability
     * declares. Any other {@code http://} URL would send them in clear text to another host.
     */
    static boolean isSafeIntrospectionEndpoint(String endpoint, String authorizationServerUri) {
        if (endpoint == null || endpoint.isBlank()) {
            return false;
        }
        if (SecureUris.isHttpsOrLoopback(endpoint)) {
            return true;
        }
        if (authorizationServerUri == null) {
            return false;
        }
        try {
            java.net.URI candidate = new java.net.URI(endpoint);
            java.net.URI issuer = new java.net.URI(authorizationServerUri);
            return candidate.getScheme() != null
                    && candidate.getScheme().equalsIgnoreCase(issuer.getScheme())
                    && candidate.getRawAuthority() != null
                    && candidate.getRawAuthority().equalsIgnoreCase(issuer.getRawAuthority())
                    && candidate.getRawUserInfo() == null;
        } catch (java.net.URISyntaxException e) {
            return false;
        }
    }

    /** The declared introspection endpoint, else the discovered one, or {@code null}. */
    String introspectionEndpoint() {
        return declaredIntrospectionEndpoint != null ? declaredIntrospectionEndpoint
                : discoveredIntrospectionEndpoint;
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
                if (metadata.has("jwks_uri")) {
                    discoveredJwksUri = metadata.get("jwks_uri").asString();
                }
                if (metadata.hasNonNull("introspection_endpoint")) {
                    String endpoint = metadata.get("introspection_endpoint").asString();
                    if (acceptsDiscoveredIntrospectionEndpoint(endpoint)) {
                        discoveredIntrospectionEndpoint = endpoint;
                    } else {
                        Context.getCurrentLogger().log(Level.WARNING,
                                "Ignoring the introspection_endpoint of {0}: it is neither"
                                        + " https://, on the loopback interface, nor on the"
                                        + " authorization server's own origin",
                                baseUri);
                    }
                }
            } catch (JacksonException e) {
                Context.getCurrentLogger().log(Level.WARNING, "Failed to parse AS metadata", e);
            }
        }
    }

    JWKSet getCachedOrFetchJwkSet() {
        if (cachedJwkSet != null) {
            long elapsed = System.currentTimeMillis() - jwkSetTimestamp;
            if (elapsed < JWKS_CACHE_TTL_MS) {
                return cachedJwkSet;
            }
            return refreshJwkSet();
        }

        if (discoveredJwksUri != null) {
            return refreshJwkSet();
        }

        return null;
    }

    JWKSet refreshJwkSet() {
        if (discoveredJwksUri == null) {
            return cachedJwkSet;
        }

        long now = System.currentTimeMillis();
        if (cachedJwkSet != null && (now - jwkSetTimestamp) < JWKS_MIN_REFRESH_MS) {
            return cachedJwkSet;
        }

        synchronized (jwkRefreshLock) {
            if (cachedJwkSet != null && (System.currentTimeMillis() - jwkSetTimestamp) < JWKS_MIN_REFRESH_MS) {
                return cachedJwkSet;
            }
            try {
                fetchAndCacheJwkSet(discoveredJwksUri);
            } catch (IOException e) {
                Context.getCurrentLogger().log(Level.WARNING, "JWKS refresh failed", e);
            }
            return cachedJwkSet;
        }
    }

    void fetchAndCacheJwkSet(String jwksUri) throws IOException {
        String body = fetchUri(jwksUri);
        if (body != null) {
            try {
                cachedJwkSet = JWKSet.parse(body);
                jwkSetTimestamp = System.currentTimeMillis();
            } catch (ParseException e) {
                throw new IOException("Failed to parse JWKS", e);
            }
        }
    }

    /**
     * HTTP GET a URI and return the response body, or null on failure. Protected for test
     * overriding.
     */
    protected String fetchUri(String uri) throws IOException {
        if (introspection != null) {
            return fetchBounded(uri);
        }
        try {
            Request req = new Request(Method.GET, new Reference(uri));
            Response resp = httpClient.handle(req);

            if (resp.getStatus().equals(Status.SUCCESS_OK)
                    && resp.getEntity() != null) {
                return resp.getEntity().getText();
            }

            Context.getCurrentLogger().log(Level.WARNING,
                    "HTTP {0} from {1}", new Object[] {resp.getStatus().getCode(), uri});
            return null;
        } catch (Exception e) {
            throw new IOException("Failed to fetch " + uri, e);
        }
    }

    /**
     * In introspection mode, the metadata decides where the client secret goes: it is fetched
     * without following a redirect, within the introspection deadline, and bounded in size.
     */
    private String fetchBounded(String uri) throws IOException {
        Request req = new Request(Method.GET, new Reference(uri));
        req.getAttributes().put(IkanosHttpClientHelper.NO_REDIRECTS, Boolean.TRUE);
        BoundedExchange.Result result;
        try {
            result = BoundedExchange.exchange(httpClient, req, TokenIntrospection.DEADLINE_MS,
                    MAX_METADATA_BYTES);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new IOException("No whole answer from " + uri + " within "
                    + TokenIntrospection.DEADLINE_MS / 1000 + " s", e);
        }
        if (!Status.SUCCESS_OK.equals(result.status()) || result.tooLarge()) {
            Context.getCurrentLogger().log(Level.WARNING, "HTTP {0} from {1}{2}",
                    new Object[] {result.status().getCode(), uri,
                            result.tooLarge() ? " (too large)" : ""});
            return null;
        }
        return result.body();
    }

    Client getHttpClient() {
        return httpClient;
    }

    // ─── JWK Helpers ────────────────────────────────────────────────────────────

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

}
