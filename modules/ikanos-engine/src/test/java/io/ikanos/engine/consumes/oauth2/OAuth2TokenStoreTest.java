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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.Form;
import org.restlet.data.MediaType;
import org.restlet.data.Status;
import io.ikanos.durable.store.Stores;
import io.ikanos.durable.store.memory.MemoryStoreProvider;
import io.ikanos.engine.execution.ClientState;
import io.ikanos.engine.exposes.mcp.McpRequestState;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;

/**
 * Unit tests of the tokens of {@link OAuth2TokenManager} kept in the durability store (#1506):
 * shared by the replicas, kept across a restart, sealed, refreshed by one replica at a time.
 * Each "replica" is a manager of its own over the same memory store.
 */
class OAuth2TokenStoreTest {

    private static final Map<String, Object> BINDINGS = Map.of("CLIENT_ID", "crm client",
            "CLIENT_SECRET", "s3cr3t", "REFRESH_TOKEN", "refresh-0");

    /** A token endpoint stub that records each request and answers from a queue. */
    private static final class TokenEndpoint extends Restlet {
        final List<Form> forms = new ArrayList<>();
        final List<String> answers = new ArrayList<>();
        /** Requests answered 503 before answering again, as a token endpoint down for a moment. */
        int failures;

        @Override
        public synchronized void handle(Request request, Response response) {
            try {
                forms.add(new Form(request.getEntity().getText()));
            } catch (Exception e) {
                forms.add(new Form());
            }
            if (failures > 0) {
                failures--;
                response.setStatus(Status.SERVER_ERROR_SERVICE_UNAVAILABLE);
                return;
            }
            response.setStatus(Status.SUCCESS_OK);
            String answer = answers.isEmpty() ? token("tok-" + forms.size(), 3600, null)
                    : answers.remove(0);
            response.setEntity(answer, MediaType.APPLICATION_JSON);
        }

        synchronized int count() {
            return forms.size();
        }
    }

    private static String token(String value, long expiresIn, String refreshToken) {
        return "{\"access_token\":\"" + value + "\",\"token_type\":\"Bearer\",\"expires_in\":"
                + expiresIn + (refreshToken == null ? ""
                        : ",\"refresh_token\":\"" + refreshToken + "\"") + "}";
    }

    private static ConsumedOAuth2AuthenticationSpec clientCredentials() {
        ConsumedOAuth2AuthenticationSpec spec = new ConsumedOAuth2AuthenticationSpec();
        spec.setGrant("clientCredentials");
        spec.setTokenEndpoint("https://login.example.com/token");
        spec.setClientId("{{CLIENT_ID}}");
        spec.setClientSecret("{{CLIENT_SECRET}}");
        spec.setScopes(List.of("crm.read"));
        return spec;
    }

    private static ConsumedOAuth2AuthenticationSpec refreshGrant() {
        ConsumedOAuth2AuthenticationSpec spec = clientCredentials();
        spec.setGrant("refreshToken");
        spec.setRefreshToken("{{REFRESH_TOKEN}}");
        return spec;
    }

    /** A clock the test moves. */
    private static final class MovableClock extends java.time.Clock {
        private volatile Instant now = Instant.parse("2026-12-22T10:00:00Z");

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public java.time.ZoneId getZone() {
            return java.time.ZoneOffset.UTC;
        }

        @Override
        public java.time.Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private final MovableClock clock = new MovableClock();
    private final Stores stores = MemoryStoreProvider.openStores(clock);
    private final SecretKey key = McpRequestState.randomKey();
    private final TokenEndpoint endpoint = new TokenEndpoint();

    @AfterEach
    void closeStores() {
        stores.close();
    }

    private OAuth2TokenManager replica(String owner, ConsumedOAuth2AuthenticationSpec spec,
            Map<String, Object> bindings) {
        return new OAuth2TokenManager("crm", spec, bindings, null, endpoint, clock)
                .keepIn(ClientState.over(stores.clients(), "crm", key, owner));
    }

    @Test
    void tokenShouldBeSharedByEveryReplicaOfTheStore() {
        OAuth2TokenManager podA = replica("pod-a", clientCredentials(), BINDINGS);
        OAuth2TokenManager podB = replica("pod-b", clientCredentials(), BINDINGS);

        assertEquals("tok-1", podA.token(CallerKey.SERVICE));
        assertEquals("tok-1", podB.token(CallerKey.SERVICE));
        assertEquals(1, endpoint.count());
    }

    @Test
    void tokenShouldBeKeptAcrossARestart() {
        replica("pod-a", clientCredentials(), BINDINGS).token(CallerKey.SERVICE);

        OAuth2TokenManager restarted = replica("pod-a2", clientCredentials(), BINDINGS);

        assertEquals("tok-1", restarted.token(CallerKey.SERVICE));
        assertEquals(1, endpoint.count());
    }

    @Test
    void tokenShouldBeRequestedAgainOnceTheStoredOneIsDueForRenewal() {
        replica("pod-a", clientCredentials(), BINDINGS).token(CallerKey.SERVICE);
        clock.advance(Duration.ofSeconds(3600));

        assertEquals("tok-2", replica("pod-b", clientCredentials(), BINDINGS)
                .token(CallerKey.SERVICE));
    }

    @Test
    void tokenShouldNotBeSharedWithAnotherConfiguration() {
        replica("pod-a", clientCredentials(), BINDINGS).token(CallerKey.SERVICE);
        ConsumedOAuth2AuthenticationSpec wider = clientCredentials();
        wider.setScopes(List.of("crm.read", "crm.write"));

        assertEquals("tok-2", replica("pod-b", wider, BINDINGS).token(CallerKey.SERVICE));
    }

    @Test
    void tokenShouldNotBeSharedWhenAnotherAudienceIsRequested() {
        replica("pod-a", clientCredentials(), BINDINGS).token(CallerKey.SERVICE);
        ConsumedOAuth2AuthenticationSpec other = clientCredentials();
        other.setTokenRequestParameters(Map.of("audience", "https://billing.example.com"));

        assertEquals("tok-2", replica("pod-b", other, BINDINGS).token(CallerKey.SERVICE));
    }

    @Test
    void accessTokenShouldNotBeReusedWhenTheRefreshTokenIsBoundAgain() {
        replica("pod-a", refreshGrant(), BINDINGS).token(CallerKey.SERVICE);
        Map<String, Object> rebound = Map.of("CLIENT_ID", "crm client", "CLIENT_SECRET",
                "s3cr3t", "REFRESH_TOKEN", "refresh-new");

        assertEquals("tok-2", replica("pod-a2", refreshGrant(), rebound)
                .token(CallerKey.SERVICE));
    }

    @Test
    void storedTokenShouldBeSealed() {
        OAuth2TokenManager podA = replica("pod-a", clientCredentials(), BINDINGS);
        podA.token(CallerKey.SERVICE);

        byte[] stored = stores.clients().get("crm", podA.storeKey("oauth2/token/"))
                .orElseThrow().value();
        assertFalse(new String(stored, StandardCharsets.ISO_8859_1).contains("tok-1"),
                "The store never holds a token in clear");
    }

    @Test
    void renewShouldRequestANewTokenWhenTheStoredOneWasRefused() {
        OAuth2TokenManager podA = replica("pod-a", clientCredentials(), BINDINGS);
        OAuth2TokenManager podB = replica("pod-b", clientCredentials(), BINDINGS);
        podA.token(CallerKey.SERVICE);
        podB.token(CallerKey.SERVICE);

        assertEquals("tok-2", podB.renew(CallerKey.SERVICE, "tok-1"));
        // The other replica takes the renewed token instead of renewing again
        assertEquals("tok-2", podA.renew(CallerKey.SERVICE, "tok-1"));
        assertEquals(2, endpoint.count());
    }

    @Test
    void refusedTokenShouldNotBeServedFromTheStoreWhileTheEndpointFails() {
        OAuth2TokenManager podA = replica("pod-a", clientCredentials(), BINDINGS);
        assertEquals("tok-1", podA.token(CallerKey.SERVICE));
        endpoint.failures = 1;
        assertThrows(TokenUnavailableException.class,
                () -> podA.renew(CallerKey.SERVICE, "tok-1"));
        clock.advance(Duration.ofSeconds(2));

        // The store still holds tok-1, refused: a new token is requested instead
        assertEquals("tok-3", podA.token(CallerKey.SERVICE));
    }

    @Test
    void rotatedRefreshTokenShouldBeKeptForTheNextStart() throws Exception {
        endpoint.answers.add(token("tok-1", 60, "refresh-1"));
        replica("pod-a", refreshGrant(), BINDINGS).token(CallerKey.SERVICE);
        clock.advance(Duration.ofSeconds(60));

        replica("pod-a2", refreshGrant(), BINDINGS).token(CallerKey.SERVICE);

        assertEquals("refresh-0", endpoint.forms.get(0).getFirstValue("refresh_token"));
        assertEquals("refresh-1", endpoint.forms.get(1).getFirstValue("refresh_token"));
    }

    @Test
    void rotatedRefreshTokenShouldBeSentNextWhenTheStoreCouldNotKeepIt() throws Exception {
        endpoint.answers.add(token("tok-1", 60, "refresh-1"));
        endpoint.answers.add(token("tok-2", 60, "refresh-2"));
        boolean[] failPuts = {false};
        io.ikanos.durable.store.ClientStateStore flaky = new FlakyStore(stores.clients(), failPuts);
        OAuth2TokenManager podA = new OAuth2TokenManager("crm", refreshGrant(), BINDINGS, null,
                endpoint, clock).keepIn(ClientState.over(flaky, "crm", key, "pod-a",
                        Duration.ZERO));
        podA.token(CallerKey.SERVICE);
        clock.advance(Duration.ofSeconds(60));
        // refresh-1 to refresh-2: the store keeps refresh-1, already spent
        failPuts[0] = true;
        podA.token(CallerKey.SERVICE);
        failPuts[0] = false;
        clock.advance(Duration.ofSeconds(60));

        podA.token(CallerKey.SERVICE);

        assertEquals("refresh-2", endpoint.forms.get(2).getFirstValue("refresh_token"));
        // Written again before the refresh: a restart sends the newest one too
        OAuth2TokenManager restarted = replica("pod-a2", refreshGrant(), BINDINGS);
        clock.advance(Duration.ofSeconds(3600));
        restarted.token(CallerKey.SERVICE);
        assertEquals("refresh-2", endpoint.forms.get(3).getFirstValue("refresh_token"));
    }

    /** A client state store whose writes fail while asked to, as a database gone for a moment. */
    private static final class FlakyStore implements io.ikanos.durable.store.ClientStateStore {

        private final io.ikanos.durable.store.ClientStateStore delegate;
        private final boolean[] failPuts;

        FlakyStore(io.ikanos.durable.store.ClientStateStore delegate, boolean[] failPuts) {
            this.delegate = delegate;
            this.failPuts = failPuts;
        }

        @Override
        public java.util.Optional<io.ikanos.durable.store.ClientEntry> get(String namespace,
                String key) {
            return delegate.get(namespace, key);
        }

        @Override
        public long put(String namespace, String key, byte[] value, Duration ttl) {
            if (failPuts[0] && key.startsWith("oauth2/refresh-token/")) {
                throw new IllegalStateException("unreachable");
            }
            return delegate.put(namespace, key, value, ttl);
        }

        @Override
        public java.util.OptionalLong compareAndSet(String namespace, String key,
                long expectedVersion, byte[] value, Duration ttl) {
            return delegate.compareAndSet(namespace, key, expectedVersion, value, ttl);
        }

        @Override
        public boolean delete(String namespace, String key, long expectedVersion) {
            return delegate.delete(namespace, key, expectedVersion);
        }

        @Override
        public int deleteExpired(int limit) {
            return delegate.deleteExpired(limit);
        }
    }

    @Test
    void rotatedRefreshTokenShouldGiveWayToANewBind() throws Exception {
        endpoint.answers.add(token("tok-1", 60, "refresh-1"));
        replica("pod-a", refreshGrant(), BINDINGS).token(CallerKey.SERVICE);
        clock.advance(Duration.ofSeconds(60));
        Map<String, Object> rebound = Map.of("CLIENT_ID", "crm client", "CLIENT_SECRET",
                "s3cr3t", "REFRESH_TOKEN", "refresh-new");

        replica("pod-a2", refreshGrant(), rebound).token(CallerKey.SERVICE);

        assertEquals("refresh-new", endpoint.forms.get(1).getFirstValue("refresh_token"));
    }

    @Test
    void replicaShouldWaitForTheTokenAnotherReplicaIsRequesting() throws Exception {
        OAuth2TokenManager podB = replica("pod-b", clientCredentials(), BINDINGS);
        String lease = "lease:" + podB.storeKey("oauth2/refresh/");
        // Another replica holds the refresh lease, and stores its token a moment later
        stores.clients().put("crm", lease, "pod-a".getBytes(StandardCharsets.UTF_8),
                Duration.ofSeconds(30));
        OAuth2TokenManager podA = replica("pod-a", clientCredentials(), BINDINGS);
        CompletableFuture<String> waiting = CompletableFuture
                .supplyAsync(() -> podB.token(CallerKey.SERVICE));
        Thread.sleep(300);
        podA.token(CallerKey.SERVICE);

        assertEquals("tok-1", waiting.get(10, TimeUnit.SECONDS));
        assertEquals(1, endpoint.count());
    }

    @Test
    void replicaShouldGiveUpWaitingWhenNoTokenComes() {
        OAuth2TokenManager podB = replica("pod-b", clientCredentials(), BINDINGS);
        String lease = "lease:" + podB.storeKey("oauth2/refresh/");
        stores.clients().put("crm", lease, "pod-a".getBytes(StandardCharsets.UTF_8),
                Duration.ofMinutes(5));

        TokenUnavailableException unavailable = assertThrows(TokenUnavailableException.class,
                () -> podB.token(CallerKey.SERVICE));
        assertEquals(1, unavailable.getRetryAfterSeconds());
        assertEquals(0, endpoint.count());
    }
}
