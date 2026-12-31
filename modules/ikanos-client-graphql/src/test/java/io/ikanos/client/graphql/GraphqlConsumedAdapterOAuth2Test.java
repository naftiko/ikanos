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
package io.ikanos.client.graphql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.oauth2.ExchangeEndpoint;
import io.ikanos.engine.consumes.oauth2.LiveCallers;
import io.ikanos.engine.consumes.oauth2.TokenEndpoint;
import io.ikanos.engine.consumes.oauth2.TokenUnavailableException;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.graphql.GraphqlClientSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * A GraphQL adapter with {@code oauth2} (#1295), against an endpoint that accepts one bearer
 * token and refuses the others as it is told: a {@code 200} whose errors carry
 * {@code UNAUTHENTICATED}, as Apollo does, or a {@code 401}.
 */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class GraphqlConsumedAdapterOAuth2Test {

    private static Component upstream;
    private static int port;

    /** The only token the endpoint accepts, or {@code null} to accept any and echo it. */
    private static final AtomicReference<String> required = new AtomicReference<>();

    /** How the endpoint refuses another token: "200", "partial" or "401". */
    private static final AtomicReference<String> refusal = new AtomicReference<>("200");

    /** The Authorization header of each request received. */
    private static final List<String> received = new CopyOnWriteArrayList<>();

    private TokenEndpoint tokens;
    private GraphqlConsumedAdapter adapter;

    @BeforeAll
    static void startUpstream() throws Exception {
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, 0);
        upstream.getDefaultHost().attach("/graphql", new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                String authorization = request.getHeaders().getFirstValue("Authorization", true);
                received.add(String.valueOf(authorization));
                String unauthenticated = "{\"message\":\"Invalid token\","
                        + "\"extensions\":{\"code\":\"UNAUTHENTICATED\"}}";
                if (required.get() == null) {
                    // Any token does: the answer says which one came
                    response.setEntity("{\"data\":{\"issue\":{\"title\":\"" + authorization
                            + "\"}}}", MediaType.APPLICATION_JSON);
                } else if (("Bearer " + required.get()).equals(authorization)) {
                    response.setEntity("{\"data\":{\"issue\":{\"title\":\"Bug 1\"}}}",
                            MediaType.APPLICATION_JSON);
                } else if ("401".equals(refusal.get())) {
                    response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
                } else if ("field".equals(refusal.get())) {
                    // A field error: the resolver may have run before it was refused
                    response.setEntity("{\"data\":{\"issue\":null},\"errors\":[{\"message\":"
                            + "\"Invalid token\",\"path\":[\"issue\"],\"extensions\":"
                            + "{\"code\":\"UNAUTHENTICATED\"}}]}", MediaType.APPLICATION_JSON);
                } else if ("absent".equals(refusal.get())) {
                    response.setEntity("{\"errors\":[" + unauthenticated + "]}",
                            MediaType.APPLICATION_JSON);
                } else if ("partial".equals(refusal.get())) {
                    response.setEntity("{\"data\":{\"issue\":{\"title\":\"Bug 1\"}},"
                            + "\"errors\":[" + unauthenticated + "]}",
                            MediaType.APPLICATION_JSON);
                } else {
                    response.setEntity("{\"data\":null,\"errors\":[" + unauthenticated + "]}",
                            MediaType.APPLICATION_JSON);
                }
            }
        });
        upstream.start();
        port = upstream.getServers().get(0).getActualPort();
    }

    @AfterAll
    static void stopUpstream() throws Exception {
        upstream.stop();
    }

    @BeforeEach
    void startTokenEndpoint() throws Exception {
        tokens = new TokenEndpoint();
        received.clear();
        refusal.set("200");
        required.set("not set by this test");
    }

    @AfterEach
    void stop() throws Exception {
        if (adapter != null) {
            adapter.stop();
        }
        tokens.close();
    }

    private GraphqlConsumedAdapter started(String partialData) throws Exception {
        return started("grant: clientCredentials", tokens.uri(), partialData);
    }

    private GraphqlConsumedAdapter started(String identity, String tokenEndpoint,
            String partialData) throws Exception {
        String yaml = """
                type: graphql
                namespace: tracker
                endpoint: "http://localhost:%d/graphql"
                authentication:
                  type: oauth2
                  %s
                  tokenEndpoint: "%s"
                  clientId: tracker-client
                  clientSecret: test-secret
                operations:
                  get-issue:
                    description: One issue.
                    document: "query ($id: String!) { issue(id: $id) { title } }"
                    %s
                    inputParameters:
                      id: { type: string, required: true, description: Issue id. }
                """.formatted(port, identity, tokenEndpoint, partialData);
        GraphqlClientSpec spec =
                (GraphqlClientSpec) IkanosMappers.yaml().readValue(yaml, ClientSpec.class);
        adapter = new GraphqlConsumedAdapter(null, spec, Map.of());
        adapter.start();
        return adapter;
    }

    private static ConsumedResult call(GraphqlConsumedAdapter adapter) throws Exception {
        return adapter.prepare("get-issue", new HashMap<>(Map.of("id", "1"))).invoke();
    }

    @Test
    void callShouldSendTheTokenThroughConsumedAuthentication() throws Exception {
        required.set("tok-1");

        ConsumedResult result = call(started(""));

        assertEquals(200, result.status(), String.valueOf(result.reason()));
        assertEquals("Bug 1", result.document().get("issue").get("title").asString());
        assertEquals(List.of("Bearer tok-1"), received);
    }

    @Test
    void unauthenticatedIn200ShouldRenewTheTokenAndSendTheDocumentOnceMore() throws Exception {
        required.set("tok-2");

        ConsumedResult result = call(started(""));

        assertEquals(200, result.status(), String.valueOf(result.reason()));
        assertEquals(List.of("Bearer tok-1", "Bearer tok-2"), received);
        assertEquals(2, tokens.requests.get());
    }

    @Test
    void secondUnauthenticatedShouldFailWith401AfterOneRetry() throws Exception {
        required.set("never-issued");

        ConsumedResult result = call(started(""));

        assertEquals(401, result.status(), String.valueOf(result.reason()));
        assertEquals(2, received.size(), "one call, then one retry: " + received);
    }

    @Test
    void a401ShouldRenewTheTokenAndSendTheDocumentOnceMore() throws Exception {
        required.set("tok-2");
        refusal.set("401");

        ConsumedResult result = call(started(""));

        assertEquals(200, result.status(), String.valueOf(result.reason()));
        assertEquals(List.of("Bearer tok-1", "Bearer tok-2"), received);
    }

    @Test
    void requestLevelUnauthenticatedWithoutDataShouldBeRetried() throws Exception {
        required.set("tok-2");
        refusal.set("absent");

        ConsumedResult result = call(started(""));

        assertEquals(200, result.status(), String.valueOf(result.reason()));
        assertEquals(List.of("Bearer tok-1", "Bearer tok-2"), received);
    }

    @Test
    void fieldLevelUnauthenticatedShouldNotBeRetriedEvenWhenItNullsEveryField()
            throws Exception {
        required.set("tok-2");
        refusal.set("field");

        ConsumedResult result = call(started(""));

        assertEquals(401, result.status(), String.valueOf(result.reason()));
        assertEquals(List.of("Bearer tok-1"), received, "the resolver may have run");
        assertEquals(1, tokens.requests.get());
    }

    @Test
    void unauthenticatedWithPartialDataShouldNotBeRetried() throws Exception {
        required.set("tok-2");
        refusal.set("partial");

        ConsumedResult result = call(started("partialData: allow"));

        assertEquals(200, result.status(), String.valueOf(result.reason()));
        assertEquals(List.of("Bearer tok-1"), received, "part of the operation ran");
        assertEquals(1, tokens.requests.get());
    }

    @Test
    void tokenEndpointFailureShouldThrowTokenUnavailableWithoutCallingTheEndpoint()
            throws Exception {
        tokens.status.set(503);
        required.set("tok-1");
        GraphqlConsumedAdapter adapter = started("");

        TokenUnavailableException e =
                assertThrows(TokenUnavailableException.class, () -> call(adapter));

        assertEquals("tracker", e.getNamespace());
        assertEquals(List.of(), received);
    }

    @Test
    void isRefusedShouldReadTheCodeOfAnyErrorWithoutData() {
        graphql.ExecutionResult refused = graphql.ExecutionResultImpl.newExecutionResult()
                .addError(graphql.GraphqlErrorBuilder.newError().message("other").build())
                .addError(graphql.GraphqlErrorBuilder.newError().message("no")
                        .extensions(Map.of("code", "UNAUTHENTICATED")).build())
                .build();
        graphql.ExecutionResult forbidden = graphql.ExecutionResultImpl.newExecutionResult()
                .addError(graphql.GraphqlErrorBuilder.newError().message("no")
                        .extensions(Map.of("code", "FORBIDDEN")).build())
                .build();

        assertEquals(true, GraphqlConsumedAdapter.isRefused(refused));
        graphql.ExecutionResult fieldError = graphql.ExecutionResultImpl.newExecutionResult()
                .addError(graphql.GraphqlErrorBuilder.newError().message("no")
                        .path(List.<Object>of("createIssue"))
                        .extensions(Map.of("code", "UNAUTHENTICATED")).build())
                .build();
        java.util.Map<String, Object> nulled = new java.util.HashMap<>();
        nulled.put("createIssue", null);
        graphql.ExecutionResult nulledField = graphql.ExecutionResultImpl.newExecutionResult()
                .data(nulled)
                .addError(graphql.GraphqlErrorBuilder.newError().message("no")
                        .extensions(Map.of("code", "UNAUTHENTICATED")).build())
                .build();
        assertEquals(false, GraphqlConsumedAdapter.isRefused(forbidden),
                "a new token of the same client grants no right");
        assertEquals(false, GraphqlConsumedAdapter.isRefused(fieldError),
                "a field error may come after the resolver ran");
        assertEquals(false, GraphqlConsumedAdapter.isRefused(nulledField),
                "data, even with every field null, means execution started");
    }

    /** The client is shared by the callers, the credential is that of each call (#1631). */
    @Test
    void exchangedTokenShouldBeThatOfTheCallerOfEachCall() throws Exception {
        required.set(null);
        try (ExchangeEndpoint exchange = new ExchangeEndpoint()) {
            GraphqlConsumedAdapter adapter =
                    started("propagation: exchange", exchange.uri(), "");

            LiveCallers.assertEachCallCarriesItsOwnToken(exchange, () -> call(adapter)
                    .document().get("issue").get("title").asString());
        }
    }

    @Test
    void aRefusedExchangedTokenShouldBeExchangedAgainForItsOwnCaller() throws Exception {
        try (ExchangeEndpoint exchange = new ExchangeEndpoint()) {
            GraphqlConsumedAdapter adapter =
                    started("propagation: exchange", exchange.uri(), "");

            LiveCallers.assertARefusedTokenIsRenewedForItsCaller(exchange, required::set,
                    () -> assertEquals(200, call(adapter).status()));

            assertEquals(List.of("Bearer api-1", "Bearer api-2", "Bearer api-3"), received);
        }
    }
}
