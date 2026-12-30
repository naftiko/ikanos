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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.Method;
import org.restlet.data.Status;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.ikanos.spec.consumes.http.OAuth2AuthenticationSpec;

/**
 * Unit tests for how {@link OAuth2AuthenticationRestlet} finds the authorization server's keys, and
 * recovers when that fails (#1600). The server's answers are scripted and time is a counter.
 */
class OAuth2KeyDiscoveryTest {

    private static final String ISSUER = "https://auth.example.com";
    private static final String RESOURCE = "https://api.example.com";
    private static final String METADATA = ISSUER + "/.well-known/oauth-authorization-server";
    private static final String OIDC = ISSUER + "/.well-known/openid-configuration";
    private static final String JWKS = ISSUER + "/jwks";
    private static final String GOOD_METADATA = "{\"jwks_uri\":\"" + JWKS + "\"}";
    private static final String FAILS = "connection failure";
    private static final long RETRY_MS =
            OAuth2AuthenticationRestlet.DISCOVERY_RETRY_AFTER_SECONDS * 1000L;

    private static RSAKey key;
    private static RSAKey rotatedKey;

    /** URI to body; no entry is an error status, {@link #FAILS} a connection failure. */
    private final Map<String, String> answers = new ConcurrentHashMap<>();
    private final List<String> fetched = new CopyOnWriteArrayList<>();
    private final AtomicLong now = new AtomicLong(1_000_000L);
    private final AtomicInteger passed = new AtomicInteger();
    private volatile CountDownLatch fetchStarted;
    private volatile CountDownLatch fetchReleased;
    private final OAuth2AuthenticationSpec spec = spec();
    private final OAuth2AuthenticationRestlet restlet = restlet();

    @BeforeAll
    static void generateKeys() throws Exception {
        key = new RSAKeyGenerator(2048).keyID("first").generate();
        rotatedKey = new RSAKeyGenerator(2048).keyID("rotated").generate();
    }

    @AfterEach
    void stopRestlet() throws Exception {
        restlet.stop();
    }

    @Test
    void validTokenShouldBeAcceptedOnceTheMetadataIsBackAfterAnErrorStatus() throws Exception {
        assertRecoversAfterTheRetryInterval();
    }

    @ParameterizedTest
    @ValueSource(strings = {FAILS, "not json", "", "null", "[]", "{}", "{\"jwks_uri\":null}",
            "{\"jwks_uri\":\"\"}", "{\"jwks_uri\":{\"a\":1}}"})
    void validTokenShouldBeAcceptedOnceUnusableMetadataIsFixed(String unusable) throws Exception {
        answers.put(METADATA, unusable);

        assertRecoversAfterTheRetryInterval();
    }

    @ParameterizedTest
    @ValueSource(strings = {FAILS, "not json", "{}", "{\"keys\":[]}"})
    void validTokenShouldBeAcceptedOnceAnUnusableKeySetIsFixed(String unusable) throws Exception {
        answers.put(METADATA, GOOD_METADATA);
        answers.put(JWKS, unusable);

        assertRecoversAfterTheRetryInterval();
    }

    @Test
    void validTokenShouldBeAcceptedOnceTheKeySetIsBackAfterAnErrorStatus() throws Exception {
        answers.put(METADATA, GOOD_METADATA);

        assertRecoversAfterTheRetryInterval();
    }

    @Test
    void retryShouldReadTheMetadataAgainWhenItsKeySetFailed() throws Exception {
        answers.put(METADATA, "{\"jwks_uri\":\"" + ISSUER + "/old\"}");
        call(token(key));
        serveKeys(key);
        now.addAndGet(RETRY_MS);

        assertEquals(Status.SUCCESS_OK, call(token(key)).getStatus());
    }

    @Test
    void failedDiscoveryShouldNotBeRetriedOnEveryRequest() throws Exception {
        call(token(key));
        now.addAndGet(RETRY_MS - 1);
        call(token(key));
        call(token(key));

        assertEquals(List.of(METADATA, OIDC), fetched);
    }

    @Test
    void requestWithoutKeysShouldGet503WithRetryAfterAndNoChallenge() throws Exception {
        Response response = call(token(key));

        assertEquals(Status.SERVER_ERROR_SERVICE_UNAVAILABLE, response.getStatus());
        assertNotNull(response.getRetryAfter());
        assertTrue(response.getChallengeRequests().isEmpty(), "The client keeps its token");
        assertEquals(0, passed.get(), "An unverified request must not go through");
    }

    @Test
    void requestWithoutATokenShouldGet401WithoutKeys() {
        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, call(null).getStatus());
        assertTrue(fetched.isEmpty());
    }

    @Test
    void malformedTokenShouldGet401WithoutKeys() {
        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, call("not.a.jwt").getStatus());
    }

    @Test
    void signedTokenWithoutClaimsShouldGet401WithoutKeys() throws Exception {
        JWSObject jws = new JWSObject(new JWSHeader(JWSAlgorithm.RS256), new Payload("text"));
        jws.sign(new RSASSASigner(key));

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, call(jws.serialize()).getStatus());
    }

    @Test
    void anonymousRequestShouldGoThroughWithoutKeysWhenNoCredentialIsRequired() {
        spec.setRequired(false);

        assertEquals(Status.SUCCESS_OK, call(null).getStatus());
        assertTrue(fetched.isEmpty());
    }

    @Test
    void tokenShouldNotGoThroughAsAnonymousWithoutKeysWhenNoCredentialIsRequired()
            throws Exception {
        spec.setRequired(false);

        assertEquals(Status.SERVER_ERROR_SERVICE_UNAVAILABLE, call(token(key)).getStatus());
        assertEquals(0, passed.get());
    }

    @Test
    void requestDuringASlowRetryShouldGet503WithoutWaiting() throws Exception {
        call(token(key));
        now.addAndGet(RETRY_MS);
        serveKeys(key);
        CompletableFuture<Response> slow = startSlowCall();

        Response during = async(() -> call(tokenOf(key)))
                .get(60, TimeUnit.SECONDS);
        fetchReleased.countDown();

        assertEquals(Status.SERVER_ERROR_SERVICE_UNAVAILABLE, during.getStatus());
        assertEquals(Status.SUCCESS_OK, slow.get(60, TimeUnit.SECONDS).getStatus());
    }

    @Test
    void requestDuringTheFirstDiscoveryShouldWaitForItsKeys() throws Exception {
        serveKeys(key);
        CompletableFuture<Response> first = startSlowCall();
        CompletableFuture<Response> second = startWaitingCall();
        fetchReleased.countDown();

        assertEquals(Status.SUCCESS_OK, first.get(60, TimeUnit.SECONDS).getStatus());
        assertEquals(Status.SUCCESS_OK, second.get(60, TimeUnit.SECONDS).getStatus());
        assertEquals(List.of(METADATA, JWKS), fetched);
    }

    @Test
    void requestsShouldStopWaitingForAFirstDiscoveryThatIsTooSlow() throws Exception {
        restlet.lookupWaitMillis = 1L;
        serveKeys(key);

        Response first = startSlowCall().get(60, TimeUnit.SECONDS);
        Response second = call(token(key));
        fetchReleased.countDown();

        assertEquals(Status.SERVER_ERROR_SERVICE_UNAVAILABLE, first.getStatus());
        assertEquals(Status.SERVER_ERROR_SERVICE_UNAVAILABLE, second.getStatus());
    }

    @Test
    void keysOfASlowDiscoveryShouldApplyWithoutWaitingForARetry() throws Exception {
        restlet.lookupWaitMillis = 1L;
        serveKeys(key);
        startSlowCall().get(60, TimeUnit.SECONDS);
        fetchReleased.countDown();
        restlet.lookupWaitMillis = TimeUnit.MINUTES.toMillis(5);

        assertEquals(Status.SUCCESS_OK, call(token(key)).getStatus());
        assertEquals(List.of(METADATA, JWKS), fetched);
    }

    @Test
    void cachedKeysShouldStillApplyWhenTheirRefreshIsTooSlow() throws Exception {
        serveKeys(key);
        call(token(key));
        now.addAndGet(OAuth2AuthenticationRestlet.JWKS_CACHE_TTL_MS);
        restlet.lookupWaitMillis = 1L;

        Response during = startSlowCall().get(60, TimeUnit.SECONDS);
        fetchReleased.countDown();

        assertEquals(Status.SUCCESS_OK, during.getStatus());
    }

    @Test
    void cachedKeysShouldStillApplyWhileTheirRefreshFails() throws Exception {
        serveKeys(key);
        call(token(key));
        answers.clear();
        now.addAndGet(OAuth2AuthenticationRestlet.JWKS_CACHE_TTL_MS);

        assertEquals(Status.SUCCESS_OK, call(token(key)).getStatus());
        assertEquals(Status.SUCCESS_OK, call(token(key)).getStatus());
        assertEquals(List.of(METADATA, JWKS, JWKS, METADATA, OIDC), fetched,
                "A failed refresh is throttled too");
    }

    @Test
    void cachedKeysShouldApplyAtOnceWhileAnotherRequestRefreshesThem() throws Exception {
        serveKeys(key);
        call(token(key));
        now.addAndGet(OAuth2AuthenticationRestlet.JWKS_CACHE_TTL_MS);
        CompletableFuture<Response> slow = startSlowCall();

        Response during = async(() -> call(tokenOf(key))).get(60, TimeUnit.SECONDS);
        assertFalse(slow.isDone(), "The refresh should still be running");
        fetchReleased.countDown();

        assertEquals(Status.SUCCESS_OK, during.getStatus());
        assertEquals(Status.SUCCESS_OK, slow.get(60, TimeUnit.SECONDS).getStatus());
    }

    @Test
    void longExpiredKeysShouldNotApplyBeforeTheirRefreshEnds() throws Exception {
        serveKeys(key);
        call(token(key));
        serveKeys(rotatedKey);
        now.addAndGet(2 * OAuth2AuthenticationRestlet.JWKS_CACHE_TTL_MS);
        CompletableFuture<Response> slow = startSlowCall();
        CompletableFuture<Response> during = startWaitingCall();
        fetchReleased.countDown();

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED,
                slow.get(60, TimeUnit.SECONDS).getStatus());
        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED,
                during.get(60, TimeUnit.SECONDS).getStatus());
    }

    @Test
    void unknownKeyShouldGet503WhenTheCurrentKeysCannotBeRead() throws Exception {
        serveKeys(key);
        call(token(key));
        answers.clear();
        now.addAndGet(OAuth2AuthenticationRestlet.JWKS_MIN_REFRESH_MS);

        assertEquals(Status.SERVER_ERROR_SERVICE_UNAVAILABLE,
                call(token(rotatedKey)).getStatus());
    }

    @Test
    void unknownKeyShouldGet401WhenTheCurrentKeysDoNotHoldIt() throws Exception {
        serveKeys(key);
        call(token(key));
        now.addAndGet(OAuth2AuthenticationRestlet.JWKS_MIN_REFRESH_MS);

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, call(token(rotatedKey)).getStatus());
    }

    @Test
    void rotatedKeyShouldBeAcceptedOnceTheKeySetHoldsIt() throws Exception {
        serveKeys(key);
        call(token(key));
        serveKeys(rotatedKey);
        now.addAndGet(OAuth2AuthenticationRestlet.JWKS_MIN_REFRESH_MS);

        assertEquals(Status.SUCCESS_OK, call(token(rotatedKey)).getStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {FAILS, "{}", "{\"keys\":[]}"})
    void rotatedKeyShouldBeAcceptedWhenTheKeySetMoved(String oldAnswer) throws Exception {
        serveKeys(key);
        call(token(key));
        answers.put(JWKS, oldAnswer);
        answers.put(METADATA, "{\"jwks_uri\":\"" + ISSUER + "/moved\"}");
        answers.put(ISSUER + "/moved", new JWKSet(rotatedKey.toPublicJWK()).toString());
        now.addAndGet(OAuth2AuthenticationRestlet.JWKS_MIN_REFRESH_MS);

        assertEquals(Status.SUCCESS_OK, call(token(rotatedKey)).getStatus());
    }

    @Test
    void withdrawnKeysShouldNoLongerApply() throws Exception {
        serveKeys(key);
        call(token(key));
        answers.put(JWKS, "{\"keys\":[]}");
        now.addAndGet(OAuth2AuthenticationRestlet.JWKS_CACHE_TTL_MS);

        assertEquals(Status.SERVER_ERROR_SERVICE_UNAVAILABLE, call(token(key)).getStatus());
    }

    @Test
    void forgedTokenShouldGet401OnceDiscoveryRecovered() throws Exception {
        call(token(key));
        serveKeys(key);
        now.addAndGet(RETRY_MS);
        RSAKey forged = new RSAKeyGenerator(2048).keyID(key.getKeyID()).generate();

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, call(token(forged)).getStatus());
        assertEquals(0, passed.get());
    }

    @Test
    void discoveryShouldBeRetriedWhenTheClockWasSetBack() throws Exception {
        call(token(key));
        serveKeys(key);
        now.addAndGet(-60_000L);

        assertEquals(Status.SUCCESS_OK, call(token(key)).getStatus());
    }

    // ─── Helpers ────────────────────────────────────────────────────────────────

    private void assertRecoversAfterTheRetryInterval() throws Exception {
        assertEquals(Status.SERVER_ERROR_SERVICE_UNAVAILABLE, call(token(key)).getStatus());
        serveKeys(key);
        now.addAndGet(RETRY_MS);
        assertEquals(Status.SUCCESS_OK, call(token(key)).getStatus());
        assertEquals(1, passed.get());
    }

    private void serveKeys(RSAKey served) {
        answers.put(METADATA, GOOD_METADATA);
        answers.put(JWKS, new JWKSet(served.toPublicJWK()).toString());
    }

    /** A call whose first lookup blocks until {@link #fetchReleased}; returns once it does. */
    private CompletableFuture<Response> startSlowCall() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        fetchReleased = new CountDownLatch(1);
        fetchStarted = started;
        CompletableFuture<Response> call = async(() -> call(tokenOf(key)));
        assertTrue(started.await(60, TimeUnit.SECONDS));
        return call;
    }

    /** A call that finds the slow one's lookup running; returns once it waits for that lookup. */
    private CompletableFuture<Response> startWaitingCall() {
        CompletableFuture<Response> result = new CompletableFuture<>();
        Thread waiting = Thread.ofVirtual().start(() -> result.complete(call(tokenOf(key))));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (waiting.getState() != Thread.State.TIMED_WAITING) {
            assertTrue(System.nanoTime() < deadline, "The request should wait for the lookup");
            Thread.onSpinWait();
        }
        return result;
    }

    /** On a thread of its own: a blocked call must not take the pool thread the next one needs. */
    private static CompletableFuture<Response> async(Supplier<Response> call) {
        CompletableFuture<Response> result = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                result.complete(call.get());
            } catch (Throwable e) {
                result.completeExceptionally(e);
            }
        });
        return result;
    }

    private Response call(String token) {
        Request request = new Request(Method.GET, RESOURCE);
        if (token != null) {
            request.getHeaders().set("Authorization", "Bearer " + token);
        }
        Response response = new Response(request);
        restlet.handle(request, response);
        return response;
    }

    private static String tokenOf(RSAKey signer) {
        try {
            return token(signer);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String token(RSAKey signer) throws Exception {
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signer.getKeyID()).build(),
                new JWTClaimsSet.Builder().issuer(ISSUER).audience(RESOURCE)
                        .expirationTime(new Date(System.currentTimeMillis() + 300_000)).build());
        jwt.sign(new RSASSASigner(signer));
        return jwt.serialize();
    }

    private static OAuth2AuthenticationSpec spec() {
        OAuth2AuthenticationSpec spec = new OAuth2AuthenticationSpec();
        spec.setAuthorizationServerUri(ISSUER);
        spec.setResource(RESOURCE);
        return spec;
    }

    private OAuth2AuthenticationRestlet restlet() {
        Restlet next = new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                passed.incrementAndGet();
                response.setStatus(Status.SUCCESS_OK);
            }
        };
        OAuth2AuthenticationRestlet result = new OAuth2AuthenticationRestlet(spec, next) {
            @Override
            protected String fetchUri(String uri) throws IOException {
                fetched.add(uri);
                CountDownLatch started = fetchStarted;
                if (started != null) {
                    fetchStarted = null;
                    started.countDown();
                    try {
                        fetchReleased.await(60, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        throw new IOException(e);
                    }
                }
                String answer = answers.get(uri);
                if (FAILS.equals(answer)) {
                    throw new IOException(answer);
                }
                return answer;
            }
        };
        result.clock = now::get;
        result.lookupWaitMillis = TimeUnit.MINUTES.toMillis(5);
        return result;
    }
}
