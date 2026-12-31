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

    /**
     * An authorization server whose refresh tokens are good once: each request gets the next one,
     * and a token already used counts as a reuse.
     */
    private final class RotatingEndpoint extends Restlet {
        private final java.util.Set<String> used = new java.util.HashSet<>();
        private String valid = "refresh-0";
        private int requests;
        private int reuses;
        private Runnable meanwhile = () -> { };

        @Override
        public synchronized void handle(Request request, Response response) {
            requests++;
            String sent;
            try {
                sent = new Form(request.getEntity().getText()).getFirstValue("refresh_token");
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            if (!sent.equals(valid)) {
                reuses += used.contains(sent) ? 1 : 0;
                response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST);
                response.setEntity("{\"error\":\"invalid_grant\"}", MediaType.APPLICATION_JSON);
                return;
            }
            used.add(sent);
            valid = "refresh-" + used.size();
            meanwhile.run();
            response.setStatus(Status.SUCCESS_OK);
            response.setEntity(token("tok-" + used.size(), 60, valid),
                    MediaType.APPLICATION_JSON);
        }
    }

    /** The store, answering nothing while {@link #down}, as a database that cannot be reached. */
    private final class Database implements io.ikanos.durable.store.ClientStateStore {
        private volatile boolean down;

        private io.ikanos.durable.store.ClientStateStore up() {
            if (down) {
                throw new IllegalStateException("unreachable");
            }
            return stores.clients();
        }

        @Override
        public java.util.Optional<io.ikanos.durable.store.ClientEntry> get(String namespace,
                String key) {
            return up().get(namespace, key);
        }

        @Override
        public long put(String namespace, String key, byte[] value, Duration ttl) {
            return up().put(namespace, key, value, ttl);
        }

        @Override
        public java.util.OptionalLong compareAndSet(String namespace, String key,
                long expectedVersion, byte[] value, Duration ttl) {
            return up().compareAndSet(namespace, key, expectedVersion, value, ttl);
        }

        @Override
        public boolean delete(String namespace, String key, long expectedVersion) {
            return up().delete(namespace, key, expectedVersion);
        }

        @Override
        public int deleteExpired(int limit) {
            return up().deleteExpired(limit);
        }
    }

    private final RotatingEndpoint server = new RotatingEndpoint();
    private final Database database = new Database();

    /** A replica of a distributed set, over {@link #database} and {@link #server}. */
    private OAuth2TokenManager pod(String owner) {
        return new OAuth2TokenManager("crm", refreshGrant(), BINDINGS, null, server, clock)
                .keepIn(ClientState.over(database, "crm", key, owner, Duration.ZERO));
    }

    /** The only process of a store of its own, as under local. */
    private OAuth2TokenManager alone(String owner) {
        return new OAuth2TokenManager("crm", refreshGrant(), BINDINGS, null, server, clock)
                .keepIn(ClientState.overOwn(database, "crm", key, owner, Duration.ZERO));
    }

    private static String send(OAuth2TokenManager manager) {
        return manager.token(CallerKey.SERVICE);
    }

    private static void assertUnavailable(OAuth2TokenManager manager) {
        assertThrows(TokenUnavailableException.class, () -> send(manager));
    }

    @Test
    void replicasShouldNeverSendASpentRefreshTokenInAnOutageOfTheStore() {
        OAuth2TokenManager podA = pod("pod-a");
        OAuth2TokenManager podB = pod("pod-b");
        // Each has refreshed, so each remembers a refresh token; only pod-b's is the current one
        assertEquals("tok-1", send(podA));
        clock.advance(Duration.ofSeconds(60));
        assertEquals("tok-2", send(podB));
        for (int outage = 0; outage < 3; outage++) {
            clock.advance(Duration.ofSeconds(60));
            int before = server.requests;
            database.down = true;
            assertUnavailable(podA);
            assertUnavailable(podB);
            assertEquals(before, server.requests, "neither can tell which token is current");
            database.down = false;
            String renewed = send(podA);
            assertEquals(renewed, send(podB));
        }
        assertEquals(0, server.reuses);
    }

    @Test
    void replicaShouldServeATokenReadFromTheStoreWhileTheStoreIsDown() {
        OAuth2TokenManager podB = pod("pod-b");
        assertEquals("tok-1", send(pod("pod-a")));
        assertEquals("tok-1", send(podB));
        database.down = true;
        clock.advance(Duration.ofSeconds(10));

        assertEquals("tok-1", send(podB));
        // Inside the refresh margin too, until it expires
        clock.advance(Duration.ofSeconds(45));
        assertEquals("tok-1", send(podB));
        clock.advance(Duration.ofSeconds(5));
        assertUnavailable(podB);
        assertEquals(1, server.requests);
    }

    @Test
    void refusedTokenShouldNotBeRenewedNorServedWhileTheStoreIsDown() {
        OAuth2TokenManager podA = pod("pod-a");
        assertEquals("tok-1", send(podA));
        database.down = true;

        assertThrows(TokenUnavailableException.class,
                () -> podA.renew(CallerKey.SERVICE, "tok-1"));
        assertUnavailable(podA);
        assertEquals(1, server.requests);
        database.down = false;
        assertEquals("tok-2", send(podA));
    }

    @Test
    void clientCredentialsShouldGoOnWithoutTheStore() {
        OAuth2TokenManager podA = new OAuth2TokenManager("crm", clientCredentials(), BINDINGS,
                null, endpoint, clock).keepIn(ClientState.over(database, "crm", key, "pod-a"));
        database.down = true;

        assertEquals("tok-1", send(podA));
        clock.advance(Duration.ofSeconds(3600));
        assertEquals("tok-2", send(podA));
    }

    @Test
    void rotatedRefreshTokenTheStoreCouldNotTakeShouldBeSavedBeforeAnyOtherRefresh()
            throws Exception {
        OAuth2TokenManager podA = pod("pod-a");
        OAuth2TokenManager podB = pod("pod-b").waiting(Duration.ofSeconds(12),
                Duration.ofSeconds(7));
        send(podA);
        send(podB);
        clock.advance(Duration.ofSeconds(60));
        // The store goes while the server rotates refresh-1 to refresh-2
        server.meanwhile = () -> database.down = true;
        assertEquals("tok-2", send(podA));
        server.meanwhile = () -> { };
        assertEquals("tok-2", send(podA), "the token itself is good");
        clock.advance(Duration.ofSeconds(60));
        assertUnavailable(podA);
        assertEquals(2, server.requests, "no refresh with a token the store does not know");

        database.down = false;
        // Whichever comes first, pod-b waits for what pod-a got
        assertEquals("tok-3", send(podB));
        assertEquals("tok-3", send(podA));
        assertEquals(0, server.reuses);
    }

    @Test
    void replicaTakingOverShouldWaitForTheTokenTheOtherWasGetting() throws Exception {
        OAuth2TokenManager podB = pod("pod-b").waiting(Duration.ofSeconds(1),
                Duration.ofSeconds(20));
        ClientState podA = ClientState.over(stores.clients(), "crm", key, "pod-a");
        String entry = podB.storeKey("oauth2/refresh-token/");
        // pod-a lost the lease after it sent refresh-0, which the server replaced
        podA.write(entry, sending("pod-a", null), null);
        server.used.add("refresh-0");
        server.valid = "refresh-1";
        CompletableFuture<String> waiting = CompletableFuture.supplyAsync(() -> send(podB));
        Thread.sleep(500);
        assertEquals(0, server.requests);
        podA.write(entry, sending(null, "refresh-1"), null);

        assertEquals("tok-2", waiting.get(10, TimeUnit.SECONDS));
        assertEquals(0, server.reuses);
    }

    @Test
    void replicaTakingOverShouldNotSendWhileTheOtherSaysItIsStillSending() throws Exception {
        OAuth2TokenManager podB = pod("pod-b").waiting(Duration.ofSeconds(1),
                Duration.ofSeconds(2));
        ClientState podA = ClientState.over(stores.clients(), "crm", key, "pod-a");
        String entry = podB.storeKey("oauth2/refresh-token/");
        podA.write(entry, sending("pod-a", null), null);
        java.util.concurrent.atomic.AtomicBoolean sent =
                new java.util.concurrent.atomic.AtomicBoolean();
        Thread alive = Thread.ofVirtual().start(() -> {
            while (!sent.get()) {
                podA.write(entry, sending("pod-a", null), null);
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });

        assertUnavailable(podB);
        assertEquals(0, server.requests);
        sent.set(true);
        alive.join();
    }

    @Test
    void replicaShouldSayItIsStillSendingWhileTheTokenEndpointIsSlow() {
        OAuth2TokenManager podA = pod("pod-a");
        String entry = podA.storeKey("oauth2/refresh-token/");
        java.util.Set<Long> versions = new java.util.TreeSet<>();
        server.meanwhile = () -> {
            for (int i = 0; i < 200 && versions.size() < 2; i++) {
                versions.add(stores.clients().get("crm", entry).orElseThrow().version());
                sleep(100);
            }
        };

        assertEquals("tok-1", send(podA));
        assertEquals(2, versions.size());
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void cancelledCallShouldNotLoseTheRotatedRefreshToken() throws Exception {
        OAuth2TokenManager podA = pod("pod-a");
        Thread caller = Thread.currentThread();
        server.meanwhile = () -> {
            caller.interrupt();
            // As an HTTP client does: an interrupt of the thread that waits drops the answer
            sleep(300);
        };

        // A cancelled call must not go on to the API
        assertUnavailable(podA);
        assertTrue(Thread.interrupted(), "the caller still learns it was cancelled");
        assertEquals("tok-1", send(podA));
        server.meanwhile = () -> { };
        clock.advance(Duration.ofSeconds(60));
        assertEquals("tok-2", send(podA));
        assertEquals(0, server.reuses);
    }

    @Test
    void replicaTakingOverFromADeadOneShouldGoOnAfterAWhile() {
        OAuth2TokenManager podB = pod("pod-b").waiting(Duration.ofSeconds(1),
                Duration.ofMillis(300));
        ClientState.over(stores.clients(), "crm", key, "pod-a").write(
                podB.storeKey("oauth2/refresh-token/"), sending("pod-a", null), null);

        assertEquals("tok-1", send(podB));
    }

    private static tools.jackson.databind.JsonNode sending(String owner, String refreshToken) {
        var node = io.ikanos.spec.util.IkanosMappers.json().createObjectNode();
        try {
            node.put("bound", java.util.HexFormat.of().formatHex(java.security.MessageDigest
                    .getInstance("SHA-256").digest("refresh-0".getBytes(StandardCharsets.UTF_8))));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        if (owner != null) {
            node.put("sending", owner);
        }
        if (refreshToken != null) {
            node.put("refreshToken", refreshToken);
        }
        return node;
    }

    @Test
    void boundRefreshTokenShouldNeverBeStored() {
        OAuth2TokenManager podA = replica("pod-a", refreshGrant(), BINDINGS);
        // This server does not rotate: the stub answers no refresh_token
        podA.token(CallerKey.SERVICE);

        tools.jackson.databind.JsonNode entry = ClientState.over(stores.clients(), "crm", key,
                "pod-b").readFresh(podA.storeKey("oauth2/refresh-token/")).orElseThrow().value();
        assertFalse(entry.has("refreshToken"));
        assertFalse(entry.has("sending"), "no one is sending it any more");
    }

    @Test
    void olderRefreshTokenInTheStoreShouldNotReplaceTheOneThisReplicaHas() {
        OAuth2TokenManager podA = pod("pod-a");
        send(podA);
        // A database restored from before the rotation
        ClientState.over(stores.clients(), "crm", key, "pod-x").write(
                podA.storeKey("oauth2/refresh-token/"), sending(null, "refresh-0"), null);
        clock.advance(Duration.ofSeconds(60));

        assertEquals("tok-2", send(podA));
        assertEquals(0, server.reuses);
    }

    @Test
    void singleProcessShouldNotStartFromTheBindWhenItCannotReadTheStore() {
        send(alone("run-1"));
        clock.advance(Duration.ofSeconds(60));
        OAuth2TokenManager restarted = alone("run-2");
        database.down = true;

        assertUnavailable(restarted);
        assertEquals(1, server.requests, "refresh-0 was spent by the run before");
        database.down = false;
        assertEquals("tok-2", send(restarted));
        assertEquals(0, server.reuses);
    }

    @Test
    void singleProcessShouldGoOnRefreshingWithoutTheStoreOnceItKnowsTheToken() throws Exception {
        OAuth2TokenManager running = alone("run-1");
        send(running);
        database.down = true;
        for (int i = 2; i < 5; i++) {
            clock.advance(Duration.ofSeconds(60));
            assertEquals("tok-" + i, send(running));
        }
        database.down = false;
        // Saved in the background, with no call: a restart then sends the newest one
        ClientState read = ClientState.over(stores.clients(), "crm", key, "reader");
        String entry = running.storeKey("oauth2/refresh-token/");
        for (int i = 0; i < 100 && !"refresh-4".equals(read.readFresh(entry).orElseThrow()
                .value().path("refreshToken").asString()); i++) {
            Thread.sleep(100);
        }
        clock.advance(Duration.ofSeconds(60));
        assertEquals("tok-5", send(alone("run-2")));
        assertEquals(0, server.reuses);
    }

    @Test
    void callsQueuedBehindAWaitInVainShouldNotWaitInTurn() {
        OAuth2TokenManager podB = pod("pod-b").waiting(Duration.ofSeconds(1),
                Duration.ofSeconds(1));
        stores.clients().put("crm", "lease:" + podB.storeKey("oauth2/refresh/"),
                "pod-a".getBytes(StandardCharsets.UTF_8), Duration.ofMinutes(5));
        assertUnavailable(podB);

        long start = System.nanoTime();
        assertUnavailable(podB);
        assertTrue(System.nanoTime() - start < 500_000_000L);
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
        OAuth2TokenManager podB = replica("pod-b", clientCredentials(), BINDINGS)
                .waiting(Duration.ofSeconds(1), Duration.ofSeconds(1));
        String lease = "lease:" + podB.storeKey("oauth2/refresh/");
        stores.clients().put("crm", lease, "pod-a".getBytes(StandardCharsets.UTF_8),
                Duration.ofMinutes(5));

        TokenUnavailableException unavailable = assertThrows(TokenUnavailableException.class,
                () -> podB.token(CallerKey.SERVICE));
        assertEquals(1, unavailable.getRetryAfterSeconds());
        assertEquals(0, endpoint.count());
    }

    private OAuth2TokenManager signedIn(String owner, String refreshToken, String accessToken) {
        ConsumedOAuth2AuthenticationSpec spec = new ConsumedOAuth2AuthenticationSpec();
        spec.setGrant("authorizationCode");
        spec.setIssuer("https://login.example.com");
        spec.setAuthorizationEndpoint("https://login.example.com/authorize");
        spec.setTokenEndpoint("https://login.example.com/token");
        spec.setClientId("crm-client");
        spec.setLogin("{{LOGIN}}");
        return replica(owner, spec, Map.of("LOGIN", new OAuth2Login("https://login.example.com",
                OAuth2Login.Registration.DECLARED, "crm-client", null, null, "none", null, null,
                null, List.of(), refreshToken, accessToken, null).toJson()));
    }

    @Test
    void rotatedTokenOfALoginShouldServeAfterARestartUntilTheNextLogin() {
        endpoint.answers.add(token("tok-1", 60, "rotated-1"));
        assertEquals("tok-1", signedIn("pod-a", "login-1", null).token(CallerKey.SERVICE));
        clock.advance(Duration.ofSeconds(120));
        assertEquals("tok-2", signedIn("pod-a2", "login-1", null).token(CallerKey.SERVICE));
        assertEquals("rotated-1", endpoint.forms.get(1).getFirstValue("refresh_token"));

        assertEquals("tok-3", signedIn("pod-a3", "login-2", null).token(CallerKey.SERVICE));
        assertEquals("login-2", endpoint.forms.get(2).getFirstValue("refresh_token"));
    }

    @Test
    void accessTokenOfALoginShouldServeWithAStoreAndGiveWayToTheNextLogin() {
        assertEquals("access-1", signedIn("pod-a", null, "access-1").token(CallerKey.SERVICE));
        assertEquals("access-1", signedIn("pod-b", null, "access-1").token(CallerKey.SERVICE));
        assertEquals("access-2", signedIn("pod-a2", null, "access-2").token(CallerKey.SERVICE));
        assertEquals(0, endpoint.count());
    }
}
