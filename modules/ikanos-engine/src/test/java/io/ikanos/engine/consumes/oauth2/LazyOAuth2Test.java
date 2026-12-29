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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.Header;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Status;
import org.restlet.representation.InputRepresentation;
import org.restlet.representation.StringRepresentation;
import io.ikanos.engine.consumes.http.ConsumedAuthentication;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.core.JacksonException;

/** {@code lazy: true} (#1611): no credential before the API answers {@code 401}. */
class LazyOAuth2Test {

    private final List<String> tokenRequests = new CopyOnWriteArrayList<>();
    private volatile boolean serverDown;

    private final Restlet server = new Restlet() {
        @Override
        public synchronized void handle(Request request, Response response) {
            tokenRequests.add(request.getResourceRef().toString());
            if (serverDown) {
                response.setStatus(Status.SERVER_ERROR_SERVICE_UNAVAILABLE);
                return;
            }
            response.setEntity("{\"access_token\":\"tok-" + tokenRequests.size()
                    + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}",
                    MediaType.APPLICATION_JSON);
        }
    };

    /** An API open to everyone but on {@code /private}, which takes one token. */
    private final class Api extends Restlet {
        final List<String> tokens = Collections.synchronizedList(new ArrayList<>());
        volatile String accepted = "tok-1";

        @Override
        public void handle(Request request, Response response) {
            String token = request.getChallengeResponse() == null ? null
                    : request.getChallengeResponse().getRawValue();
            tokens.add(token);
            if (request.getResourceRef().getPath().equals("/open") || accepted.equals(token)) {
                response.setStatus(Status.SUCCESS_OK);
                return;
            }
            response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
            response.getHeaders().add(new Header("WWW-Authenticate", "Bearer scope=\"a\""));
        }
    }

    private final Api api = new Api();
    private final ConsumedOAuth2AuthenticationSpec spec = spec();
    private final OAuth2TokenManager tokens =
            new OAuth2TokenManager("crm", spec, Map.of("SECRET", "s"), null, server);

    private static ConsumedOAuth2AuthenticationSpec spec() {
        ConsumedOAuth2AuthenticationSpec spec = new ConsumedOAuth2AuthenticationSpec();
        spec.setGrant("clientCredentials");
        spec.setTokenEndpoint("https://idp.example.com/token");
        spec.setClientId("crm");
        spec.setClientSecret("{{SECRET}}");
        spec.setLazy(true);
        return spec;
    }

    private Request request(String path) {
        Request request = new Request(Method.POST, "https://api.example.com" + path);
        request.setEntity(new StringRepresentation("{}", MediaType.APPLICATION_JSON));
        return request;
    }

    private int send(Request request) {
        ConsumedAuthentication.apply(spec, tokens, null, request,
                request.getResourceRef().toString(), Map.of());
        return OAuth2Retry.handle(api, request, new Response(request), tokens).getStatus()
                .getCode();
    }

    @Test
    void openCallsShouldCarryNoTokenAndRequestNone() {
        assertEquals(200, send(request("/open")));
        assertEquals(200, send(request("/open")));
        assertEquals(java.util.Arrays.asList(null, null), api.tokens);
        assertTrue(tokenRequests.isEmpty());
    }

    @Test
    void theFirst401ShouldGetATokenAndKeepItForTheNextCalls() {
        assertEquals(200, send(request("/private")));
        assertEquals(200, send(request("/open")));
        assertEquals(java.util.Arrays.asList(null, "tok-1", "tok-1"), api.tokens);
        assertEquals(1, tokenRequests.size());
    }

    @Test
    void aTokenRefusedRightAfterTheChallengeShouldBeRenewedOnce() {
        api.accepted = "tok-2";
        assertEquals(200, send(request("/private")));
        assertEquals(java.util.Arrays.asList(null, "tok-1", "tok-2"), api.tokens);

        api.accepted = "none";
        assertEquals(401, send(request("/private")));
        assertEquals(4, api.tokens.size(), "No loop: the token was renewed a moment ago");
    }

    @Test
    void aStreamedBodyShouldNotBeSentAgainButTheNextCallShouldCarryAToken() {
        Request streamed = request("/private");
        streamed.setEntity(new InputRepresentation(new ByteArrayInputStream(new byte[] {1}),
                MediaType.APPLICATION_OCTET_STREAM));
        assertEquals(401, send(streamed));
        assertEquals(1, api.tokens.size());
        assertTrue(tokenRequests.isEmpty());

        assertEquals(200, send(request("/private")));
        assertEquals("tok-1", api.tokens.get(1));
    }

    @Test
    void aHeaderOfTheCallerShouldNotStandForTheMissingToken() {
        Request request = request("/open");
        OAuth2Retry.attach(request, "from-an-input");
        assertEquals(200, send(request));
        assertNull(api.tokens.getFirst());
    }

    @Test
    void aFailingTokenEndpointShouldFailTheChallengedCall() {
        serverDown = true;
        assertThrows(TokenUnavailableException.class, () -> send(request("/private")));
        assertEquals(1, api.tokens.size());
    }

    @Test
    void concurrentChallengesShouldShareOneTokenRequest() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<Integer>> calls = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                calls.add(pool.submit(() -> send(request("/private"))));
            }
            for (Future<Integer> call : calls) {
                assertEquals(200, call.get(10, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, tokenRequests.size());
    }

    @Test
    void anAdapterThatIsNotLazyShouldSendItsTokenAtOnce() {
        spec.setLazy(false);
        assertFalse(new OAuth2TokenManager("crm", spec, Map.of("SECRET", "s"), null, server)
                .awaitsChallenge());
    }

    @Test
    void lazyShouldBeRefusedOnAnotherAuthenticationType() {
        JacksonException e = assertThrows(JacksonException.class, () -> IkanosMappers
                .lenientYaml().readValue("""
                        namespace: crm
                        type: http
                        baseUri: https://crm.example.com
                        authentication: { type: bearer, token: "{{TOKEN}}", lazy: true }
                        """, HttpClientSpec.class));
        assertTrue(e.getMessage().contains("lazy is for a consumed authentication of type oauth2"),
                e.getMessage());
    }
}
