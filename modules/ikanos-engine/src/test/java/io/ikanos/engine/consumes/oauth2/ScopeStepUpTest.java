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
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.ByteArrayInputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.Form;
import org.restlet.data.Header;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Status;
import org.restlet.representation.InputRepresentation;
import org.restlet.representation.StringRepresentation;
import io.ikanos.durable.store.Stores;
import io.ikanos.durable.store.memory.MemoryStoreProvider;
import io.ikanos.engine.LogCapture;
import io.ikanos.engine.execution.ClientState;
import io.ikanos.engine.exposes.mcp.McpRequestState;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;

/**
 * The step-up on {@code 403} with {@code insufficient_scope} (#1611): one per call and scope set,
 * with the union of the scopes, against an in-process API and authorization server.
 */
class ScopeStepUpTest {

    private volatile Instant now = Instant.parse("2026-12-29T12:00:00Z");
    private final Clock clock = new Clock() {
        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    };

    /** The {@code scope} of each token request, {@code null} for none. */
    private final List<String> requested = new CopyOnWriteArrayList<>();
    /** The scopes the authorization server refuses to give. */
    private volatile Set<String> refused = Set.of();
    private volatile int serverStatus = 200;
    /** The {@code scope} member of the answer, as JSON, or {@code null}. */
    private volatile String granted;

    /** Runs before each answer. */
    private volatile Runnable slow = () -> { };

    /** Issues {@code tok<n>:<scopes>}, so the API reads the scopes from the token. */
    private final Restlet server = new Restlet() {
        @Override
        public synchronized void handle(Request request, Response response) {
            String scope;
            try {
                scope = new Form(request.getEntity().getText()).getFirstValue("scope");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            requested.add(String.valueOf(scope));
            slow.run();
            if (serverStatus != 200) {
                response.setStatus(Status.valueOf(serverStatus));
                return;
            }
            String effective = scope != null ? scope : granted == null ? "" : granted;
            if (Arrays.stream(effective.split(" ")).anyMatch(refused::contains)) {
                response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST);
                response.setEntity("{\"error\":\"invalid_scope\"}", MediaType.APPLICATION_JSON);
                return;
            }
            response.setEntity("{\"access_token\":\"tok" + requested.size() + ":" + effective
                    + "\",\"token_type\":\"Bearer\",\"expires_in\":3600"
                    + (granted == null ? "" : ",\"scope\":\"" + granted + "\"") + "}",
                    MediaType.APPLICATION_JSON);
        }
    };

    /** An API whose path names the scopes it needs; {@code /never} is never satisfied. */
    private final class Api extends Restlet {
        final List<String> tokens = new CopyOnWriteArrayList<>();
        volatile Consumer<Request> received = request -> { };

        @Override
        public void handle(Request request, Response response) {
            String token = request.getChallengeResponse().getRawValue();
            tokens.add(token);
            received.accept(request);
            String path = request.getResourceRef().getPath().substring(1);
            Set<String> needed = new TreeSet<>(Arrays.asList(path.split(",")));
            Set<String> has = Set.of(token.substring(token.indexOf(':') + 1).split(" "));
            if (!path.equals("never") && has.containsAll(needed)) {
                response.setStatus(Status.SUCCESS_OK);
                return;
            }
            response.setStatus(Status.CLIENT_ERROR_FORBIDDEN);
            response.getHeaders().add(new Header("WWW-Authenticate",
                    "Bearer error=\"insufficient_scope\", scope=\"" + String.join(" ", needed)
                            + "\""));
        }
    }

    private final Api api = new Api();

    private static ConsumedOAuth2AuthenticationSpec spec(String grant, String... scopes) {
        ConsumedOAuth2AuthenticationSpec spec = new ConsumedOAuth2AuthenticationSpec();
        spec.setGrant(grant);
        spec.setTokenEndpoint("https://idp.example.com/token");
        spec.setClientId("crm");
        spec.setClientSecret("{{SECRET}}");
        if (scopes.length > 0) {
            spec.setScopes(List.of(scopes));
        }
        return spec;
    }

    private OAuth2TokenManager manager(ConsumedOAuth2AuthenticationSpec spec) {
        return new OAuth2TokenManager("crm", spec, Map.of("SECRET", "s3cr3t", "RT", "r3fresh",
                "LOGIN", login().toJson()), null, server, clock);
    }

    private static OAuth2Login login() {
        return new OAuth2Login("https://idp.example.com", OAuth2Login.Registration.DECLARED, "crm",
                null, null, "clientSecretBasic", List.of(), null, null, List.of("read"),
                "r3fresh", null, null, List.of("read", "asked"), null, null);
    }

    private static String text(LogCapture logs) {
        return String.join("\n", logs.messages());
    }

    private int call(OAuth2TokenManager tokens, String path) {
        Request request = new Request(Method.POST, "https://api.example.com/" + path);
        request.setEntity(new StringRepresentation("{}", MediaType.APPLICATION_JSON));
        OAuth2Retry.attach(request, tokens.token(CallerKey.SERVICE));
        return OAuth2Retry.handle(api, request, new Response(request), tokens).getStatus()
                .getCode();
    }

    @Test
    void aCallShouldRequestTheUnionOfTheScopesAndRetryOnce() {
        OAuth2TokenManager tokens = manager(spec("clientCredentials", "read"));

        assertEquals(200, call(tokens, "write"));
        assertEquals(List.of("read", "read write"), requested);
        assertEquals(2, api.tokens.size());

        // Kept for the next calls: neither scope needs another token
        assertEquals(200, call(tokens, "read"));
        assertEquals(200, call(tokens, "write"));
        assertEquals(2, requested.size());
    }

    @Test
    void scopesOfSeveralStepUpsShouldAddUp() {
        OAuth2TokenManager tokens = manager(spec("clientCredentials", "read"));
        call(tokens, "write");
        assertEquals(200, call(tokens, "admin"));
        assertEquals("read write admin", requested.getLast());
    }

    @Test
    void anApiNeverSatisfiedShouldCostOneTokenRequestAndNoLoop() {
        OAuth2TokenManager tokens = manager(spec("clientCredentials", "read"));
        for (int i = 0; i < 4; i++) {
            assertEquals(403, call(tokens, "never"));
        }
        assertEquals(List.of("read", "read never"), requested, "One step-up for the scope set");
        assertEquals(5, api.tokens.size(), "One retry, of the first call only");
    }

    @Test
    void refusedScopesShouldLeaveTheTokenInUseAndNotBeAskedAgainForAWhile() {
        refused = Set.of("admin");
        OAuth2TokenManager tokens = manager(spec("clientCredentials", "read"));
        assertEquals(403, call(tokens, "admin"));
        assertEquals(403, call(tokens, "admin"));
        assertEquals(200, call(tokens, "read"), "The current token still serves");
        assertEquals(List.of("read", "read admin"), requested);

        assertEquals(200, call(tokens, "write"), "Without the refused scope, at once");
        assertEquals("read write", requested.getLast());

        now = now.plus(OAuth2TokenManager.REFUSED_SCOPES_WAIT);
        refused = Set.of();
        assertEquals(200, call(tokens, "admin"), "Granted since");
    }

    @Test
    void anApiThatAsksForEverNewScopesShouldBeStopped() {
        refused = Set.of("bad");
        OAuth2TokenManager tokens = manager(spec("clientCredentials", "read"));
        for (int i = 0; i < 30; i++) {
            call(tokens, "bad,s" + i);
        }
        assertEquals(1 + OAuth2TokenManager.MAX_REFUSED_SCOPE_SETS, requested.size());
    }

    @Test
    void aFailingAuthorizationServerShouldLeaveTheTokenInUse() {
        OAuth2TokenManager tokens = manager(spec("clientCredentials", "read"));
        assertEquals(200, call(tokens, "read"));
        serverStatus = 503;
        assertEquals(403, call(tokens, "write"));
        assertEquals(200, call(tokens, "read"));
        serverStatus = 200;
        now = now.plusSeconds(2);
        assertEquals(200, call(tokens, "write"), "Tried again once the wait is over");
    }

    @Test
    void scopesGivenByDefaultShouldBeKeptWhenOthersAreAskedFor() {
        granted = "basic";
        OAuth2TokenManager tokens = manager(spec("clientCredentials"));
        call(tokens, "write");
        assertEquals(List.of("null", "basic write"), requested);
    }

    @Test
    void scopesGivenByDefaultShouldBeKeptWhateverIsCalledFirst() {
        granted = "basic";
        OAuth2TokenManager tokens = manager(spec("clientCredentials"));
        tokens.require(CallerKey.SERVICE, List.of("write"));
        assertEquals(200, call(tokens, "write,basic"));
        assertEquals(List.of("null", "basic write"), requested);
    }

    @Test
    void scopesWithdrawnLaterShouldNotStopTheConfiguredOnes() {
        OAuth2TokenManager tokens = manager(spec("clientCredentials", "read"));
        assertEquals(200, call(tokens, "write"));
        refused = Set.of("write");
        now = now.plus(Duration.ofHours(2));

        assertEquals(200, call(tokens, "read"));
        assertEquals(List.of("read", "read write", "read write", "read"), requested);
        assertEquals(403, call(tokens, "write"));
        assertEquals(4, requested.size(), "Not asked for again for a while");
    }

    @Test
    void otherCallsShouldGoOnWithTheCurrentTokenDuringAStepUp() throws Exception {
        OAuth2TokenManager tokens = manager(spec("clientCredentials", "read"));
        tokens.token(CallerKey.SERVICE);
        CountDownLatch asked = new CountDownLatch(1);
        CountDownLatch answer = new CountDownLatch(1);
        slow = () -> {
            asked.countDown();
            try {
                answer.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> stepping = pool.submit(() -> call(tokens, "write"));
            assertTrue(asked.await(10, TimeUnit.SECONDS));
            assertEquals("tok1:read", assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> tokens.token(CallerKey.SERVICE)));
            // But not a call that needs the scopes being asked for: it waits for the new token
            Future<String> needing = pool.submit(() -> {
                tokens.require(CallerKey.SERVICE, List.of("write"));
                return tokens.token(CallerKey.SERVICE);
            });
            assertThrows(TimeoutException.class, () -> needing.get(300, TimeUnit.MILLISECONDS));
            answer.countDown();
            assertEquals(200, stepping.get(10, TimeUnit.SECONDS));
            assertEquals("tok2:read write", needing.get(10, TimeUnit.SECONDS));
            assertEquals(2, requested.size());
        } finally {
            answer.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void aStreamedBodyShouldNotBeSentAgain() {
        OAuth2TokenManager tokens = manager(spec("clientCredentials", "read"));
        Request request = new Request(Method.POST, "https://api.example.com/write");
        request.setEntity(new InputRepresentation(new ByteArrayInputStream(new byte[] {1}),
                MediaType.APPLICATION_OCTET_STREAM));
        OAuth2Retry.attach(request, tokens.token(CallerKey.SERVICE));

        assertEquals(403, OAuth2Retry.handle(api, request, new Response(request), tokens)
                .getStatus().getCode());
        assertEquals(1, api.tokens.size());
        assertEquals(1, requested.size());
    }

    @Test
    void concurrentCallsShouldShareOneStepUp() throws Exception {
        OAuth2TokenManager tokens = manager(spec("clientCredentials", "read"));
        tokens.token(CallerKey.SERVICE);
        CyclicBarrier together = new CyclicBarrier(6);
        api.received = request -> {
            // All refused with the first token before any of them steps up
            if (request.getChallengeResponse().getRawValue().startsWith("tok1:")) {
                try {
                    together.await(10, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        };
        ExecutorService pool = Executors.newFixedThreadPool(6);
        try {
            List<Future<Integer>> calls = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                calls.add(pool.submit(() -> call(tokens, "write")));
            }
            for (Future<Integer> call : calls) {
                assertEquals(200, call.get(10, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(List.of("read", "read write"), requested);
        assertEquals(12, api.tokens.size());
    }

    @Test
    void aCallCancelledDuringTheStepUpShouldNotBeSentAgain() {
        OAuth2TokenManager tokens = manager(spec("clientCredentials", "read"));
        api.received = request -> Thread.currentThread().interrupt();
        assertThrows(TokenUnavailableException.class, () -> call(tokens, "write"));
        assertTrue(Thread.interrupted());
        assertEquals(1, api.tokens.size());
        api.received = request -> { };
        assertEquals(200, call(tokens, "write"), "The token stays for the next call");
        assertEquals(2, requested.size());
    }

    @Test
    void aRefreshTokenShouldNotAskForMoreAndSaySo() {
        ConsumedOAuth2AuthenticationSpec spec = spec("refreshToken", "read");
        spec.setRefreshToken("{{RT}}");
        try (LogCapture logs = new LogCapture()) {
            assertEquals(403, call(manager(spec), "write"));
            assertTrue(text(logs).contains("only the scopes the user granted"), text(logs));
        }
        assertEquals(1, requested.size());
    }

    @Test
    void aLoginShouldNameTheCommandWithTheMissingScopesOnly() {
        ConsumedOAuth2AuthenticationSpec spec = spec("authorizationCode");
        spec.setLogin("{{LOGIN}}");
        try (LogCapture logs = new LogCapture()) {
            assertEquals(403, call(manager(spec), "read,write"));
            assertTrue(text(logs).contains("sign in again with ikanos auth login <capability file>"
                    + " --namespace crm '--scope=write'"), text(logs));
            assertFalse(text(logs).contains("r3fresh") || text(logs).contains("tok1")
                    || text(logs).contains("s3cr3t"), text(logs));
        }
        assertEquals(1, requested.size());
        assertEquals(1, api.tokens.size());
    }

    @Test
    void aLoginThatAskedForTheScopesAlreadyShouldNotAskToSignInAgain() {
        ConsumedOAuth2AuthenticationSpec spec = spec("authorizationCode");
        spec.setLogin("{{LOGIN}}");
        try (LogCapture logs = new LogCapture()) {
            call(manager(spec), "asked");
            assertFalse(text(logs).contains("sign in again"), text(logs));
            assertTrue(text(logs).contains("asked for them already"), text(logs));
        }
    }

    @Test
    void theCommandShouldBeSafeToPasteWhateverTheApiAsksFor() {
        List<String> hostile = BearerChallenge.scopes(
                "$(calc) `calc` ;calc |calc &calc --new-client -n a'b a\"b a\\b \u001b[2J ok:x");
        String command = OAuth2Login.command("crm", hostile);
        assertEquals("ikanos auth login <capability file> --namespace crm '--scope=ok:x'",
                command);
        assertTrue(hostile.contains("$(calc)"), "Listed in the message, not in the command");
    }

    @Test
    void requiredScopesShouldBeInTheFirstTokenAndNeverFailTheCall() {
        OAuth2TokenManager tokens = manager(spec("clientCredentials", "read"));
        tokens.require(CallerKey.SERVICE, List.of("write"));
        assertEquals(200, call(tokens, "write"));
        assertEquals(List.of("read write"), requested);

        refused = Set.of("admin");
        tokens.require(CallerKey.SERVICE, List.of("admin"));
        assertEquals(200, call(tokens, "write"));
        assertEquals(403, call(tokens, "admin"));
        assertEquals(2, requested.size(), "The refused set is asked for once");
    }

    @Test
    void replicasShouldShareTheScopesTheyLearn() {
        try (Stores stores = MemoryStoreProvider.openStores(clock)) {
            SecretKey key = McpRequestState.randomKey();
            OAuth2TokenManager one = manager(spec("clientCredentials", "read"))
                    .keepIn(ClientState.over(stores.clients(), "crm", key, "one"));
            OAuth2TokenManager two = manager(spec("clientCredentials", "read"))
                    .keepIn(ClientState.over(stores.clients(), "crm", key, "two"));
            assertEquals(200, call(one, "read"));
            assertEquals(200, call(two, "read"));
            assertEquals(200, call(one, "write"));
            assertEquals(200, call(two, "write"), "With the token the other one stepped up to");
            assertEquals(List.of("read", "read write"), requested);
            now = now.plus(Duration.ofHours(2));
            assertEquals(200, call(two, "write"));
            assertEquals("read write", requested.getLast());
        }
    }

    @Test
    void defaultScopesShouldBeKnownFromTheStoredToken() {
        granted = "basic";
        try (Stores stores = MemoryStoreProvider.openStores(clock)) {
            SecretKey key = McpRequestState.randomKey();
            OAuth2TokenManager one = manager(spec("clientCredentials"))
                    .keepIn(ClientState.over(stores.clients(), "crm", key, "one"));
            OAuth2TokenManager two = manager(spec("clientCredentials"))
                    .keepIn(ClientState.over(stores.clients(), "crm", key, "two"));
            one.token(CallerKey.SERVICE);
            two.require(CallerKey.SERVICE, List.of("write"));
            assertEquals(List.of("null", "basic write"), requested);
        }
    }

    @Test
    void scopesOfAnotherReplicaShouldNotHaveTheOnesOfThisCallRefused() {
        try (Stores stores = MemoryStoreProvider.openStores(clock)) {
            SecretKey key = McpRequestState.randomKey();
            OAuth2TokenManager one = manager(spec("clientCredentials", "read"))
                    .keepIn(ClientState.over(stores.clients(), "crm", key, "one"));
            OAuth2TokenManager two = manager(spec("clientCredentials", "read"))
                    .keepIn(ClientState.over(stores.clients(), "crm", key, "two"));
            assertEquals(200, call(two, "read"));
            assertEquals(200, call(one, "gone"));
            refused = Set.of("gone");
            assertEquals(200, call(two, "write"));
            assertEquals("read write", requested.getLast());
        }
    }

    @Test
    void anAnswerThatIsNoOAuthErrorShouldNotDropTheScopesLearnt() {
        OAuth2TokenManager tokens = manager(spec("clientCredentials", "read"));
        assertEquals(200, call(tokens, "write"));
        now = now.plusSeconds(3550);
        serverStatus = 404;
        assertEquals(200, call(tokens, "write"), "The token in use, still valid");
        serverStatus = 200;
        now = now.plusSeconds(5);
        assertEquals(200, call(tokens, "write"));
        assertEquals("read write", requested.getLast());
    }

    @Test
    void replicasThatLearnDifferentScopesShouldEndWithOneToken() {
        try (Stores stores = MemoryStoreProvider.openStores(clock)) {
            SecretKey key = McpRequestState.randomKey();
            OAuth2TokenManager one = manager(spec("clientCredentials", "read"))
                    .keepIn(ClientState.over(stores.clients(), "crm", key, "one"));
            OAuth2TokenManager two = manager(spec("clientCredentials", "read"))
                    .keepIn(ClientState.over(stores.clients(), "crm", key, "two"));
            assertEquals(200, call(two, "read"));
            assertEquals(200, call(one, "write"));
            assertEquals(200, call(two, "admin"));
            assertEquals(Set.of("read", "write", "admin"),
                    Set.of(requested.getLast().split(" ")));
            int before = requested.size();
            // In the refresh margin: the store still holds the token
            now = now.plusSeconds(3550);
            assertEquals(200, call(one, "write,admin"));
            assertEquals(200, call(two, "write,admin"));
            assertEquals(before + 1, requested.size(), "One renewal for both");
        }
    }
}
