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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Date;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.restlet.Client;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.Method;
import org.restlet.data.Status;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.ikanos.spec.consumes.http.OAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.http.OAuth2IntrospectionSpec;
import io.ikanos.spec.exposes.AuthorizationSpec;

/**
 * Unit tests for the shared {@link OAuth2AuthenticationRestlet}. Validates JWT signature
 * verification, claims validation, and WWW-Authenticate header generation.
 */
class OAuth2AuthenticationRestletTest {

    private static RSAKey rsaJWK;
    private static RSAKey rsaPublicJWK;
    private static JWKSet jwkSet;

    @BeforeAll
    static void generateKeys() throws Exception {
        rsaJWK = new RSAKeyGenerator(2048).keyID("test-key-1").generate();
        rsaPublicJWK = rsaJWK.toPublicJWK();
        jwkSet = new JWKSet(rsaPublicJWK);
    }

    @Test
    void handleShouldRejectRequestWithoutBearerToken() {
        OAuth2AuthenticationRestlet restlet = buildRestlet(minimalSpec());

        Request request = new Request(Method.POST, "http://localhost/mcp");
        Response response = new Response(request);

        restlet.handle(request, response);

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, response.getStatus());
        assertFalse(response.getChallengeRequests().isEmpty(),
                "Should include a Bearer challenge");
        assertEquals("Bearer",
                response.getChallengeRequests().get(0).getScheme().getTechnicalName());
    }

    @Test
    void handleShouldAcceptValidJwt() throws Exception {
        TrackingRestlet tracker = new TrackingRestlet();
        OAuth2AuthenticationRestlet restlet = buildRestlet(minimalSpec(), tracker);

        String token = signedJwt(new JWTClaimsSet.Builder()
                .issuer("https://auth.example.com")
                .audience("https://mcp.example.com/mcp")
                .expirationTime(futureDate())
                .build());

        Request request = bearerRequest(token);
        Response response = new Response(request);

        restlet.handle(request, response);

        assertTrue(tracker.wasCalled(), "Valid JWT should delegate to next restlet");
    }

    @Test
    void handleShouldExposeValidatedClaimsToTheNextRestlet() throws Exception {
        OAuth2AuthenticationRestlet restlet = buildRestlet(minimalSpec(), new TrackingRestlet());

        String token = signedJwt(new JWTClaimsSet.Builder()
                .issuer("https://auth.example.com")
                .audience("https://mcp.example.com/mcp")
                .subject("agent-42")
                .expirationTime(futureDate())
                .build());

        Request request = bearerRequest(token);
        restlet.handle(request, new Response(request));

        Object claims = request.getAttributes().get(
                OAuth2AuthenticationRestlet.VALIDATED_CLAIMS_ATTRIBUTE);
        assertTrue(claims instanceof JWTClaimsSet, "Validated claims should be on the request");
        assertEquals("agent-42", ((JWTClaimsSet) claims).getSubject());
    }

    @Test
    void handleShouldNotExposeClaimsOfARejectedToken() throws Exception {
        OAuth2AuthenticationRestlet restlet = buildRestlet(minimalSpec());

        String token = signedJwt(new JWTClaimsSet.Builder()
                .issuer("https://auth.example.com")
                .audience("https://gateway.example.com")
                .subject("agent-42")
                .expirationTime(futureDate())
                .build());

        Request request = bearerRequest(token);
        restlet.handle(request, new Response(request));

        assertFalse(request.getAttributes().containsKey(
                OAuth2AuthenticationRestlet.VALIDATED_CLAIMS_ATTRIBUTE));
    }

    @Test
    void handleShouldRejectExpiredJwt() throws Exception {
        OAuth2AuthenticationRestlet restlet = buildRestlet(minimalSpec());

        String token = signedJwt(new JWTClaimsSet.Builder()
                .issuer("https://auth.example.com")
                .audience("https://mcp.example.com/mcp")
                .expirationTime(new Date(System.currentTimeMillis() - 60_000))
                .build());

        Request request = bearerRequest(token);
        Response response = new Response(request);

        restlet.handle(request, response);

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, response.getStatus());
        String rawValue = response.getChallengeRequests().get(0).getRawValue();
        assertTrue(rawValue.contains("invalid_token"));
        assertTrue(rawValue.contains("Token expired"));
    }

    @Test
    void handleShouldRejectInvalidIssuer() throws Exception {
        OAuth2AuthenticationRestlet restlet = buildRestlet(minimalSpec());

        String token = signedJwt(new JWTClaimsSet.Builder()
                .issuer("https://wrong-issuer.example.com")
                .audience("https://mcp.example.com/mcp")
                .expirationTime(futureDate())
                .build());

        Request request = bearerRequest(token);
        Response response = new Response(request);

        restlet.handle(request, response);

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, response.getStatus());
        String rawValue = response.getChallengeRequests().get(0).getRawValue();
        assertTrue(rawValue.contains("Invalid issuer"));
    }

    @Test
    void handleShouldRejectInvalidAudience() throws Exception {
        OAuth2AuthenticationRestlet restlet = buildRestlet(minimalSpec());

        String token = signedJwt(new JWTClaimsSet.Builder()
                .issuer("https://auth.example.com")
                .audience("https://wrong-audience.example.com")
                .expirationTime(futureDate())
                .build());

        Request request = bearerRequest(token);
        Response response = new Response(request);

        restlet.handle(request, response);

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, response.getStatus());
        String rawValue = response.getChallengeRequests().get(0).getRawValue();
        assertTrue(rawValue.contains("Invalid audience"));
    }

    @Test
    void handleShouldAcceptAnAudienceThatAddsARootPathToTheResource() throws Exception {
        // #1153: an authorization server may bind the token to "https://mcp.example.com/", the
        // same resource as a declared "https://mcp.example.com" (RFC 3986, 6.2.3)
        OAuth2AuthenticationSpec spec = minimalSpec();
        spec.setResource("https://mcp.example.com");
        OAuth2AuthenticationRestlet restlet = buildRestlet(spec);
        String token = signedJwt(new JWTClaimsSet.Builder()
                .issuer("https://auth.example.com")
                .audience("https://mcp.example.com/")
                .expirationTime(futureDate())
                .build());
        Request request = bearerRequest(token);
        Response response = new Response(request);

        restlet.handle(request, response);

        assertEquals(Status.SUCCESS_OK, response.getStatus());
    }

    @Test
    void handleShouldRejectAnAudienceThatAddsASlashToAResourcePath() throws Exception {
        // "/mcp/" and "/mcp" may name different resources: only an empty path is the root
        OAuth2AuthenticationRestlet restlet = buildRestlet(minimalSpec());
        String token = signedJwt(new JWTClaimsSet.Builder()
                .issuer("https://auth.example.com")
                .audience("https://mcp.example.com/mcp/")
                .expirationTime(futureDate())
                .build());
        Request request = bearerRequest(token);
        Response response = new Response(request);

        restlet.handle(request, response);

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, response.getStatus());
    }

    @Test
    void sameResourceShouldTreatAnEmptyPathAsTheRoot() {
        assertTrue(OAuth2AuthenticationRestlet.sameResource("https://mcp.example.com/",
                "https://mcp.example.com"));
        assertTrue(OAuth2AuthenticationRestlet.sameResource("https://mcp.example.com",
                "https://mcp.example.com/"));
        assertTrue(OAuth2AuthenticationRestlet.sameResource("https://mcp.example.com:8443/",
                "https://mcp.example.com:8443"));
    }

    @Test
    void sameResourceShouldTellApartDifferentResources() {
        assertFalse(OAuth2AuthenticationRestlet.sameResource("https://mcp.example.com/mcp",
                "https://mcp.example.com"));
        assertFalse(OAuth2AuthenticationRestlet.sameResource("https://other.example.com/",
                "https://mcp.example.com"));
        assertFalse(OAuth2AuthenticationRestlet.sameResource(null, "https://mcp.example.com"));
        assertFalse(OAuth2AuthenticationRestlet.sameResource("urn:example:mcp",
                "urn:example:mcp/"), "A URN has no authority: compared as written");
    }

    @Test
    void handleShouldAcceptJwtLackingSomeRecognizedScopes() throws Exception {
        // #999: the adapter's scopes are the ones it recognizes, not scopes every call requires
        OAuth2AuthenticationSpec spec = minimalSpec();
        spec.setScopes(List.of("tools:read", "tools:execute"));
        TrackingRestlet tracker = new TrackingRestlet();
        OAuth2AuthenticationRestlet restlet = buildRestlet(spec, tracker);

        String token = signedJwt(new JWTClaimsSet.Builder()
                .issuer("https://auth.example.com")
                .audience("https://mcp.example.com/mcp")
                .expirationTime(futureDate())
                .claim("scope", "tools:read")
                .build());

        Request request = bearerRequest(token);
        Response response = new Response(request);

        restlet.handle(request, response);

        assertTrue(tracker.wasCalled(), "A recognized scope is not required on every call");
        assertEquals(Status.SUCCESS_OK, response.getStatus());
    }

    @Test
    void handleShouldAnswerInsufficientScopeChallengeWhenTheRequestIsDenied() throws Exception {
        OAuth2AuthenticationSpec spec = minimalSpec();
        spec.setScopes(List.of("tools:read", "tools:execute"));
        AuthorizationSpec requirement =
                new AuthorizationSpec(List.of("tools:execute"), null);
        Restlet guarded = new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                if (AccessControl.enforce(requirement, request, response)) {
                    response.setStatus(Status.SUCCESS_OK);
                }
            }
        };
        OAuth2AuthenticationRestlet restlet = buildRestlet(spec, guarded);

        String token = signedJwt(new JWTClaimsSet.Builder()
                .issuer("https://auth.example.com")
                .audience("https://mcp.example.com/mcp")
                .expirationTime(futureDate())
                .claim("scope", "tools:read")
                .build());

        Request request = bearerRequest(token);
        Response response = new Response(request);

        restlet.handle(request, response);

        assertEquals(Status.CLIENT_ERROR_FORBIDDEN, response.getStatus());
        String rawValue = response.getChallengeRequests().get(0).getRawValue();
        assertTrue(rawValue.contains("error=\"insufficient_scope\""), rawValue);
        assertTrue(rawValue.contains("scope=\"tools:execute\""), rawValue);
    }

    @Test
    void handleShouldOmitScopeParameterWhenOnlyClaimsAreRequired() throws Exception {
        AuthorizationSpec requirement =
                new AuthorizationSpec(null, java.util.Map.of("roles", List.of("admin")));
        Restlet guarded = new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                AccessControl.enforce(requirement, request, response);
            }
        };
        OAuth2AuthenticationRestlet restlet = buildRestlet(minimalSpec(), guarded);

        String token = signedJwt(new JWTClaimsSet.Builder()
                .issuer("https://auth.example.com")
                .audience("https://mcp.example.com/mcp")
                .expirationTime(futureDate())
                .claim("roles", List.of("viewer"))
                .build());

        Request request = bearerRequest(token);
        Response response = new Response(request);

        restlet.handle(request, response);

        assertEquals(Status.CLIENT_ERROR_FORBIDDEN, response.getStatus());
        String rawValue = response.getChallengeRequests().get(0).getRawValue();
        assertTrue(rawValue.contains("insufficient_scope"), rawValue);
        assertFalse(rawValue.contains("scope=\""), rawValue);
    }

    @Test
    void handleShouldAcceptJwtWithAllRequiredScopes() throws Exception {
        OAuth2AuthenticationSpec spec = minimalSpec();
        spec.setScopes(List.of("tools:read", "tools:execute"));
        TrackingRestlet tracker = new TrackingRestlet();
        OAuth2AuthenticationRestlet restlet = buildRestlet(spec, tracker);

        String token = signedJwt(new JWTClaimsSet.Builder()
                .issuer("https://auth.example.com")
                .audience("https://mcp.example.com/mcp")
                .expirationTime(futureDate())
                .claim("scope", "tools:read tools:execute admin")
                .build());

        Request request = bearerRequest(token);
        Response response = new Response(request);

        restlet.handle(request, response);

        assertTrue(tracker.wasCalled(), "JWT with all required scopes should pass");
    }

    @Test
    void handleShouldRejectJwtWithInvalidSignature() throws Exception {
        OAuth2AuthenticationRestlet restlet = buildRestlet(minimalSpec());

        RSAKey otherKey = new RSAKeyGenerator(2048).keyID("other-key").generate();
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("other-key").build(),
                new JWTClaimsSet.Builder()
                        .issuer("https://auth.example.com")
                        .audience("https://mcp.example.com/mcp")
                        .expirationTime(futureDate())
                        .build());
        jwt.sign(new RSASSASigner(otherKey));
        String token = jwt.serialize();

        Request request = bearerRequest(token);
        Response response = new Response(request);

        restlet.handle(request, response);

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, response.getStatus());
    }

    @Test
    void handleShouldUseAudienceFieldWhenConfigured() throws Exception {
        OAuth2AuthenticationSpec spec = minimalSpec();
        spec.setAudience("custom-audience");
        TrackingRestlet tracker = new TrackingRestlet();
        OAuth2AuthenticationRestlet restlet = buildRestlet(spec, tracker);

        String token = signedJwt(new JWTClaimsSet.Builder()
                .issuer("https://auth.example.com")
                .audience("custom-audience")
                .expirationTime(futureDate())
                .build());

        Request request = bearerRequest(token);
        Response response = new Response(request);

        restlet.handle(request, response);

        assertTrue(tracker.wasCalled(),
                "JWT with matching custom audience should be accepted");
    }

    @Test
    void handleShouldRejectMalformedJwt() {
        OAuth2AuthenticationRestlet restlet = buildRestlet(minimalSpec());

        Request request = bearerRequest("not.a.valid.jwt");
        Response response = new Response(request);

        restlet.handle(request, response);

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, response.getStatus());
    }

    @Test
    void validateClaimsShouldPassWhenNoScopesConfigured() throws Exception {
        OAuth2AuthenticationRestlet restlet = buildRestlet(minimalSpec());

        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer("https://auth.example.com")
                .audience("https://mcp.example.com/mcp")
                .expirationTime(futureDate())
                .build();

        assertNull(restlet.validateClaims(claims),
                "No scopes configured should not trigger scope validation");
    }

    @Test
    void findKeyShouldReturnFirstKeyWhenNoKid() {
        JWKSet keys = new JWKSet(rsaPublicJWK);
        assertNotNull(OAuth2AuthenticationRestlet.findKey(keys, null));
    }

    @Test
    void findKeyShouldReturnNullForUnknownKid() {
        JWKSet keys = new JWKSet(rsaPublicJWK);
        assertNull(OAuth2AuthenticationRestlet.findKey(keys, "unknown-kid"));
    }

    @Test
    void buildBearerChallengeParamsShouldReturnEmptyWhenNoParams() {
        OAuth2AuthenticationRestlet restlet = buildRestlet(minimalSpec());
        assertEquals("", restlet.buildBearerChallengeParams(null, null, null));
    }

    @Test
    void buildBearerChallengeParamsShouldIncludeErrorAndDescription() {
        OAuth2AuthenticationRestlet restlet = buildRestlet(minimalSpec());
        String params = restlet.buildBearerChallengeParams("invalid_token", "Token expired", null);
        assertTrue(params.contains("error=\"invalid_token\""));
        assertTrue(params.contains("error_description=\"Token expired\""));
    }

    @Test
    void extractBearerTokenShouldReturnNullWithoutAuthorizationHeader() {
        OAuth2AuthenticationRestlet restlet = buildRestlet(minimalSpec());
        Request request = new Request(Method.POST, "http://localhost/mcp");
        assertNull(restlet.extractBearerToken(request));
    }

    @Test
    void extractBearerTokenShouldExtractFromAuthorizationHeader() {
        OAuth2AuthenticationRestlet restlet = buildRestlet(minimalSpec());
        Request request = bearerRequest("my-token-123");
        assertEquals("my-token-123", restlet.extractBearerToken(request));
    }

    @Test
    void handleShouldAcceptJwtWithoutScopeClaimWhenAdapterListsScopes() throws Exception {
        // #999: scopes are required with 'authorization', not by the adapter's authentication.scopes
        OAuth2AuthenticationSpec spec = minimalSpec();
        spec.setScopes(List.of("tools:read"));
        TrackingRestlet tracker = new TrackingRestlet();
        OAuth2AuthenticationRestlet restlet = buildRestlet(spec, tracker);

        String token = signedJwt(new JWTClaimsSet.Builder()
                .issuer("https://auth.example.com")
                .audience("https://mcp.example.com/mcp")
                .expirationTime(futureDate())
                .build());

        Request request = bearerRequest(token);
        Response response = new Response(request);

        restlet.handle(request, response);

        assertTrue(tracker.wasCalled());
    }

    @Test
    void handleShouldRejectJwtWithNotBeforeInFuture() throws Exception {
        OAuth2AuthenticationRestlet restlet = buildRestlet(minimalSpec());

        String token = signedJwt(new JWTClaimsSet.Builder()
                .issuer("https://auth.example.com")
                .audience("https://mcp.example.com/mcp")
                .expirationTime(futureDate())
                .notBeforeTime(new Date(System.currentTimeMillis() + 300_000))
                .build());

        Request request = bearerRequest(token);
        Response response = new Response(request);

        restlet.handle(request, response);

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, response.getStatus());
        String rawValue = response.getChallengeRequests().get(0).getRawValue();
        assertTrue(rawValue.contains("invalid_token"));
        assertTrue(rawValue.contains("Token not yet valid"));
    }

    @Test
    void handleShouldAcceptJwtWithNotBeforeInPast() throws Exception {
        TrackingRestlet tracker = new TrackingRestlet();
        OAuth2AuthenticationRestlet restlet = buildRestlet(minimalSpec(), tracker);

        String token = signedJwt(new JWTClaimsSet.Builder()
                .issuer("https://auth.example.com")
                .audience("https://mcp.example.com/mcp")
                .expirationTime(futureDate())
                .notBeforeTime(new Date(System.currentTimeMillis() - 60_000))
                .build());

        Request request = bearerRequest(token);
        Response response = new Response(request);

        restlet.handle(request, response);

        assertTrue(tracker.wasCalled(), "JWT with nbf in the past should be accepted");
    }

    @Test
    void handleShouldRejectJwtWithMissingIssuerClaim() throws Exception {
        OAuth2AuthenticationRestlet restlet = buildRestlet(minimalSpec());

        String token = signedJwt(new JWTClaimsSet.Builder()
                .audience("https://mcp.example.com/mcp")
                .expirationTime(futureDate())
                .build());

        Request request = bearerRequest(token);
        Response response = new Response(request);

        restlet.handle(request, response);

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, response.getStatus());
        String rawValue = response.getChallengeRequests().get(0).getRawValue();
        assertTrue(rawValue.contains("Invalid issuer"));
    }

    @Test
    void handleShouldAcceptIssuerWithTrailingSlash() throws Exception {
        TrackingRestlet tracker = new TrackingRestlet();
        OAuth2AuthenticationRestlet restlet = buildRestlet(minimalSpec(), tracker);

        String token = signedJwt(new JWTClaimsSet.Builder()
                .issuer("https://auth.example.com/")
                .audience("https://mcp.example.com/mcp")
                .expirationTime(futureDate())
                .build());

        Request request = bearerRequest(token);
        Response response = new Response(request);

        restlet.handle(request, response);

        assertTrue(tracker.wasCalled(),
                "Issuer with trailing slash should match configured issuer without trailing slash");
    }

    // ─── Token introspection (#1444) ────────────────────────────────────────────

    private static final String INTROSPECTION_ENDPOINT = "https://auth.example.com/introspect";

    @Test
    void handleShouldDispatchAnActiveIntrospectedToken() {
        TrackingRestlet tracker = new TrackingRestlet();
        OAuth2AuthenticationRestlet restlet = introspectionRestlet(tracker,
                answers("{\"active\":true,\"iss\":\"https://auth.example.com\","
                        + "\"aud\":\"https://mcp.example.com/mcp\",\"sub\":\"agent-42\","
                        + "\"exp\":" + futureEpochSeconds() + "}"));

        Request request = bearerRequest("opaque-token");
        restlet.handle(request, new Response(request));

        assertTrue(tracker.wasCalled(), "An active token should reach the next restlet");
        JWTClaimsSet claims = (JWTClaimsSet) request.getAttributes()
                .get(OAuth2AuthenticationRestlet.VALIDATED_CLAIMS_ATTRIBUTE);
        assertEquals("agent-42", claims.getSubject());
    }

    @Test
    void handleShouldRefuseAnInactiveIntrospectedTokenAsInvalid() {
        TrackingRestlet tracker = new TrackingRestlet();
        OAuth2AuthenticationRestlet restlet =
                introspectionRestlet(tracker, answers("{\"active\":false}"));

        Request request = bearerRequest("revoked-token");
        Response response = new Response(request);
        restlet.handle(request, response);

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, response.getStatus());
        assertTrue(response.getChallengeRequests().get(0).getRawValue()
                .contains("error=\"invalid_token\""));
        assertFalse(tracker.wasCalled());
    }

    @Test
    void handleShouldAnswerServiceUnavailableWhenTheAuthorizationServerCannotAnswer() {
        TrackingRestlet tracker = new TrackingRestlet();
        OAuth2AuthenticationRestlet restlet = introspectionRestlet(tracker,
                new StubIntrospection(token -> new TokenIntrospection.Unavailable("down")));

        Request request = bearerRequest("opaque-token");
        Response response = new Response(request);
        restlet.handle(request, response);

        assertEquals(Status.SERVER_ERROR_SERVICE_UNAVAILABLE, response.getStatus());
        assertNotNull(response.getRetryAfter(), "A 503 should carry Retry-After");
        assertTrue(response.getChallengeRequests().isEmpty(),
                "A 503 should not tell the client to drop its token");
        assertFalse(tracker.wasCalled());
    }

    @Test
    void handleShouldRefuseAnActiveIntrospectedTokenForAnotherAudience() {
        OAuth2AuthenticationRestlet restlet = introspectionRestlet(new TrackingRestlet(),
                answers("{\"active\":true,\"iss\":\"https://auth.example.com\","
                        + "\"aud\":\"https://other.example.com\"}"));

        Request request = bearerRequest("opaque-token");
        Response response = new Response(request);
        restlet.handle(request, response);

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, response.getStatus());
        assertTrue(response.getChallengeRequests().get(0).getRawValue()
                .contains("Invalid audience"));
    }

    @Test
    void handleShouldRefuseAnActiveIntrospectedTokenFromAnotherIssuer() {
        OAuth2AuthenticationRestlet restlet = introspectionRestlet(new TrackingRestlet(),
                answers("{\"active\":true,\"iss\":\"https://evil.example.com\","
                        + "\"aud\":\"https://mcp.example.com/mcp\"}"));

        Request request = bearerRequest("opaque-token");
        Response response = new Response(request);
        restlet.handle(request, response);

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, response.getStatus());
        assertTrue(response.getChallengeRequests().get(0).getRawValue()
                .contains("Invalid issuer"));
    }

    @Test
    void handleShouldRefuseAnActiveIntrospectedTokenPastItsExpiry() {
        OAuth2AuthenticationRestlet restlet = introspectionRestlet(new TrackingRestlet(),
                answers("{\"active\":true,\"iss\":\"https://auth.example.com\","
                        + "\"aud\":[\"https://mcp.example.com/mcp\"],\"exp\":"
                        + (System.currentTimeMillis() / 1000 - 60) + "}"));

        Request request = bearerRequest("opaque-token");
        Response response = new Response(request);
        restlet.handle(request, response);

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, response.getStatus());
        assertTrue(response.getChallengeRequests().get(0).getRawValue()
                .contains("Token expired"));
    }

    @Test
    void handleShouldAskTheDiscoveredIntrospectionEndpoint() {
        List<String> endpoints = new java.util.concurrent.CopyOnWriteArrayList<>();
        StubIntrospection stub = new StubIntrospection(token -> activeAnswer(), endpoints);
        OAuth2AuthenticationRestlet restlet = new OAuth2AuthenticationRestlet(
                introspectionSpec(null), new TrackingRestlet(), Map.of(), null, stub) {
            @Override
            protected String fetchUri(String uri) {
                return uri.endsWith("/.well-known/oauth-authorization-server")
                        ? "{\"issuer\":\"https://auth.example.com\",\"introspection_endpoint\":"
                                + "\"https://auth.example.com/oauth/introspect\"}"
                        : null;
            }
        };

        Request request = bearerRequest("opaque-token");
        restlet.handle(request, new Response(request));

        assertEquals(List.of("https://auth.example.com/oauth/introspect"), endpoints);
    }

    @Test
    void handleShouldAskTheDeclaredEndpointWithoutDiscovery() {
        List<String> endpoints = new java.util.concurrent.CopyOnWriteArrayList<>();
        List<String> fetched = new java.util.concurrent.CopyOnWriteArrayList<>();
        StubIntrospection stub = new StubIntrospection(token -> activeAnswer(), endpoints);
        OAuth2AuthenticationRestlet restlet = new OAuth2AuthenticationRestlet(
                introspectionSpec("{{INTROSPECTION_URL}}"), new TrackingRestlet(),
                Map.of("INTROSPECTION_URL", INTROSPECTION_ENDPOINT), null, stub) {
            @Override
            protected String fetchUri(String uri) {
                fetched.add(uri);
                return null;
            }
        };

        Request request = bearerRequest("opaque-token");
        restlet.handle(request, new Response(request));

        assertEquals(List.of(INTROSPECTION_ENDPOINT), endpoints);
        assertTrue(fetched.isEmpty(), "A declared endpoint should not need discovery: " + fetched);
    }

    @Test
    void handleShouldAnswerServiceUnavailableWhenNoIntrospectionEndpointIsDiscovered() {
        TrackingRestlet tracker = new TrackingRestlet();
        OAuth2AuthenticationRestlet restlet = new OAuth2AuthenticationRestlet(
                introspectionSpec(null), tracker, Map.of(), null,
                new StubIntrospection(token -> activeAnswer())) {
            @Override
            protected String fetchUri(String uri) {
                return "{\"issuer\":\"https://auth.example.com\"}";
            }
        };

        Request request = bearerRequest("opaque-token");
        Response response = new Response(request);
        restlet.handle(request, response);

        assertEquals(Status.SERVER_ERROR_SERVICE_UNAVAILABLE, response.getStatus());
        assertFalse(tracker.wasCalled());
    }

    @Test
    void handleShouldNotRetryDiscoveryOnEveryRequestWhileItFails() {
        List<String> fetched = new java.util.concurrent.CopyOnWriteArrayList<>();
        OAuth2AuthenticationRestlet restlet = new OAuth2AuthenticationRestlet(
                introspectionSpec(null), new TrackingRestlet(), Map.of(), null,
                new StubIntrospection(token -> activeAnswer())) {
            @Override
            protected String fetchUri(String uri) {
                fetched.add(uri);
                return null;
            }
        };

        for (int i = 0; i < 3; i++) {
            Request request = bearerRequest("opaque-token");
            restlet.handle(request, new Response(request));
        }

        // One discovery: both well-known documents, once
        assertEquals(2, fetched.size(), fetched.toString());
    }

    @Test
    void handleShouldAnswer503WithinTheTimeoutWhenTheIntrospectionEndpointNeverAnswers()
            throws Exception {
        try (TokenIntrospectionTest.SilentServer silent =
                new TokenIntrospectionTest.SilentServer()) {
            TrackingRestlet tracker = new TrackingRestlet();
            OAuth2AuthenticationRestlet restlet = new OAuth2AuthenticationRestlet(
                    introspectionSpec(silent.endpoint()), tracker,
                    Map.of("CLIENT_SECRET", "s3cret"));
            try {
                Request request = bearerRequest("opaque-token");
                Response response = new Response(request);
                long started = System.nanoTime();
                restlet.handle(request, response);
                long elapsedMs = (System.nanoTime() - started) / 1_000_000;

                assertEquals(Status.SERVER_ERROR_SERVICE_UNAVAILABLE, response.getStatus());
                assertNotNull(response.getRetryAfter());
                assertFalse(tracker.wasCalled());
                // Within the 10 s idle timeout, with room for a loaded machine, and well before
                // the connector's 30 s default
                assertTrue(elapsedMs < 25_000, "waited " + elapsedMs + " ms");
            } finally {
                restlet.stop();
            }
        }
    }

    @Test
    void stopAndStartShouldReleaseAndRebuildTheClients() throws Exception {
        OAuth2AuthenticationRestlet restlet = new OAuth2AuthenticationRestlet(
                introspectionSpec(INTROSPECTION_ENDPOINT), new TrackingRestlet(),
                Map.of("CLIENT_SECRET", "s3cret"));
        restlet.start();
        Client before = restlet.getHttpClient();
        // Discovery runs under the lock other requests wait on: bounded like introspection
        assertEquals(Long.toString(TokenIntrospection.IDLE_TIMEOUT_MS),
                before.getContext().getParameters().getFirstValue("idleTimeout"));
        assertEquals(Long.toString(TokenIntrospection.CONNECT_TIMEOUT_MS),
                before.getContext().getParameters().getFirstValue("connectTimeout"));

        restlet.stop();
        assertTrue(before.isStopped());

        restlet.start();
        assertTrue(restlet.getHttpClient().isStarted());
        restlet.stop();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"Basic YWxpY2U6cHc=",
            "DPoP opaque-token", "Foo opaque-token", "Digest username=\"a\""})
    void introspectionShouldNeverReceiveACredentialOfAnotherScheme(String authorization) {
        List<String> asked = new java.util.concurrent.CopyOnWriteArrayList<>();
        TrackingRestlet tracker = new TrackingRestlet();
        OAuth2AuthenticationRestlet restlet = introspectionRestlet(tracker,
                new StubIntrospection(token -> activeAnswer(), asked));
        Request request = new Request(Method.POST, "http://localhost/mcp");
        request.getHeaders().set("Authorization", authorization);
        Response response = new Response(request);

        restlet.handle(request, response);

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, response.getStatus());
        assertFalse(response.getChallengeRequests().isEmpty());
        assertTrue(asked.isEmpty(), "the credential was sent to the introspection endpoint");
        assertFalse(tracker.wasCalled());
    }

    @Test
    void challengeWithoutAnErrorShouldStillCarryAValueSoRestletWritesIt() {
        OAuth2AuthenticationRestlet restlet = introspectionRestlet(new TrackingRestlet(),
                new StubIntrospection(token -> activeAnswer()));
        Request request = new Request(Method.POST, "http://localhost/mcp");
        Response response = new Response(request);

        restlet.handle(request, response);

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, response.getStatus());
        assertEquals("realm=\"https://mcp.example.com/mcp\"",
                response.getChallengeRequests().get(0).getRawValue());
    }

    @Test
    void bearerTokenShouldBeSentWithoutTheSpacesAroundIt() {
        List<String> tokens = new java.util.concurrent.CopyOnWriteArrayList<>();
        OAuth2AuthenticationRestlet restlet = introspectionRestlet(new TrackingRestlet(),
                new StubIntrospection(token -> {
                    tokens.add(token);
                    return activeAnswer();
                }));
        Request request = new Request(Method.POST, "http://localhost/mcp");
        request.getHeaders().set("Authorization", "Bearer   opaque-token ");

        restlet.handle(request, new Response(request));

        assertEquals(List.of("opaque-token"), tokens);
    }

    @Test
    void blankBearerTokenInTheRawHeaderShouldBeNoToken() {
        List<String> asked = new java.util.concurrent.CopyOnWriteArrayList<>();
        TrackingRestlet tracker = new TrackingRestlet();
        OAuth2AuthenticationRestlet restlet = introspectionRestlet(tracker,
                new StubIntrospection(token -> activeAnswer(), asked));
        Request request = new Request(Method.POST, "http://localhost/mcp");
        request.getHeaders().set("Authorization", "Bearer    ");
        request.setChallengeResponse(null);
        Response response = new Response(request);

        restlet.handle(request, response);

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, response.getStatus());
        assertTrue(asked.isEmpty());
        assertFalse(tracker.wasCalled());
        assertEquals(null, restlet.extractBearerToken(request));
    }

    @Test
    void introspectionShouldTakeABearerTokenInAnyCase() {
        List<String> asked = new java.util.concurrent.CopyOnWriteArrayList<>();
        TrackingRestlet tracker = new TrackingRestlet();
        OAuth2AuthenticationRestlet restlet = introspectionRestlet(tracker,
                new StubIntrospection(token -> activeAnswer(), asked));
        Request request = new Request(Method.POST, "http://localhost/mcp");
        request.getHeaders().set("Authorization", "bearer opaque-token");

        restlet.handle(request, new Response(request));

        assertEquals(1, asked.size());
        assertTrue(tracker.wasCalled());
    }

    @Test
    void jwtOfAnotherSchemeShouldBeRefused() throws Exception {
        String token = signedJwt(new JWTClaimsSet.Builder()
                .issuer("https://auth.example.com")
                .audience("https://mcp.example.com/mcp")
                .expirationTime(futureDate())
                .build());
        TrackingRestlet tracker = new TrackingRestlet();
        OAuth2AuthenticationRestlet restlet = buildRestlet(minimalSpec(), tracker);
        Request request = new Request(Method.POST, "http://localhost/mcp");
        request.getHeaders().set("Authorization", "DPoP " + token);
        Response response = new Response(request);

        restlet.handle(request, response);

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, response.getStatus());
        assertFalse(tracker.wasCalled());
    }

    @Test
    void requestsDuringADiscoveryShouldGet503AtOnceWithoutQueueingOneEach() throws Exception {
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        List<String> fetched = new java.util.concurrent.CopyOnWriteArrayList<>();
        OAuth2AuthenticationRestlet restlet = new OAuth2AuthenticationRestlet(
                introspectionSpec(null), new TrackingRestlet(), Map.of(), null,
                new StubIntrospection(token -> activeAnswer())) {
            @Override
            protected String fetchUri(String uri) throws java.io.IOException {
                fetched.add(uri);
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return null;
            }
        };
        Thread first = Thread.ofVirtual().start(() -> {
            Request request = bearerRequest("opaque-token");
            restlet.handle(request, new Response(request));
        });
        try {
            assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS));

            for (int i = 0; i < 5; i++) {
                Request request = bearerRequest("opaque-token");
                Response response = new Response(request);
                long started = System.nanoTime();
                restlet.handle(request, response);
                long elapsedMs = (System.nanoTime() - started) / 1_000_000;

                assertEquals(Status.SERVER_ERROR_SERVICE_UNAVAILABLE, response.getStatus());
                assertNotNull(response.getRetryAfter());
                assertTrue(elapsedMs < 2_000, "waited " + elapsedMs + " ms");
            }
            assertEquals(1, fetched.size(), fetched.toString());
        } finally {
            release.countDown();
            first.join(10_000);
        }
    }

    @Test
    void discoveryShouldBeRetriedThirtySecondsAfterTheLastAttemptEnded() {
        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong(
                1_000_000L);
        java.util.concurrent.atomic.AtomicInteger discoveries =
                new java.util.concurrent.atomic.AtomicInteger();
        OAuth2AuthenticationRestlet restlet = new OAuth2AuthenticationRestlet(
                introspectionSpec(null), new TrackingRestlet(), Map.of(), null,
                new StubIntrospection(token -> activeAnswer())) {
            @Override
            protected String fetchUri(String uri) {
                if (uri.endsWith("/oauth-authorization-server")) {
                    discoveries.incrementAndGet();
                }
                // A discovery that takes longer than the retry interval
                clock.addAndGet(20_000L);
                return null;
            }

            @Override
            long currentTimeMillis() {
                return clock.get();
            }
        };

        Request request = bearerRequest("opaque-token");
        restlet.handle(request, new Response(request));
        Request next = bearerRequest("opaque-token");
        Response response = new Response(next);
        restlet.handle(next, response);

        assertEquals(Status.SERVER_ERROR_SERVICE_UNAVAILABLE, response.getStatus());
        assertEquals(1, discoveries.get());

        clock.addAndGet(31_000L);
        Request later = bearerRequest("opaque-token");
        restlet.handle(later, new Response(later));
        assertEquals(2, discoveries.get());
    }

    @Test
    void discoveredIntrospectionEndpointShouldBeSecureOrOnTheAuthorizationServerOrigin() {
        OAuth2AuthenticationRestlet restlet = introspectionRestlet(new TrackingRestlet(),
                answers(activeAnswerJson()));

        assertTrue(restlet.acceptsDiscoveredIntrospectionEndpoint(
                "https://other.example.com/introspect"));
        assertTrue(restlet.acceptsDiscoveredIntrospectionEndpoint(
                "http://localhost:8080/introspect"));
        assertTrue(restlet.acceptsDiscoveredIntrospectionEndpoint(
                "https://auth.example.com/oauth2/introspect"));
        assertFalse(restlet.acceptsDiscoveredIntrospectionEndpoint(
                "http://evil.example.com/introspect"));
        assertFalse(restlet.acceptsDiscoveredIntrospectionEndpoint("not a uri"));
        assertFalse(restlet.acceptsDiscoveredIntrospectionEndpoint(" "));
        assertFalse(restlet.acceptsDiscoveredIntrospectionEndpoint(null));
    }

    @Test
    void discoveredPlainHttpEndpointShouldBeAcceptedOnTheAuthorizationServerOrigin() {
        OAuth2AuthenticationSpec spec = introspectionSpec(null);
        spec.setAuthorizationServerUri("http://idp.internal:8080/realms/demo");
        OAuth2AuthenticationRestlet restlet = new OAuth2AuthenticationRestlet(spec,
                new TrackingRestlet(), Map.of(), null, answers(activeAnswerJson()));

        assertTrue(restlet.acceptsDiscoveredIntrospectionEndpoint(
                "http://idp.internal:8080/realms/demo/introspect"));
        assertFalse(restlet.acceptsDiscoveredIntrospectionEndpoint(
                "http://idp.internal:9090/introspect"));
        assertFalse(restlet.acceptsDiscoveredIntrospectionEndpoint(
                "http://user@idp.internal:8080/introspect"));
    }

    private static String activeAnswerJson() {
        return "{\"active\":true,\"iss\":\"https://auth.example.com\","
                + "\"aud\":\"https://mcp.example.com/mcp\"}";
    }

    private static TokenIntrospection.Answer activeAnswer() {
        return TokenIntrospection.read(activeAnswerJson());
    }

    private static long futureEpochSeconds() {
        return futureDate().getTime() / 1000;
    }

    private static OAuth2AuthenticationSpec introspectionSpec(String endpoint) {
        OAuth2AuthenticationSpec spec = minimalSpec();
        spec.setTokenValidation("introspection");
        OAuth2IntrospectionSpec introspection = new OAuth2IntrospectionSpec();
        introspection.setClientId("resource-server");
        introspection.setClientSecret("{{CLIENT_SECRET}}");
        introspection.setEndpoint(endpoint);
        spec.setIntrospection(introspection);
        return spec;
    }

    private static StubIntrospection answers(String json) {
        return new StubIntrospection(token -> TokenIntrospection.read(json));
    }

    private static OAuth2AuthenticationRestlet introspectionRestlet(Restlet next,
            TokenIntrospection introspection) {
        return new OAuth2AuthenticationRestlet(introspectionSpec(INTROSPECTION_ENDPOINT), next,
                Map.of(), null, introspection);
    }

    /** Answers every introspection request from a function, without any HTTP call. */
    private static class StubIntrospection extends TokenIntrospection {

        private final java.util.function.Function<String, Answer> answers;
        private final List<String> endpoints;

        StubIntrospection(java.util.function.Function<String, Answer> answers) {
            this(answers, new java.util.ArrayList<>());
        }

        StubIntrospection(java.util.function.Function<String, Answer> answers,
                List<String> endpoints) {
            super(introspectionSpec(null).getIntrospection(), Map.of("CLIENT_SECRET", "secret"),
                    null, System::currentTimeMillis);
            this.answers = answers;
            this.endpoints = endpoints;
        }

        @Override
        Answer ask(String endpoint, String token) {
            endpoints.add(endpoint);
            return answers.apply(token);
        }
    }

    // ─── Helpers ────────────────────────────────────────────────────────────────

    private static OAuth2AuthenticationSpec minimalSpec() {
        OAuth2AuthenticationSpec spec = new OAuth2AuthenticationSpec();
        spec.setAuthorizationServerUri("https://auth.example.com");
        spec.setResource("https://mcp.example.com/mcp");
        return spec;
    }

    private OAuth2AuthenticationRestlet buildRestlet(OAuth2AuthenticationSpec spec) {
        return new OAuth2AuthenticationRestlet(spec, new NoOpRestlet(), jwkSet);
    }

    private OAuth2AuthenticationRestlet buildRestlet(OAuth2AuthenticationSpec spec,
            Restlet next) {
        return new OAuth2AuthenticationRestlet(spec, next, jwkSet);
    }

    private static String signedJwt(JWTClaimsSet claims) throws Exception {
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(rsaJWK.getKeyID()).build(),
                claims);
        jwt.sign(new RSASSASigner(rsaJWK));
        return jwt.serialize();
    }

    private static Request bearerRequest(String token) {
        Request request = new Request(Method.POST, "http://localhost/mcp");
        request.getHeaders().set("Authorization", "Bearer " + token);
        return request;
    }

    private static Date futureDate() {
        return new Date(System.currentTimeMillis() + 300_000);
    }

    private static class NoOpRestlet extends Restlet {

        @Override
        public void handle(Request request, Response response) {
            response.setStatus(Status.SUCCESS_OK);
        }
    }

    private static class TrackingRestlet extends Restlet {

        private boolean called;

        @Override
        public void handle(Request request, Response response) {
            called = true;
            response.setStatus(Status.SUCCESS_OK);
        }

        boolean wasCalled() {
            return called;
        }
    }

}
