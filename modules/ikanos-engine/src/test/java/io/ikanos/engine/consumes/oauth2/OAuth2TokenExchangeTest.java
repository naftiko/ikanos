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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.ChallengeResponse;
import org.restlet.data.ChallengeScheme;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Status;
import com.nimbusds.jwt.JWTClaimsSet;
import io.ikanos.engine.execution.ClientState;
import io.ikanos.engine.exposes.OAuth2AuthenticationRestlet;
import io.ikanos.engine.exposes.mcp.McpRequestState;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.http.ConsumedTokenExchangeSpec;

/**
 * {@code propagation: exchange} (#1631): the tokens {@link OAuth2TokenManager} keeps are each
 * caller's own, for as long as that caller's token, and never the adapter's.
 */
@Timeout(60)
class OAuth2TokenExchangeTest {

    private static final Instant START = Instant.parse("2026-12-30T12:00:00Z");
    private static final String EXCHANGE = "urn:ietf:params:oauth:grant-type:token-exchange";
    private static final String ACCESS_TOKEN = "urn:ietf:params:oauth:token-type:access_token";

    private final MovableClock clock = new MovableClock();
    private final AuthorizationServer server = new AuthorizationServer();

    private static final class MovableClock extends Clock {
        private volatile Instant now = START;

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
            return now;
        }
    }

    /** Answers each request from its form: by default, a token named after the caller's. */
    private static final class AuthorizationServer extends Restlet {
        final List<Map<String, String>> requests = new CopyOnWriteArrayList<>();
        volatile Function<Map<String, String>, String> answer =
                form -> token("for-" + subject(form), 600);

        static String subject(Map<String, String> form) {
            return form.getOrDefault("subject_token", form.get("assertion"));
        }

        static String token(String value, int expiresIn) {
            return "{\"access_token\":\"" + value + "\",\"token_type\":\"Bearer\","
                    + "\"issued_token_type\":\"" + ACCESS_TOKEN + "\",\"expires_in\":"
                    + expiresIn + "}";
        }

        @Override
        public void handle(Request request, Response response) {
            Map<String, String> form;
            try {
                form = ExchangeEndpoint.form(request.getEntity().getText());
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
            requests.add(form);
            String body = answer.apply(form);
            response.setStatus(body.contains("\"error\"") ? Status.CLIENT_ERROR_BAD_REQUEST
                    : Status.SUCCESS_OK);
            response.setEntity(body, MediaType.APPLICATION_JSON);
        }
    }

    private static ConsumedOAuth2AuthenticationSpec spec() {
        ConsumedOAuth2AuthenticationSpec spec = new ConsumedOAuth2AuthenticationSpec();
        spec.setPropagation("exchange");
        spec.setTokenEndpoint("https://as.example.com/token");
        spec.setClientId("ikanos");
        spec.setClientSecret("{{SECRET}}");
        spec.setClientAuthentication("clientSecretPost");
        return spec;
    }

    private OAuth2TokenManager manager(ConsumedOAuth2AuthenticationSpec spec) {
        return new OAuth2TokenManager("crm", spec, Map.of("SECRET", "s3cr3t", "API", "crm-api"),
                null, server, clock);
    }

    private static LiveCaller caller(String subject, String token) {
        return caller(subject, token, START.plusSeconds(3600));
    }

    private static LiveCaller caller(String subject, String token, Instant expiresAt) {
        return new LiveCaller(token, "https://idp.example.com", subject, "agent", expiresAt,
                Set.of());
    }

    /** The token a call of {@code caller} sends. */
    private static String tokenOf(OAuth2TokenManager manager, LiveCaller caller) {
        return LiveCaller.runAs(caller, () -> {
            OAuth2TokenManager own = manager.forCaller();
            return own.token(own.owner());
        });
    }

    private static CallerTokenException refused(OAuth2TokenManager manager, LiveCaller caller) {
        return assertThrows(CallerTokenException.class, () -> tokenOf(manager, caller));
    }

    @Test
    void exchangeShouldSendTheFieldsOfRfc8693() {
        ConsumedOAuth2AuthenticationSpec spec = spec();
        spec.setScopes(List.of("contacts:read", "contacts:write"));
        ConsumedTokenExchangeSpec exchange = new ConsumedTokenExchangeSpec();
        exchange.setAudience("{{API}}");
        exchange.setResource("https://crm.example.com");
        exchange.setRequestedTokenType("jwt");
        spec.setTokenExchange(exchange);

        assertEquals("for-t1", tokenOf(manager(spec), caller("alice", "t1")));

        assertEquals(List.of(Map.of("grant_type", EXCHANGE, "subject_token", "t1",
                "subject_token_type", ACCESS_TOKEN, "requested_token_type",
                "urn:ietf:params:oauth:token-type:jwt", "audience", "crm-api", "resource",
                "https://crm.example.com", "scope", "contacts:read contacts:write", "client_id",
                "ikanos", "client_secret", "s3cr3t")), server.requests);
    }

    @Test
    void exchangeShouldSendTheFieldsOfTheEntraOnBehalfOfFlow() {
        ConsumedOAuth2AuthenticationSpec spec = spec();
        spec.setScopes(List.of("api://crm/.default"));
        ConsumedTokenExchangeSpec exchange = new ConsumedTokenExchangeSpec();
        exchange.setProtocol("entraOnBehalfOf");
        spec.setTokenExchange(exchange);
        // Entra ID gives no issued_token_type
        server.answer = form -> "{\"access_token\":\"obo\",\"token_type\":\"Bearer\","
                + "\"expires_in\":3599,\"refresh_token\":\"ignored\"}";

        assertEquals("obo", tokenOf(manager(spec), caller("alice", "t1")));

        assertEquals(List.of(Map.of("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer",
                "assertion", "t1", "requested_token_use", "on_behalf_of", "scope",
                "api://crm/.default", "client_id", "ikanos", "client_secret", "s3cr3t")),
                server.requests);
    }

    @Test
    void concurrentCallersShouldNeverGetTheTokenOfAnother() throws Exception {
        OAuth2TokenManager manager = manager(spec());
        List<LiveCaller> callers = List.of(caller("alice", "alice-wide"),
                caller("alice", "alice-narrow"), caller("bob", "bob-1"));
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Boolean>> calls = new ArrayList<>();
            for (int i = 0; i < 300; i++) {
                LiveCaller caller = callers.get(i % callers.size());
                calls.add(pool.submit(() -> {
                    start.await();
                    return ("for-" + caller.token()).equals(tokenOf(manager, caller));
                }));
            }
            start.countDown();
            for (Future<Boolean> call : calls) {
                assertTrue(call.get(30, TimeUnit.SECONDS));
            }
        }
        assertEquals(3, server.requests.size(), "One exchange per caller token");
    }

    @Test
    void slowExchangeShouldNotDelayAnotherCaller() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch asked = new CountDownLatch(1);
        server.answer = form -> {
            if ("slow".equals(AuthorizationServer.subject(form))) {
                asked.countDown();
                await(release);
            }
            return AuthorizationServer.token("for-" + AuthorizationServer.subject(form), 600);
        };
        OAuth2TokenManager manager = manager(spec());
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> slow =
                    pool.submit(() -> tokenOf(manager, caller("alice", "slow")));
            asked.await();
            try {
                assertEquals("for-fast", pool.submit(() ->
                        tokenOf(manager, caller("bob", "fast"))).get(10, TimeUnit.SECONDS));
                assertFalse(slow.isDone());
            } finally {
                release.countDown();
            }
            assertEquals("for-slow", slow.get(10, TimeUnit.SECONDS));
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void callWithoutAUsableCallerShouldFailAndSendNothing() {
        OAuth2TokenManager manager = manager(spec());

        assertEquals("no-caller", refused(manager, null).getReason());
        assertEquals("no-identity", refused(manager, new LiveCaller("t", null, "alice", null,
                null, Set.of())).getReason());
        assertEquals("no-identity", refused(manager, new LiveCaller("t",
                "https://idp.example.com", " ", null, null, Set.of())).getReason());
        assertEquals("expired", refused(manager, caller("alice", "t", START)).getReason());
        // Never the adapter's own identity
        assertThrows(IllegalArgumentException.class, () -> manager.token(CallerKey.SERVICE));
        assertTrue(server.requests.isEmpty());
    }

    @Test
    void managerOfOneCallerShouldRefuseAnother() {
        OAuth2TokenManager manager = manager(spec());
        LiveCaller alice = caller("alice", "t1");
        LiveCaller bob = caller("bob", "t2");
        OAuth2TokenManager own = LiveCaller.runAs(alice, manager::forCaller);

        assertSame(own, LiveCaller.runAs(alice, own::forCaller));
        assertThrows(CallerTokenException.class, () -> LiveCaller.runAs(bob, own::forCaller));
        assertThrows(CallerTokenException.class, () -> tokenOf(own, bob));
        assertThrows(CallerTokenException.class, () -> own.token(own.owner()));
        assertTrue(server.requests.isEmpty());
    }

    @Test
    void tokenShouldEndWithTheCallersOwn() {
        server.answer = form -> AuthorizationServer.token("n" + server.requests.size(), 86_400);
        OAuth2TokenManager manager = manager(spec());
        LiveCaller alice = caller("alice", "t1", START.plusSeconds(100));

        assertEquals("n1", tokenOf(manager, alice));
        clock.now = START.plusSeconds(99);
        assertEquals("n1", tokenOf(manager, alice));
        clock.now = START.plusSeconds(100);
        assertEquals("expired", refused(manager, alice).getReason());
        assertEquals(1, server.requests.size());

        tokenOf(manager, caller("bob", "t2"));
        assertEquals(1, manager.callerCount(), "Nothing of the expired caller is kept");
    }

    @Test
    void tokenWithoutAnyExpiryShouldBeExchangedAgain() {
        server.answer = form -> "{\"access_token\":\"n" + server.requests.size()
                + "\",\"token_type\":\"Bearer\",\"issued_token_type\":\"" + ACCESS_TOKEN + "\"}";
        OAuth2TokenManager manager = manager(spec());
        LiveCaller alice = caller("alice", "t1", null);

        assertEquals("n1", tokenOf(manager, alice));
        clock.now = START.plus(OAuth2TokenManager.UNDATED_EXCHANGE);
        assertEquals("n2", tokenOf(manager, alice));
    }

    @Test
    void callersShouldBeBoundedByDroppingTheLeastRecent() {
        OAuth2TokenManager manager = manager(spec());
        for (int i = 0; i <= OAuth2TokenManager.MAX_CALLERS; i++) {
            tokenOf(manager, caller("user-" + i, "t" + i));
        }
        assertEquals(OAuth2TokenManager.MAX_CALLERS, manager.callerCount());
        int before = server.requests.size();

        tokenOf(manager, caller("user-1", "t1"));
        assertEquals(before, server.requests.size(), "Still kept");
        tokenOf(manager, caller("user-0", "t0"));
        assertEquals(before + 1, server.requests.size(), "Dropped, so exchanged again");
    }

    @Test
    void durabilityStoreShouldNeverHoldTheTokenOfACaller() {
        try (var stores = io.ikanos.durable.store.memory.MemoryStoreProvider.openStores(clock)) {
            var key = McpRequestState.randomKey();
            LiveCaller alice = caller("alice", "t1");
            for (String replica : List.of("pod-a", "pod-b")) {
                assertEquals("for-t1", tokenOf(manager(spec()).keepIn(
                        ClientState.over(stores.clients(), "crm", key, replica)), alice));
            }
            assertEquals(2, server.requests.size(), "The second found nothing of the first's");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"invalid_grant", "invalid_request", "interaction_required",
            "consent_required", "access_denied"})
    void refusalOfTheCallersTokenShouldBeThatCallersOnly(String code) {
        server.answer = form -> "leaky".equals(AuthorizationServer.subject(form))
                ? "{\"error\":\"" + code + "\",\"error_description\":\"leaky\"}"
                : AuthorizationServer.token("ok", 600);
        OAuth2TokenManager manager = manager(spec());

        CallerTokenException first = refused(manager, caller("alice", "leaky"));
        assertEquals(code, first.getReason());
        assertFalse((first.getMessage() + first.getCause().getMessage()).contains("leaky"));
        assertEquals(code, refused(manager, caller("alice", "leaky")).getReason());
        assertEquals(1, server.requests.size(), "The refused caller backs off");

        assertEquals("ok", tokenOf(manager, caller("bob", "good")), "Another one does not");
        assertEquals("ok", tokenOf(manager, caller("alice", "newer")));
    }

    @Test
    void refusalOfTheClientShouldNotBlameTheCaller() {
        server.answer = form -> "{\"error\":\"invalid_client\"}";

        TokenUnavailableException e = assertThrows(TokenUnavailableException.class,
                () -> tokenOf(manager(spec()), caller("alice", "t1")));

        assertFalse(e instanceof CallerTokenException, e.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{'access_token':'x','token_type':'Bearer'}",
            "{'access_token':'x','token_type':'N_A',"
                    + "'issued_token_type':'urn:ietf:params:oauth:token-type:access_token'}",
            "{'access_token':'x','token_type':'Bearer',"
                    + "'issued_token_type':'urn:ietf:params:oauth:token-type:refresh_token'}",
            "{'access_token':'x','token_type':'Bearer',"
                    + "'issued_token_type':'urn:ietf:params:oauth:token-type:id_token'}"})
    void answerThatIsNoTokenForAnApiShouldBeRefused(String answer) {
        server.answer = form -> answer.replace('\'', '"');

        assertThrows(TokenUnavailableException.class,
                () -> tokenOf(manager(spec()), caller("alice", "t1")));
    }

    @Test
    void renewalAndStepUpShouldStayWithTheirCaller() {
        server.answer = form -> AuthorizationServer.token(AuthorizationServer.subject(form) + "#"
                + server.requests.size(), 600);
        ConsumedOAuth2AuthenticationSpec spec = spec();
        spec.setScopes(List.of("read"));
        OAuth2TokenManager manager = manager(spec);
        LiveCaller alice = caller("alice", "a");
        LiveCaller bob = caller("bob", "b");
        assertEquals("a#1", tokenOf(manager, alice));
        assertEquals("b#2", tokenOf(manager, bob));

        LiveCaller.runAs(alice, () -> {
            OAuth2TokenManager own = manager.forCaller();
            assertEquals("a#3", own.renew(own.owner(), "a#1"));
            assertEquals("a#4", own.stepUp(own.owner(), "a#3", List.of("write")));
        });

        assertEquals("read write", server.requests.get(3).get("scope"));
        assertEquals("a#4", tokenOf(manager, alice));
        assertEquals("b#2", tokenOf(manager, bob));
        assertEquals(List.of("read"),
                LiveCaller.runAs(bob, () -> manager.forCaller().requestedScopes()));
    }

    @Test
    void retryAfterA401ShouldRenewTheTokenOfTheCallerWhoSentTheRequest() {
        server.answer = form -> AuthorizationServer.token(AuthorizationServer.subject(form) + "#"
                + server.requests.size(), 600);
        OAuth2TokenManager manager = manager(spec());
        List<String> sent = new ArrayList<>();
        Restlet api = new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                sent.add(request.getChallengeResponse().getRawValue());
                response.setStatus(sent.size() == 1 ? Status.CLIENT_ERROR_UNAUTHORIZED
                        : Status.SUCCESS_OK);
            }
        };
        Request request = new Request(Method.GET, "https://crm.example.com/contacts");
        LiveCaller.runAs(caller("alice", "a"), () -> OAuth2Retry.authorize(request, manager));

        // Sent from a thread bound to someone else, as a shared connector thread could be
        Response response = LiveCaller.runAs(caller("bob", "b"),
                () -> OAuth2Retry.handle(api, request, new Response(request), manager));

        assertEquals(Status.SUCCESS_OK, response.getStatus());
        assertEquals(List.of("a#1", "a#2"), sent);
    }

    @Test
    void lazyShouldWaitForTheChallengeOfEachCaller() {
        ConsumedOAuth2AuthenticationSpec spec = spec();
        spec.setLazy(true);
        OAuth2TokenManager manager = manager(spec);
        LiveCaller alice = caller("alice", "a");
        LiveCaller.runAs(alice, () -> manager.forCaller().challenged(Map.of()));

        assertFalse(LiveCaller.runAs(alice, manager::forCaller).awaitsChallenge());
        assertTrue(LiveCaller.runAs(caller("bob", "b"), manager::forCaller).awaitsChallenge());
    }

    @Test
    void discoveryShouldRunOnceForAllCallers() {
        List<Map<String, String>> discoveries = new ArrayList<>();
        ConsumedOAuth2AuthenticationSpec spec = spec();
        spec.setTokenEndpoint(null);
        spec.setIssuer("https://as.example.com");
        OAuth2TokenManager manager = new OAuth2TokenManager("crm", spec,
                Map.of("SECRET", "s3cr3t"), "https://crm.example.com/mcp", server, clock,
                new TokenEndpointDiscovery() {
                    @Override
                    public Discovered discover(Map<String, String> challenge) {
                        discoveries.add(challenge);
                        return new Discovered("https://as.example.com",
                                "https://as.example.com/token", List.of(),
                                List.of("client_secret_post"), List.of());
                    }

                    @Override
                    public Discovered discover() {
                        return discover(Map.of());
                    }
                });

        assertEquals("for-a", tokenOf(manager, caller("alice", "a")));
        assertEquals("for-b", tokenOf(manager, caller("bob", "b")));

        assertEquals(1, discoveries.size());
        assertEquals("https://crm.example.com/mcp", server.requests.get(1).get("resource"));
    }

    @Test
    void callerShouldComeFromAValidatedTokenOnly() {
        Request request = new Request(Method.GET, "http://localhost/records");
        ChallengeResponse bearer = new ChallengeResponse(ChallengeScheme.HTTP_OAUTH_BEARER);
        bearer.setRawValue("unchecked");
        request.setChallengeResponse(bearer);
        assertNull(LiveCaller.of(request));

        request.getAttributes().put(OAuth2AuthenticationRestlet.VALIDATED_TOKEN_ATTRIBUTE, "t1");
        assertNull(LiveCaller.of(request));
        request.getAttributes().put(OAuth2AuthenticationRestlet.VALIDATED_CLAIMS_ATTRIBUTE,
                new JWTClaimsSet.Builder().issuer("https://idp.example.com").subject("alice")
                        .claim("client_id", "agent").build());
        LiveCaller caller = LiveCaller.of(request);

        CallerKey key = caller.key(List.of("read"));
        assertEquals("alice", key.subject());
        assertEquals("agent", key.authorizedParty());
        assertNotEquals(key, caller("alice", "t2").key(List.of("read")));
        assertFalse((caller + " " + key).contains("t1"));
        assertFalse((caller + " " + key).contains("alice"));
    }

    @Test
    void carriedWorkShouldRunForTheCallerThatStartedItOnly() throws Exception {
        LiveCaller alice = caller("alice", "a");
        LiveCaller bob = caller("bob", "b");
        var carried = LiveCaller.runAs(alice, () -> LiveCaller.carry(LiveCaller::current));

        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            assertSame(alice, pool.submit(carried).get());
            assertNull(pool.submit(LiveCaller::current).get(), "Nothing stays on the thread");
        }
        assertNull(LiveCaller.runAs(bob, () -> LiveCaller.runAs(null, LiveCaller::current)));
        assertNull(LiveCaller.current());
    }

    @Test
    void recordedRefusalShouldComeBackAsTheCallers() {
        TokenUnavailableException read = TokenUnavailableException
                .fromRecord(new CallerTokenException("crm", "invalid_grant").toRecord());

        CallerTokenException caller = assertInstanceOf(CallerTokenException.class, read);
        assertEquals("invalid_grant", caller.getReason());
        assertEquals("crm", caller.getNamespace());
        assertFalse(TokenUnavailableException.fromRecord("4:crm") instanceof CallerTokenException);
    }
}
