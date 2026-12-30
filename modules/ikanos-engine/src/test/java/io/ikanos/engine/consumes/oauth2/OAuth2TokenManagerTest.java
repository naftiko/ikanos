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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.security.KeyPair;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.Form;
import org.restlet.data.MediaType;
import org.restlet.data.Status;
import org.restlet.representation.Representation;
import org.restlet.representation.StringRepresentation;
import io.ikanos.engine.LogCapture;
import io.ikanos.engine.observability.OtelTestFixtures;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

/**
 * Unit tests of {@link OAuth2TokenManager} (#260), against an in-process token endpoint stub and a
 * clock the test moves.
 */
class OAuth2TokenManagerTest {

    private static final String SECRET = "s3cr3t/with+chars";
    private static final Map<String, Object> BINDINGS = Map.of("CLIENT_ID", "crm client",
            "CLIENT_SECRET", SECRET, "TENANT", "contoso");

    /** A clock the test moves. */
    private static final class MovableClock extends Clock {
        private final AtomicReference<Instant> now =
                new AtomicReference<>(Instant.parse("2026-11-28T12:00:00Z"));

        void advance(long seconds) {
            now.updateAndGet(instant -> instant.plusSeconds(seconds));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }

    /** A token endpoint stub that records each request and answers from a queue or a default. */
    private static final class TokenEndpoint extends Restlet {
        final List<Request> requests = new ArrayList<>();
        final List<String> bodies = new ArrayList<>();
        volatile int status = 200;
        volatile String answer = token("tok-1", 3600);
        volatile long delayMillis;
        /** Runs once the request is received, before the answer. */
        volatile Runnable received = () -> { };

        @Override
        public synchronized void handle(Request request, Response response) {
            requests.add(request);
            try {
                bodies.add(request.getEntity().getText());
            } catch (Exception e) {
                bodies.add(null);
            }
            received.run();
            if (delayMillis > 0) {
                try {
                    Thread.sleep(delayMillis);
                } catch (InterruptedException e) {
                    // As an HTTP client does: an interrupt of the thread that waits drops the answer
                    Thread.currentThread().interrupt();
                    response.setStatus(Status.CONNECTOR_ERROR_COMMUNICATION);
                    return;
                }
            }
            response.setStatus(Status.valueOf(status));
            if (answer != null) {
                response.setEntity(answer, MediaType.APPLICATION_JSON);
            }
        }

        Form form(int index) {
            return new Form(bodies.get(index));
        }
    }

    private static String token(String value, long expiresIn) {
        return "{\"access_token\":\"" + value + "\",\"token_type\":\"Bearer\",\"expires_in\":"
                + expiresIn + "}";
    }

    private static ConsumedOAuth2AuthenticationSpec spec(String method) {
        ConsumedOAuth2AuthenticationSpec spec = new ConsumedOAuth2AuthenticationSpec();
        spec.setGrant("clientCredentials");
        spec.setTokenEndpoint("https://login.example.com/{{TENANT}}/token");
        spec.setClientId("{{CLIENT_ID}}");
        spec.setClientSecret("{{CLIENT_SECRET}}");
        spec.setClientAuthentication(method);
        spec.setScopes(List.of("crm.read", "crm.write"));
        return spec;
    }

    private final MovableClock clock = new MovableClock();
    private final TokenEndpoint endpoint = new TokenEndpoint();

    private OAuth2TokenManager manager(ConsumedOAuth2AuthenticationSpec spec, String resource) {
        return new OAuth2TokenManager("crm", spec, BINDINGS, resource, endpoint, clock);
    }

    @Test
    void tokenShouldBeFetchedOnceAndReusedWhileValid() {
        OAuth2TokenManager manager = manager(spec(null), null);

        assertEquals("tok-1", manager.token(CallerKey.SERVICE));
        assertEquals("tok-1", manager.token(CallerKey.SERVICE));

        assertEquals(1, endpoint.requests.size());
        assertEquals("https://login.example.com/contoso/token",
                endpoint.requests.get(0).getResourceRef().toString());
    }

    @Test
    void clientSecretBasicShouldSendFormEncodedCredentialsInTheHeaderOnly() {
        manager(spec("clientSecretBasic"), null).token(CallerKey.SERVICE);

        Request request = endpoint.requests.get(0);
        assertEquals("crm+client", request.getChallengeResponse().getIdentifier());
        assertEquals("s3cr3t%2Fwith%2Bchars",
                new String(request.getChallengeResponse().getSecret()));
        Form form = endpoint.form(0);
        assertEquals("client_credentials", form.getFirstValue("grant_type"));
        assertEquals("crm.read crm.write", form.getFirstValue("scope"));
        assertNull(form.getFirst("client_secret"));
        assertNull(form.getFirst("client_id"));
    }

    @Test
    void clientSecretPostShouldSendCredentialsInTheBodyOnly() {
        manager(spec("clientSecretPost"), null).token(CallerKey.SERVICE);

        assertNull(endpoint.requests.get(0).getChallengeResponse());
        Form form = endpoint.form(0);
        assertEquals("crm client", form.getFirstValue("client_id"));
        assertEquals(SECRET, form.getFirstValue("client_secret"));
    }

    @Test
    void tokenRequestShouldCarryTheResourceAndRenderedParameters() {
        ConsumedOAuth2AuthenticationSpec spec = spec(null);
        spec.setTokenRequestParameters(Map.of("audience", "https://{{TENANT}}.example.com"));

        manager(spec, "https://mcp.example.com/mcp").token(CallerKey.SERVICE);

        Form form = endpoint.form(0);
        assertEquals("https://mcp.example.com/mcp", form.getFirstValue("resource"));
        assertEquals("https://contoso.example.com", form.getFirstValue("audience"));
    }

    @Test
    void tokenShouldBeRenewedOnceTheRefreshMarginIsReached() {
        OAuth2TokenManager manager = manager(spec(null), null);
        manager.token(CallerKey.SERVICE);

        clock.advance(3600 - 61);
        manager.token(CallerKey.SERVICE);
        assertEquals(1, endpoint.requests.size());

        clock.advance(1);
        endpoint.answer = token("tok-2", 3600);
        assertEquals("tok-2", manager.token(CallerKey.SERVICE));
        assertEquals(2, endpoint.requests.size());
    }

    @Test
    void refreshMarginShouldBeCappedAtHalfTheTokenLifetime() {
        endpoint.answer = token("short", 60);
        OAuth2TokenManager manager = manager(spec(null), null);
        manager.token(CallerKey.SERVICE);

        clock.advance(29);
        manager.token(CallerKey.SERVICE);
        assertEquals(1, endpoint.requests.size());

        clock.advance(1);
        manager.token(CallerKey.SERVICE);
        assertEquals(2, endpoint.requests.size());
    }

    @Test
    void tokenWithoutExpiryShouldBeKeptUntilRenewIsCalled() {
        endpoint.answer = "{\"access_token\":\"forever\",\"token_type\":\"bearer\"}";
        OAuth2TokenManager manager = manager(spec(null), null);
        manager.token(CallerKey.SERVICE);
        clock.advance(365L * 24 * 3600);

        assertEquals("forever", manager.token(CallerKey.SERVICE));
        assertEquals(1, endpoint.requests.size());

        endpoint.answer = token("renewed", 3600);
        assertEquals("renewed", manager.renew(CallerKey.SERVICE, "forever"));
        assertEquals(2, endpoint.requests.size());
    }

    @Test
    void renewShouldNotRequestAgainWhenAnotherCallAlreadyRenewed() {
        OAuth2TokenManager manager = manager(spec(null), null);
        manager.token(CallerKey.SERVICE);
        endpoint.answer = token("tok-2", 3600);
        manager.renew(CallerKey.SERVICE, "tok-1");

        assertEquals("tok-2", manager.renew(CallerKey.SERVICE, "tok-1"));
        assertEquals(2, endpoint.requests.size());
    }

    @Test
    void tokenShouldRefuseATokenTypeOtherThanBearer() {
        endpoint.answer = "{\"access_token\":\"x\",\"token_type\":\"DPoP\",\"expires_in\":60}";

        TokenUnavailableException e = assertThrows(TokenUnavailableException.class,
                () -> manager(spec(null), null).token(CallerKey.SERVICE));
        assertTrue(e.getCause().getMessage().contains("other than Bearer"),
                e.getCause().getMessage());
    }

    @Test
    void tokenShouldRefuseAnAnswerWithoutAccessToken() {
        endpoint.answer = "{\"token_type\":\"Bearer\"}";

        assertThrows(TokenUnavailableException.class,
                () -> manager(spec(null), null).token(CallerKey.SERVICE));
    }

    @Test
    void failedRequestShouldBackOffBeforeAskingAgain() {
        endpoint.status = 503;
        endpoint.answer = null;
        OAuth2TokenManager manager = manager(spec(null), null);

        TokenUnavailableException first = assertThrows(TokenUnavailableException.class,
                () -> manager.token(CallerKey.SERVICE));
        assertEquals(1, first.getRetryAfterSeconds());
        TokenUnavailableException backedOff = assertThrows(TokenUnavailableException.class,
                () -> manager.token(CallerKey.SERVICE));
        assertEquals(1, backedOff.getRetryAfterSeconds());
        assertEquals(1, endpoint.requests.size(), "No request while backing off");

        clock.advance(1);
        TokenUnavailableException second = assertThrows(TokenUnavailableException.class,
                () -> manager.token(CallerKey.SERVICE));
        assertEquals(2, second.getRetryAfterSeconds());
        assertEquals(2, endpoint.requests.size());

        clock.advance(2);
        endpoint.status = 200;
        endpoint.answer = token("back", 3600);
        assertEquals("back", manager.token(CallerKey.SERVICE));
    }

    @Test
    void backoffShouldNotExceedThirtySeconds() {
        endpoint.status = 500;
        endpoint.answer = null;
        OAuth2TokenManager manager = manager(spec(null), null);
        long last = 0;
        for (int i = 0; i < 8; i++) {
            last = assertThrows(TokenUnavailableException.class,
                    () -> manager.token(CallerKey.SERVICE)).getRetryAfterSeconds();
            clock.advance(last);
        }
        assertEquals(30, last);
    }

    @Test
    void refusedRequestShouldNameTheErrorCodeButNeverTheBody() {
        endpoint.status = 401;
        endpoint.answer = "{\"error\":\"invalid_client\",\"error_description\":\"bad secret "
                + SECRET + "\"}";

        TokenUnavailableException e = assertThrows(TokenUnavailableException.class,
                () -> manager(spec(null), null).token(CallerKey.SERVICE));

        String messages = e.getMessage() + " / " + e.getCause().getMessage();
        assertTrue(messages.contains("invalid_client"), messages);
        assertFalse(messages.contains(SECRET), messages);
        assertFalse(messages.contains("bad secret"), messages);
        assertTrue(e.getMessage().contains("'crm'"), e.getMessage());
    }

    @Test
    void errorCodeShouldIgnoreAnythingButAPlainCode() {
        assertEquals("invalid_grant", OAuth2TokenManager.errorCode("{\"error\":\"invalid_grant\"}"));
        assertNull(OAuth2TokenManager.errorCode("{\"error\":\"echo: " + SECRET + "\"}"));
        assertNull(OAuth2TokenManager.errorCode("<html>"));
        assertNull(OAuth2TokenManager.errorCode(null));
    }

    @Test
    void concurrentCallsShouldShareOneTokenRequest() throws Exception {
        endpoint.delayMillis = 200;
        OAuth2TokenManager manager = manager(spec(null), null);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return manager.token(CallerKey.SERVICE);
                }));
            }
            start.countDown();
            for (Future<String> result : results) {
                assertEquals("tok-1", result.get(5, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, endpoint.requests.size());
    }

    @Test
    void tokenShouldRefuseAKeyOtherThanTheService() {
        OAuth2TokenManager manager = manager(spec(null), null);
        CallerKey caller = new CallerKey("https://idp", "alice", "agent", List.of(),
                "digest");

        assertThrows(IllegalArgumentException.class, () -> manager.token(caller));
        assertEquals(0, endpoint.requests.size());
    }

    @Test
    void unboundVariableShouldFailWithoutNamingItsValue() {
        ConsumedOAuth2AuthenticationSpec spec = spec(null);
        spec.setClientSecret("{{MISSING}}");

        TokenUnavailableException e = assertThrows(TokenUnavailableException.class,
                () -> manager(spec, null).token(CallerKey.SERVICE));
        assertEquals(0, endpoint.requests.size());
        assertFalse(e.getCause().getMessage().contains(SECRET));
    }

    @Test
    void failedRenewalShouldKeepServingTheTokenUntilItExpires() {
        OAuth2TokenManager manager = manager(spec(null), null);
        manager.token(CallerKey.SERVICE);
        endpoint.status = 503;
        endpoint.answer = null;

        clock.advance(3600 - 60);
        assertEquals("tok-1", manager.token(CallerKey.SERVICE), "Renewal failed: keep tok-1");
        assertEquals("tok-1", manager.token(CallerKey.SERVICE), "Backing off: keep tok-1");
        assertEquals(2, endpoint.requests.size());

        clock.advance(60);
        assertThrows(TokenUnavailableException.class, () -> manager.token(CallerKey.SERVICE));
    }

    @Test
    void renewShouldBeMadeAtMostOnceEveryFiveSeconds() {
        OAuth2TokenManager manager = manager(spec(null), null);
        manager.token(CallerKey.SERVICE);

        String second = manager.renew(CallerKey.SERVICE, "tok-1");
        int requests = endpoint.requests.size();
        assertNull(manager.renew(CallerKey.SERVICE, second), "Inside the interval: no renewal");
        assertEquals(requests, endpoint.requests.size());

        clock.advance(5);
        assertTrue(manager.renew(CallerKey.SERVICE, second) != null);
        assertEquals(requests + 1, endpoint.requests.size());
    }

    @Test
    void renewShouldNeverServeTheRefusedTokenAgain() {
        OAuth2TokenManager manager = manager(spec(null), null);
        manager.token(CallerKey.SERVICE);
        endpoint.status = 503;
        endpoint.answer = null;

        assertThrows(TokenUnavailableException.class,
                () -> manager.renew(CallerKey.SERVICE, "tok-1"));
    }

    @Test
    void answerOfUnknownLengthShouldBeCappedWhileReading() {
        String huge = "{\"access_token\":\"" + "x".repeat(OAuth2TokenManager.MAX_RESPONSE_CHARS)
                + "\",\"token_type\":\"Bearer\"}";
        OAuth2TokenManager manager = new OAuth2TokenManager("crm", spec(null), BINDINGS, null,
                new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        StringRepresentation chunked =
                                new StringRepresentation(huge, MediaType.APPLICATION_JSON);
                        chunked.setSize(Representation.UNKNOWN_SIZE);
                        response.setEntity(chunked);
                    }
                }, clock);

        TokenUnavailableException e = assertThrows(TokenUnavailableException.class,
                () -> manager.token(CallerKey.SERVICE));
        assertTrue(e.getCause().getMessage().contains("not a JSON object"),
                e.getCause().getMessage());
    }

    @Test
    void callsShouldKeepTheValidTokenWhileAnotherCallRenewsIt() throws Exception {
        CountDownLatch renewing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Integer> count = new AtomicReference<>(0);
        OAuth2TokenManager manager = new OAuth2TokenManager("crm", spec(null), BINDINGS, null,
                new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        int n = count.updateAndGet(c -> c + 1);
                        if (n > 1) {
                            // The renewal hangs until the test releases it
                            renewing.countDown();
                            try {
                                release.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        response.setEntity(token("tok-" + n, 3600), MediaType.APPLICATION_JSON);
                    }
                }, clock);
        manager.token(CallerKey.SERVICE);
        clock.advance(3600 - 30);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<String> renewer = pool.submit(() -> manager.token(CallerKey.SERVICE));
            assertTrue(renewing.await(5, TimeUnit.SECONDS), "The renewal started");

            assertEquals("tok-1", assertTimeoutPreemptively(Duration.ofSeconds(2),
                    () -> manager.token(CallerKey.SERVICE)), "Not blocked by the renewal");

            release.countDown();
            assertEquals("tok-2", renewer.get(5, TimeUnit.SECONDS));
            assertEquals("tok-2", manager.token(CallerKey.SERVICE));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private static final KeyPair JWT_RSA = TestKeys.rsa(2048);

    private OAuth2TokenManager jwtManager(KeyPair keys, String algorithm, String audience) {
        ConsumedOAuth2AuthenticationSpec spec = spec("privateKeyJwt");
        spec.setClientSecret(null);
        spec.setPrivateKey("{{KEY}}");
        spec.setSigningAlgorithm(algorithm);
        spec.setKeyId("ikanos-2026-11");
        spec.setAssertionAudience(audience);
        Map<String, Object> bindings = new java.util.HashMap<>(BINDINGS);
        bindings.put("KEY", TestKeys.pem(keys.getPrivate()));
        return new OAuth2TokenManager("crm", spec, bindings, null, endpoint, clock);
    }

    private SignedJWT assertionOf(int request) throws Exception {
        Form form = endpoint.form(request);
        assertEquals(OAuth2TokenManager.JWT_BEARER_ASSERTION,
                form.getFirstValue("client_assertion_type"));
        return SignedJWT.parse(form.getFirstValue("client_assertion"));
    }

    @Test
    void privateKeyJwtShouldSendASignedAssertionWithoutClientId() throws Exception {
        jwtManager(JWT_RSA, "RS384", null).token(CallerKey.SERVICE);

        assertNull(endpoint.requests.get(0).getChallengeResponse());
        Form form = endpoint.form(0);
        assertNull(form.getFirst("client_id"), "sub carries the client ID (RFC 7523 §3)");
        assertNull(form.getFirst("client_secret"));
        assertEquals("client_credentials", form.getFirstValue("grant_type"));

        SignedJWT jwt = assertionOf(0);
        assertTrue(jwt.verify(new RSASSAVerifier((RSAPublicKey) JWT_RSA.getPublic())));
        assertEquals(JWSAlgorithm.RS384, jwt.getHeader().getAlgorithm());
        assertEquals("JWT", jwt.getHeader().getType().getType());
        assertEquals("ikanos-2026-11", jwt.getHeader().getKeyID());
        JWTClaimsSet claims = jwt.getJWTClaimsSet();
        assertEquals("crm client", claims.getIssuer());
        assertEquals("crm client", claims.getSubject());
        assertEquals(List.of("https://login.example.com/contoso/token"), claims.getAudience());
        assertEquals(clock.instant(), claims.getIssueTime().toInstant());
        assertEquals(clock.instant().plusSeconds(300), claims.getExpirationTime().toInstant());
        assertTrue(claims.getJWTID() != null && !claims.getJWTID().isBlank());
    }

    @Test
    void privateKeyJwtShouldUseTheDeclaredAssertionAudience() throws Exception {
        jwtManager(JWT_RSA, "RS256", "https://login.example.com/{{TENANT}}")
                .token(CallerKey.SERVICE);

        assertEquals(List.of("https://login.example.com/contoso"),
                assertionOf(0).getJWTClaimsSet().getAudience());
    }

    @Test
    void privateKeyJwtShouldSignANewAssertionForEveryTokenRequest() throws Exception {
        OAuth2TokenManager manager = jwtManager(JWT_RSA, "RS256", null);
        manager.token(CallerKey.SERVICE);
        manager.renew(CallerKey.SERVICE, "tok-1");

        assertEquals(2, endpoint.requests.size());
        assertTrue(!assertionOf(0).getJWTClaimsSet().getJWTID()
                .equals(assertionOf(1).getJWTClaimsSet().getJWTID()), "jti is never reused");
    }

    @Test
    void privateKeyJwtShouldSignWithAnEcKey() throws Exception {
        KeyPair p384 = TestKeys.ec("secp384r1");

        jwtManager(p384, "ES384", null).token(CallerKey.SERVICE);

        SignedJWT jwt = assertionOf(0);
        assertEquals(JWSAlgorithm.ES384, jwt.getHeader().getAlgorithm());
        assertTrue(jwt.verify(new ECDSAVerifier((ECPublicKey) p384.getPublic())));
    }

    @Test
    void privateKeyJwtShouldSignWithAnEs256Key() throws Exception {
        KeyPair p256 = TestKeys.ec("secp256r1");

        jwtManager(p256, "ES256", null).token(CallerKey.SERVICE);

        SignedJWT jwt = assertionOf(0);
        assertEquals(JWSAlgorithm.ES256, jwt.getHeader().getAlgorithm());
        assertTrue(jwt.verify(new ECDSAVerifier((ECPublicKey) p256.getPublic())));
    }

    @Test
    void privateKeyJwtShouldRenderTheKeyIdFromTheBindings() throws Exception {
        ConsumedOAuth2AuthenticationSpec spec = spec("privateKeyJwt");
        spec.setClientSecret(null);
        spec.setPrivateKey("{{KEY}}");
        spec.setSigningAlgorithm("RS256");
        spec.setKeyId("key-{{TENANT}}");
        Map<String, Object> bindings = new java.util.HashMap<>(BINDINGS);
        bindings.put("KEY", TestKeys.pem(JWT_RSA.getPrivate()));

        new OAuth2TokenManager("crm", spec, bindings, null, endpoint, clock)
                .token(CallerKey.SERVICE);

        assertEquals("key-contoso", assertionOf(0).getHeader().getKeyID());
    }

    @Test
    void privateKeyJwtWithAKeyOfTheWrongTypeShouldFailWithoutAnyRequest() {
        OAuth2TokenManager manager = jwtManager(TestKeys.ec("secp256r1"), "RS256", null);

        TokenUnavailableException e = assertThrows(TokenUnavailableException.class,
                () -> manager.token(CallerKey.SERVICE));

        assertEquals(0, endpoint.requests.size());
        assertFalse(e.getCause().getMessage().contains("PRIVATE KEY"), e.getCause().getMessage());
    }

    private OAuth2TokenManager refreshManager(String method) {
        ConsumedOAuth2AuthenticationSpec spec = spec(method);
        spec.setGrant("refreshToken");
        spec.setRefreshToken("{{REFRESH}}");
        if ("none".equals(method)) {
            spec.setClientSecret(null);
        }
        Map<String, Object> bindings = new java.util.HashMap<>(BINDINGS);
        bindings.put("REFRESH", "rt-1");
        return new OAuth2TokenManager("crm", spec, bindings, null, endpoint, clock);
    }

    private static String rotating(String access, String refresh) {
        return "{\"access_token\":\"" + access + "\",\"token_type\":\"Bearer\","
                + "\"expires_in\":3600,\"refresh_token\":\"" + refresh + "\"}";
    }

    @Test
    void refreshGrantShouldSendTheBoundRefreshToken() {
        refreshManager("clientSecretBasic").token(CallerKey.SERVICE);

        Form form = endpoint.form(0);
        assertEquals("refresh_token", form.getFirstValue("grant_type"));
        assertEquals("rt-1", form.getFirstValue("refresh_token"));
        assertEquals("crm+client", endpoint.requests.get(0).getChallengeResponse().getIdentifier());
    }

    @Test
    void rotatedRefreshTokenShouldBeUsedNextAndNamedWithoutItsValue() {
        endpoint.answer = rotating("tok-1", "rt-2");
        OAuth2TokenManager manager = refreshManager("clientSecretBasic");
        try (LogCapture records = new LogCapture()) {
            manager.token(CallerKey.SERVICE);
            endpoint.answer = rotating("tok-2", "rt-3");
            manager.renew(CallerKey.SERVICE, "tok-1");

            assertEquals("rt-2", endpoint.form(1).getFirstValue("refresh_token"));
            String logged = String.join("\n", records.messages());
            assertTrue(logged.contains("rotated the refresh token")
                    && logged.contains("{{REFRESH}}"), logged);
            assertFalse(logged.contains("rt-2") || logged.contains("rt-3"), logged);
        }
    }

    @Test
    void sameRefreshTokenAgainShouldNotCountAsARotation() {
        endpoint.answer = rotating("tok-1", "rt-1");
        try (LogCapture records = new LogCapture()) {
            refreshManager("clientSecretBasic").token(CallerKey.SERVICE);

            assertFalse(records.messages().toString().contains("rotated"),
                    records.messages().toString());
        }
    }

    @Test
    void invalidGrantShouldHintThatAnEarlierRunRotatedTheRefreshToken() {
        endpoint.status = 400;
        endpoint.answer = "{\"error\":\"invalid_grant\"}";

        TokenUnavailableException e = assertThrows(TokenUnavailableException.class,
                () -> refreshManager("clientSecretBasic").token(CallerKey.SERVICE));

        String message = e.getCause().getMessage();
        assertTrue(message.contains("invalid_grant") && message.contains("update the bind {{REFRESH}}"),
                message);
        assertFalse(message.contains("rt-1"), message);
    }

    @Test
    void noneShouldSendOnlyTheClientId() {
        refreshManager("none").token(CallerKey.SERVICE);

        Form form = endpoint.form(0);
        assertNull(endpoint.requests.get(0).getChallengeResponse());
        assertEquals("crm client", form.getFirstValue("client_id"));
        assertNull(form.getFirst("client_secret"));
        assertNull(form.getFirst("client_assertion"));
    }

    @Test
    void rotatedRefreshTokenShouldBeKeptEvenWhenTheRestOfTheAnswerIsUnusable() {
        endpoint.answer = "{\"refresh_token\":\"rt-2\",\"token_type\":\"DPoP\"}";
        OAuth2TokenManager manager = refreshManager("clientSecretBasic");
        assertThrows(TokenUnavailableException.class, () -> manager.token(CallerKey.SERVICE));

        clock.advance(1);
        endpoint.answer = rotating("tok-1", "rt-3");
        assertEquals("tok-1", manager.token(CallerKey.SERVICE));

        assertEquals("rt-2", endpoint.form(1).getFirstValue("refresh_token"),
                "The server spent rt-1: the next request must send rt-2");
    }

    @Test
    void messagesShouldNeverQuoteARefreshTokenWrittenAsALiteral() {
        ConsumedOAuth2AuthenticationSpec spec = spec("clientSecretBasic");
        spec.setGrant("refreshToken");
        spec.setRefreshToken("rt-literal-value");
        endpoint.status = 400;
        endpoint.answer = "{\"error\":\"invalid_grant\"}";
        OAuth2TokenManager manager =
                new OAuth2TokenManager("crm", spec, BINDINGS, null, endpoint, clock);

        TokenUnavailableException e = assertThrows(TokenUnavailableException.class,
                () -> manager.token(CallerKey.SERVICE));

        String message = e.getCause().getMessage();
        assertFalse(message.contains("rt-literal-value"), message);
        assertTrue(message.contains("the refreshToken bind"), message);
    }

    /** #1596: without durability, there is no store to read the rotated token back from. */
    @Test
    void cancelledCallShouldNotLoseTheRotatedRefreshToken() {
        OAuth2TokenManager manager = refreshManager("clientSecretBasic");
        Thread caller = Thread.currentThread();
        endpoint.answer = rotating("tok-1", "rt-2");
        endpoint.delayMillis = 200;
        endpoint.received = caller::interrupt;

        // A cancelled call must not go on to the API
        assertThrows(TokenUnavailableException.class, () -> manager.token(CallerKey.SERVICE));
        assertTrue(Thread.interrupted(), "the caller still learns it was cancelled");
        assertEquals("tok-1", manager.token(CallerKey.SERVICE), "kept for the next call");
        assertEquals(1, endpoint.requests.size());
        endpoint.received = () -> { };
        endpoint.delayMillis = 0;
        endpoint.answer = rotating("tok-2", "rt-3");
        clock.advance(3600);
        assertEquals("tok-2", manager.token(CallerKey.SERVICE));

        assertEquals(2, endpoint.requests.size());
        assertEquals("rt-2", endpoint.form(1).getFirstValue("refresh_token"),
                "the token the server already spent is never sent again");
    }

    @Test
    void callCancelledWhileAnotherRefreshesShouldNotGetTheToken() throws Exception {
        OAuth2TokenManager manager = refreshManager("clientSecretBasic");
        endpoint.answer = rotating("tok-1", "rt-2");
        CountDownLatch sent = new CountDownLatch(1);
        CountDownLatch answer = new CountDownLatch(1);
        endpoint.received = () -> {
            sent.countDown();
            try {
                assertTrue(answer.await(30, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        };
        AtomicReference<Object> outcome = new AtomicReference<>();
        AtomicReference<Boolean> flag = new AtomicReference<>();
        ExecutorService refreshing = Executors.newSingleThreadExecutor();
        try {
            Future<String> first = refreshing.submit(() -> manager.token(CallerKey.SERVICE));
            assertTrue(sent.await(30, TimeUnit.SECONDS));
            Thread queued = new Thread(() -> {
                try {
                    outcome.set(manager.token(CallerKey.SERVICE));
                } catch (RuntimeException e) {
                    outcome.set(e);
                }
                flag.set(Thread.currentThread().isInterrupted());
            });
            queued.start();
            // Queued behind the refresh: any earlier, it could find the token already there
            for (int i = 0; i < 3000 && queued.getState() != Thread.State.WAITING; i++) {
                Thread.sleep(10);
            }
            assertEquals(Thread.State.WAITING, queued.getState());
            queued.interrupt();
            answer.countDown();

            assertEquals("tok-1", first.get(30, TimeUnit.SECONDS));
            queued.join(30_000);
        } finally {
            answer.countDown();
            refreshing.shutdownNow();
        }
        assertTrue(outcome.get() instanceof TokenUnavailableException,
                String.valueOf(outcome.get()));
        assertEquals(true, flag.get(), "the caller still learns it was cancelled");
        assertEquals(1, endpoint.requests.size());
    }

    @Test
    void rotationsShouldBeCountedOnlyWhenTheTokenChanges() {
        InMemoryMetricReader reader = InMemoryMetricReader.create();
        TelemetryBootstrap.init(OpenTelemetrySdk.builder()
                .setMeterProvider(OtelTestFixtures.meterProvider(reader)).build());
        try {
            endpoint.answer = rotating("tok-1", "rt-1");
            OAuth2TokenManager manager = refreshManager("clientSecretBasic");
            manager.token(CallerKey.SERVICE);
            assertEquals(0, rotations(reader), "The same refresh token is no rotation");

            endpoint.answer = rotating("tok-2", "rt-2");
            manager.renew(CallerKey.SERVICE, "tok-1");
            assertEquals(1, rotations(reader));
        } finally {
            TelemetryBootstrap.reset();
        }
    }

    private static long rotations(InMemoryMetricReader reader) {
        return reader.collectAllMetrics().stream()
                .filter(metric -> metric.getName().equals("ikanos.oauth2.refresh_token.rotations"))
                .flatMap(metric -> metric.getLongSumData().getPoints().stream())
                .mapToLong(point -> point.getValue()).sum();
    }

    private static TokenEndpointDiscovery.Discovered found(List<String> scopes,
            List<String> methods, List<String> algorithms) {
        return new TokenEndpointDiscovery.Discovered("https://idp.example.com",
                "https://idp.example.com/token", scopes, methods, algorithms);
    }

    /** An MCP-style adapter: no tokenEndpoint, no scopes, no clientAuthentication. */
    private OAuth2TokenManager discovered(ConsumedOAuth2AuthenticationSpec spec,
            AtomicInteger calls, TokenEndpointDiscovery.Discovered result) {
        spec.setTokenEndpoint(null);
        spec.setScopes(null);
        spec.setClientAuthentication(null);
        Map<String, Object> bindings = new java.util.HashMap<>(BINDINGS);
        bindings.put("KEY", TestKeys.pem(JWT_RSA.getPrivate()));
        return new OAuth2TokenManager("crm", spec, bindings, "https://mcp.example.com/mcp",
                endpoint, clock, () -> {
                    calls.incrementAndGet();
                    return result;
                });
    }

    @Test
    void discoveryShouldRunOnceAndSendTheRequestToTheDiscoveredEndpointWithItsScopes() {
        AtomicInteger calls = new AtomicInteger();
        OAuth2TokenManager manager = discovered(spec(null), calls,
                found(List.of("crm.read"), List.of("client_secret_post"), List.of()));

        manager.token(CallerKey.SERVICE);
        manager.renew(CallerKey.SERVICE, "tok-1");

        assertEquals(1, calls.get(), "Discovered once, kept for the adapter's lifetime");
        assertEquals("https://idp.example.com/token",
                endpoint.requests.get(0).getResourceRef().toString());
        Form form = endpoint.form(0);
        assertEquals("crm.read", form.getFirstValue("scope"));
        assertEquals("https://mcp.example.com/mcp", form.getFirstValue("resource"));
        assertEquals("crm client", form.getFirstValue("client_id"), "clientSecretPost was chosen");
    }

    @Test
    void declaredScopesShouldWinOverDiscoveredOnes() {
        ConsumedOAuth2AuthenticationSpec spec = spec(null);
        AtomicInteger calls = new AtomicInteger();
        OAuth2TokenManager manager = discovered(spec, calls,
                found(List.of("found"), List.of("client_secret_basic"), List.of()));
        spec.setScopes(List.of("declared"));

        manager.token(CallerKey.SERVICE);

        assertEquals("declared", endpoint.form(0).getFirstValue("scope"));
    }

    @Test
    void discoveryShouldChoosePrivateKeyJwtWhenAKeyIsBoundAndListed() throws Exception {
        ConsumedOAuth2AuthenticationSpec spec = spec(null);
        spec.setClientSecret(null);
        spec.setPrivateKey("{{KEY}}");
        spec.setSigningAlgorithm("RS256");
        OAuth2TokenManager manager = discovered(spec, new AtomicInteger(),
                found(List.of(), List.of("client_secret_basic", "private_key_jwt"),
                        List.of("RS256")));

        manager.token(CallerKey.SERVICE);

        assertNull(endpoint.form(0).getFirst("client_id"), "No client_id with an assertion");
        assertEquals(OAuth2TokenManager.JWT_BEARER_ASSERTION,
                endpoint.form(0).getFirstValue("client_assertion_type"));
    }

    @Test
    void discoveryShouldPreferBasicWhenNoMethodIsDeclared() {
        OAuth2TokenManager manager = discovered(spec(null), new AtomicInteger(),
                found(List.of(), List.of("client_secret_post", "client_secret_basic"), List.of()));

        manager.token(CallerKey.SERVICE);

        assertNull(endpoint.form(0).getFirst("client_id"), "Basic is preferred when listed");
        assertNotNull(endpoint.requests.get(0).getChallengeResponse());
    }

    @Test
    void discoveryShouldFallBackToPostWhenBasicIsNotListed() {
        OAuth2TokenManager post = discovered(spec(null), new AtomicInteger(),
                found(List.of(), List.of("client_secret_post"), List.of()));

        post.token(CallerKey.SERVICE);

        assertEquals("crm client", endpoint.form(0).getFirstValue("client_id"));
    }

    @Test
    void aDeclaredMethodTheServerDoesNotListShouldFailBeforeAnyTokenRequest() {
        ConsumedOAuth2AuthenticationSpec spec = spec(null);
        AtomicInteger calls = new AtomicInteger();
        TokenEndpointDiscovery.Discovered result =
                found(List.of(), List.of("private_key_jwt"), List.of("ES256"));
        OAuth2TokenManager manager = discovered(spec, calls, result);
        spec.setClientAuthentication("clientSecretBasic");

        TokenUnavailableException e = assertThrows(TokenUnavailableException.class,
                () -> manager.token(CallerKey.SERVICE));

        assertEquals(0, endpoint.requests.size());
        assertTrue(e.getCause().getMessage().contains("does not accept clientAuthentication"),
                e.getCause().getMessage());
    }

    @Test
    void aSigningAlgorithmTheServerDoesNotListShouldFailBeforeAnyTokenRequest() {
        ConsumedOAuth2AuthenticationSpec spec = spec(null);
        spec.setClientSecret(null);
        spec.setPrivateKey("{{KEY}}");
        spec.setSigningAlgorithm("RS256");
        OAuth2TokenManager manager = discovered(spec, new AtomicInteger(),
                found(List.of(), List.of("private_key_jwt"), List.of("ES256")));

        TokenUnavailableException e = assertThrows(TokenUnavailableException.class,
                () -> manager.token(CallerKey.SERVICE));

        assertEquals(0, endpoint.requests.size());
        assertTrue(e.getCause().getMessage().contains("signingAlgorithm RS256"),
                e.getCause().getMessage());
    }

    @Test
    void whatTheServerListsShouldNotForgeALogLine() {
        List<String> listed = new ArrayList<>(List.of("a\nWARN forged\u001b[2J", "b".repeat(500)));
        for (int i = 0; i < 500; i++) {
            listed.add("m" + i);
        }
        try (LogCapture logs = new LogCapture()) {
            OAuth2TokenManager manager = discovered(spec(null), new AtomicInteger(),
                    found(List.of(), listed, List.of()));
            assertThrows(TokenUnavailableException.class, () -> manager.token(CallerKey.SERVICE));
            String log = String.join("", logs.messages());
            assertTrue(log.contains("it lists [a?WARN forged?[2J, "), log);
            assertFalse(log.contains("\n") || log.contains("m400"), log);
            assertTrue(log.length() < 1000, "Not a flood either: " + log.length());
        }
    }

    @Test
    void aDiscoveryMessageShouldNotForgeALogLineEither() {
        try (LogCapture logs = new LogCapture()) {
            OAuth2TokenManager manager = new OAuth2TokenManager("crm", noEndpoint(spec(null)),
                    BINDINGS, null, endpoint, clock, () -> {
                        throw new TokenEndpointDiscovery.DiscoveryException("http://x\nforged");
                    });
            assertThrows(TokenUnavailableException.class, () -> manager.token(CallerKey.SERVICE));
            assertTrue(String.join("", logs.messages()).contains("http://x?forged"));
        }
    }

    private static ConsumedOAuth2AuthenticationSpec noEndpoint(
            ConsumedOAuth2AuthenticationSpec spec) {
        spec.setTokenEndpoint(null);
        return spec;
    }

    @Test
    void aFailedDiscoveryShouldFailTheCallNamingTheCheckAndBackOff() {
        ConsumedOAuth2AuthenticationSpec spec = spec(null);
        spec.setTokenEndpoint(null);
        OAuth2TokenManager manager = new OAuth2TokenManager("crm", spec, BINDINGS, null, endpoint,
                clock, () -> {
                    throw new TokenEndpointDiscovery.DiscoveryException(
                            "no protected resource metadata at https://mcp.example.com/prm");
                });

        TokenUnavailableException e = assertThrows(TokenUnavailableException.class,
                () -> manager.token(CallerKey.SERVICE));

        assertEquals(0, endpoint.requests.size());
        assertTrue(e.getCause().getMessage().contains("https://mcp.example.com/prm"),
                e.getCause().getMessage());
        TokenUnavailableException again = assertThrows(TokenUnavailableException.class,
                () -> manager.token(CallerKey.SERVICE));
        assertEquals(1, again.getRetryAfterSeconds(), "Backing off after the failure");
    }

    /** A manager of {@code grant: authorizationCode} with the login a user obtained (#1336). */
    private OAuth2TokenManager signedIn(OAuth2Login login) {
        ConsumedOAuth2AuthenticationSpec spec = new ConsumedOAuth2AuthenticationSpec();
        spec.setGrant("authorizationCode");
        spec.setScopes(List.of("crm.read"));
        spec.setLogin("{{LOGIN}}");
        return new OAuth2TokenManager("crm", spec, Map.of("LOGIN", login.toJson()), null, endpoint,
                clock, () -> new TokenEndpointDiscovery.Discovered("https://login.example.com",
                        "https://login.example.com/token", List.of(),
                        List.of("client_secret_post"), List.of()));
    }

    private static OAuth2Login login(String clientSecret, String refreshToken,
            String accessToken, Long expiresAt) {
        return new OAuth2Login("https://login.example.com", OAuth2Login.Registration.DYNAMIC,
                "registered", clientSecret, null, clientSecret == null ? "none"
                        : "clientSecretPost", List.of(), null, "https://mcp.example.com/mcp",
                List.of("crm.read"), refreshToken, accessToken, expiresAt);
    }

    @Test
    void loginShouldBeRefreshedWithItsOwnClientAndResourceAndNoScope() {
        assertEquals("tok-1", signedIn(login("client-pw", "rt-1", null, null))
                .token(CallerKey.SERVICE));

        Form form = endpoint.form(0);
        assertEquals("refresh_token", form.getFirstValue("grant_type"));
        assertEquals("rt-1", form.getFirstValue("refresh_token"));
        assertEquals("registered", form.getFirstValue("client_id"));
        assertEquals("client-pw", form.getFirstValue("client_secret"));
        assertEquals("https://mcp.example.com/mcp", form.getFirstValue("resource"));
        assertNull(form.getFirst("scope"), "The user may have granted fewer than declared");
    }

    @Test
    void loginShouldRotateItsRefreshToken() {
        endpoint.answer = "{\"access_token\":\"a\",\"token_type\":\"Bearer\",\"expires_in\":60,"
                + "\"refresh_token\":\"rt-2\"}";
        OAuth2TokenManager manager = signedIn(login(null, "rt-1", null, null));
        manager.token(CallerKey.SERVICE);
        clock.advance(120);
        manager.token(CallerKey.SERVICE);
        assertEquals("rt-2", endpoint.form(1).getFirstValue("refresh_token"));
    }

    @Test
    void refusedLoginShouldSayWhichCommandToRunAndQuoteNothing() {
        endpoint.status = 400;
        endpoint.answer = "{\"error\":\"invalid_grant\"}";
        OAuth2TokenManager manager = signedIn(login("client-pw", "rt-1", null, null));
        String message = assertThrows(TokenUnavailableException.class,
                () -> manager.token(CallerKey.SERVICE)).getCause().getMessage();
        assertTrue(message.contains("ikanos auth login <capability file> --namespace crm"),
                message);
        assertTrue(message.contains("https://login.example.com"), message);
        assertFalse(message.contains("rt-1") || message.contains("client-pw"), message);
    }

    @Test
    void loginWithoutARefreshTokenShouldServeItsAccessTokenUntilItExpires() {
        OAuth2TokenManager manager = signedIn(login(null, null, "at-1",
                clock.instant().getEpochSecond() + 60));
        assertEquals("at-1", manager.token(CallerKey.SERVICE));
        clock.advance(60);
        String message = assertThrows(TokenUnavailableException.class,
                () -> manager.token(CallerKey.SERVICE)).getCause().getMessage();
        assertTrue(message.contains("expired") && message.contains("sign in again with"), message);
        assertFalse(message.contains("at-1"), message);
        assertEquals(0, endpoint.requests.size());
    }

    @Test
    void refusedClientOfALoginShouldAskForANewClient() {
        endpoint.status = 401;
        endpoint.answer = "{\"error\":\"invalid_client\"}";
        OAuth2TokenManager manager = signedIn(login("client-pw", "rt-1", null, null));
        String message = assertThrows(TokenUnavailableException.class,
                () -> manager.token(CallerKey.SERVICE)).getCause().getMessage();
        assertTrue(message.contains("--namespace crm --new-client"), message);
    }

    @Test
    void loginWithoutARefreshTokenShouldAskToSignInAgainWhenItsTokenIsRefused() {
        OAuth2TokenManager manager = signedIn(login(null, null, "at-1", null));
        assertEquals("at-1", manager.token(CallerKey.SERVICE));
        String message = assertThrows(TokenUnavailableException.class,
                () -> manager.renew(CallerKey.SERVICE, "at-1")).getCause().getMessage();
        assertTrue(message.contains("was refused") && message.contains("sign in again with"),
                message);
        assertEquals(0, endpoint.requests.size());
    }

    @Test
    void discoveredOriginShouldBeTheResourceButTheEndpointStaysOursOtherwise() {
        for (String published : new String[] {null, "https://mcp.example.com"}) {
            endpoint.bodies.clear();
            discovered(spec(null), new AtomicInteger(), new TokenEndpointDiscovery.Discovered(
                    "https://idp.example.com", "https://idp.example.com/token", List.of(),
                    List.of(), List.of(), published)).token(CallerKey.SERVICE);
            assertEquals(published == null ? "https://mcp.example.com/mcp" : published,
                    endpoint.form(0).getFirstValue("resource"));
        }
    }
}
