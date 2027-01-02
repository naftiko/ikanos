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
package io.ikanos.engine.exposes.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * End to end: a REST resource whose {@code authorization.policy} asks a consumed entitlements
 * operation, with the request's inputs and the caller's claims, whether a call may go through
 * (#1068). A refusal is a plain {@code 403}, before the operation's upstream call, and a policy
 * that fails refuses too.
 */
public class RestAuthorizationPolicyIntegrationTest {

    private static RSAKey signingKey;
    private static HttpServer authorizationServer;
    private static String issuer;

    private final List<String> upstreamCalls = new CopyOnWriteArrayList<>();
    /** Once set, the entitlements service refuses everyone, as when a grant is withdrawn. */
    private final AtomicBoolean revoked = new AtomicBoolean();
    private final HttpClient client =
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private HttpServer upstream;
    /** A policy server that accepts connections and never answers. */
    private ServerSocket stalled;
    private final List<java.net.Socket> stalledConnections = new CopyOnWriteArrayList<>();
    private ServerAdapter adapter;
    private int port;

    @BeforeAll
    public static void startAuthorizationServer() throws Exception {
        signingKey = new RSAKeyGenerator(2048).keyID("rest-policy").generate();
        String jwks = new JWKSet(signingKey.toPublicJWK()).toString();
        authorizationServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        issuer = "http://127.0.0.1:" + authorizationServer.getAddress().getPort();
        authorizationServer.createContext("/.well-known/oauth-authorization-server",
                exchange -> respond(exchange, 200, "{\"issuer\":\"" + issuer
                        + "\",\"jwks_uri\":\"" + issuer + "/jwks\"}"));
        authorizationServer.createContext("/jwks", exchange -> respond(exchange, 200, jwks));
        authorizationServer.start();
    }

    @AfterAll
    public static void stopAuthorizationServer() {
        authorizationServer.stop(0);
    }

    @BeforeEach
    public void startCapability() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/decide", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            upstreamCalls.add("decide " + query);
            if (query.contains("record=boom")) {
                respond(exchange, 500, "{\"error\":\"down\"}");
            } else if (query.contains("record=text")) {
                respond(exchange, 200, "allowed");
            } else {
                // alice may use record 42 and report.pdf, nothing else
                boolean allowed = !revoked.get() && query.contains("user=alice")
                        && (query.contains("record=42") || query.contains("record=report.pdf"));
                respond(exchange, 200, "{\"allowed\":" + allowed + ",\"reason\":\"secret-rule\"}");
            }
        });
        upstream.createContext("/", exchange -> {
            upstreamCalls.add(
                    exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            respond(exchange, 200, "{\"ok\":true}");
        });
        upstream.start();
        stalled = new ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress());
        Thread.ofPlatform().daemon().start(() -> {
            while (!stalled.isClosed()) {
                try {
                    stalledConnections.add(stalled.accept());
                } catch (java.io.IOException e) {
                    return;
                }
            }
        });

        port = freePort();
        String yaml = """
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "rest"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "records-api"
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "%s"
                        resource: "http://127.0.0.1:%d/api"
                        scopes: ["records.read", "records.admin"]
                      resources:
                        records:
                          path: "/records/{{id}}"
                          inputParameters:
                            - name: "id"
                              in: "path"
                              type: "string"
                          authorization:
                            scopes: ["records.read"]
                            policy:
                              call: "entitlements.can-use"
                              with:
                                user: "{{auth.claims.sub}}"
                                record: "{{id}}"
                              allow: "$.allowed == true"
                          operations:
                            get-record:
                              method: "GET"
                              call: "up.get-record"
                            delete-record:
                              method: "DELETE"
                              authorization:
                                scopes: ["records.admin"]
                              call: "up.delete-record"
                        files:
                          path: "/files/{{path}}"
                          authorization:
                            policy:
                              call: "entitlements.can-use"
                              with:
                                user: "{{auth.claims.sub}}"
                                record: "{{path}}"
                              allow: "$.allowed == true"
                          forward:
                            targetNamespace: "up"
                        docs:
                          path: "/docs/{doc}"
                          authorization:
                            policy:
                              call: "entitlements.can-use"
                              with:
                                user: "{{auth.claims.sub}}"
                                record: "{{doc}}"
                              allow: "$.allowed == true"
                          forward:
                            targetNamespace: "up"
                        approvals:
                          path: "/approvals"
                          operations:
                            approve:
                              method: "POST"
                              authorization:
                                scopes: ["records.read"]
                                policy:
                                  call: "entitlements.can-use"
                                  with:
                                    user: "{{auth.claims.sub}}"
                                    record: "42"
                                  allow: "$.allowed == true"
                              ref: "review.confirm"
                        reviews:
                          path: "/reviews/{{id}}"
                          inputParameters:
                            - name: "id"
                              in: "path"
                              type: "string"
                          operations:
                            approve:
                              method: "POST"
                              authorization:
                                scopes: ["records.read"]
                                policy:
                                  call: "entitlements.can-use"
                                  with:
                                    user: "{{auth.claims.sub}}"
                                    record: "{{id}}"
                                  allow: "$.allowed == true"
                              with:
                                id: "rec-{{id}}"
                              ref: "review.confirm"
                        lookup:
                          path: "/lookup"
                          operations:
                            find:
                              method: "GET"
                              inputParameters:
                                - name: "record"
                                  in: "query"
                                  type: "string"
                                  required: false
                              authorization:
                                scopes: ["records.read"]
                                policy:
                                  call: "entitlements.can-use"
                                  with:
                                    user: "{{auth.claims.sub}}"
                                    record: "{{record}}"
                                  allow: "$.allowed == true"
                              call: "up.get-record"
                              with:
                                id: "{{record}}"
                        lookup-forms:
                          path: "/lookup-forms"
                          operations:
                            find-unescaped:
                              method: "GET"
                              inputParameters:
                                - name: "record"
                                  in: "query"
                                  type: "string"
                                  required: false
                              authorization:
                                scopes: ["records.read"]
                                policy:
                                  call: "entitlements.can-use"
                                  with:
                                    user: "{{auth.claims.sub}}"
                                    record: "{{&record}}"
                                  allow: "$.allowed == true"
                              call: "up.get-record"
                              with:
                                id: "{{record}}"
                            find-namespaced:
                              method: "POST"
                              inputParameters:
                                - name: "record"
                                  in: "query"
                                  type: "string"
                                  required: false
                              authorization:
                                scopes: ["records.read"]
                                policy:
                                  call: "entitlements.can-use"
                                  with:
                                    user: "{{auth.claims.sub}}"
                                    record: "records-api.record"
                                  allow: "$.allowed == true"
                              call: "up.get-record"
                              with:
                                id: "{{record}}"
                        slow:
                          path: "/slow/{{id}}"
                          inputParameters:
                            - name: "id"
                              in: "path"
                              type: "string"
                          authorization:
                            scopes: ["records.read"]
                            policy:
                              call: "stalled.can-use"
                              with:
                                record: "{{id}}"
                              allow: "$.allowed == true"
                              timeoutMs: 500
                          operations:
                            get-slow:
                              method: "GET"
                              call: "up.get-record"
                  aggregates:
                    - namespace: "review"
                      flows:
                        confirm:
                          description: "Ask the caller to confirm."
                          steps:
                            - name: "confirm"
                              type: "elicit"
                              message: "Confirm?"
                              fields:
                                confirmed:
                                  type: "boolean"
                                  description: "Whether it is confirmed"
                          mappings:
                            - target: "confirmed"
                              value: "$.confirm.confirmed"
                          outputParameters:
                            confirmed:
                              type: "boolean"
                  consumes:
                    - type: "http"
                      namespace: "up"
                      baseUri: "http://127.0.0.1:%d"
                      resources:
                        record:
                          path: "/records/{{id}}"
                          operations:
                            get-record:
                              method: "GET"
                            delete-record:
                              method: "DELETE"
                    - type: "http"
                      namespace: "entitlements"
                      baseUri: "http://127.0.0.1:%d"
                      resources:
                        decision:
                          path: "/decide"
                          queryParameters: [user, record]
                          operations:
                            can-use:
                              method: "GET"
                    - type: "http"
                      namespace: "stalled"
                      baseUri: "http://127.0.0.1:%d"
                      resources:
                        decision:
                          path: "/decide"
                          queryParameters: [record]
                          operations:
                            can-use:
                              method: "GET"
                """.formatted(VersionHelper.getSchemaVersion(), port, issuer, port,
                upstream.getAddress().getPort(), upstream.getAddress().getPort(),
                stalled.getLocalPort());
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);
        adapter = new Capability(spec).getServerAdapters().get(0);
        adapter.start();
    }

    @AfterEach
    public void stopCapability() throws Exception {
        if (adapter != null) {
            adapter.stop();
        }
        upstream.stop(0);
        stalled.close();
        for (java.net.Socket connection : stalledConnections) {
            connection.close();
        }
    }

    @Test
    public void operationShouldRunWhenThePolicyAllowsTheCallerAndTheRecord() throws Exception {
        HttpResponse<String> response = send("GET", "/records/42", reader("alice"));

        assertEquals(200, response.statusCode(), response.body());
        assertEquals(List.of("decide user=alice&record=42", "GET /records/42"), upstreamCalls);
    }

    @Test
    public void operationShouldBeRefusedWithAPlain403WhenThePolicyDenies() throws Exception {
        HttpResponse<String> response = send("GET", "/records/43", reader("alice"));

        assertEquals(403, response.statusCode(), response.body());
        assertEquals("Forbidden", response.body());
        assertFalse(response.headers().firstValue("WWW-Authenticate").isPresent(),
                "A policy refusal is no insufficient_scope challenge");
        assertEquals(List.of("decide user=alice&record=43"), upstreamCalls,
                "A refused call must not reach the operation's upstream");
    }

    @Test
    public void refusalShouldNeverEchoThePolicyAnswer() throws Exception {
        HttpResponse<String> response = send("GET", "/records/42", reader("bob"));

        assertEquals(403, response.statusCode(), response.body());
        assertFalse(response.body().contains("secret-rule"), response.body());
    }

    @Test
    public void operationShouldBeRefusedWithAReferenceWhenThePolicyCallFails() throws Exception {
        HttpResponse<String> response = send("GET", "/records/boom", reader("alice"));

        assertEquals(403, response.statusCode(), response.body());
        assertTrue(response.body().startsWith("Forbidden (reference: "), response.body());
        assertFalse(response.body().contains("down"), response.body());
        assertEquals(List.of("decide user=alice&record=boom"), upstreamCalls);
    }

    @Test
    public void operationShouldBeRefusedWhenThePolicyAnswerIsNotJson() throws Exception {
        HttpResponse<String> response = send("GET", "/records/text", reader("alice"));

        assertEquals(403, response.statusCode(), response.body());
        assertEquals(List.of("decide user=alice&record=text"), upstreamCalls);
    }

    @Test
    public void operationShouldBeRefusedWhenTheTokenLacksAClaimThePolicyReads()
            throws Exception {
        HttpResponse<String> response = send("GET", "/records/42",
                token(new JWTClaimsSet.Builder().claim("scope", "records.read")));

        assertEquals(403, response.statusCode(), response.body());
        assertTrue(upstreamCalls.isEmpty(), upstreamCalls.toString());
    }

    @Test
    public void policyShouldNotBeAskedWhenTheTokenLacksTheScopes() throws Exception {
        HttpResponse<String> response = send("GET", "/records/42",
                token(new JWTClaimsSet.Builder().subject("alice").claim("scope", "other")));

        assertEquals(403, response.statusCode(), response.body());
        String challenge = response.headers().firstValue("WWW-Authenticate").orElse("");
        assertTrue(challenge.contains("insufficient_scope"), challenge);
        assertTrue(upstreamCalls.isEmpty(), "Scopes are checked before the policy is asked");
    }

    @Test
    public void operationAuthorizationWithoutPolicyShouldReplaceTheResourcePolicy()
            throws Exception {
        HttpResponse<String> response = send("DELETE", "/records/43",
                token(new JWTClaimsSet.Builder().subject("bob").claim("scope", "records.admin")));

        assertEquals(200, response.statusCode(), response.body());
        assertEquals(List.of("DELETE /records/43"), upstreamCalls);
    }

    @Test
    public void forwardedCallShouldBeAskedWithThePathVariable() throws Exception {
        HttpResponse<String> allowed = send("GET", "/files/report.pdf", reader("alice"));
        assertEquals(200, allowed.statusCode(), allowed.body());
        assertEquals(List.of("decide user=alice&record=report.pdf", "GET /report.pdf"),
                upstreamCalls);
    }

    @Test
    public void forwardedCallShouldBeRefusedWhenThePolicyDenies() throws Exception {
        HttpResponse<String> refused = send("GET", "/files/payroll.pdf", reader("alice"));

        assertEquals(403, refused.statusCode(), refused.body());
        assertEquals(List.of("decide user=alice&record=payroll.pdf"), upstreamCalls);
    }

    @Test
    public void forwardedCallShouldBeAskedWithAVariableInTheUriTemplateForm() throws Exception {
        HttpResponse<String> response = send("GET", "/docs/report.pdf", reader("alice"));

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("decide user=alice&record=report.pdf", upstreamCalls.get(0));
    }

    @Test
    public void forwardedCallWithAnEncodedSeparatorShouldBeRefusedBeforeThePolicy()
            throws Exception {
        HttpResponse<String> refused = send("GET", "/files/report.pdf%2F..%2Fpayroll.pdf",
                reader("alice"));

        assertEquals(400, refused.statusCode(), refused.body());
        assertEquals(List.of(), upstreamCalls);
    }

    @Test
    public void answerToAnInputRequestShouldBeRefusedWhenThePolicyNoLongerAllows()
            throws Exception {
        HttpResponse<String> asked = send("POST", "/approvals", reader("alice"));
        assertEquals(202, asked.statusCode(), asked.body());
        String handle = URI.create(asked.headers().firstValue("Location").orElseThrow())
                .getPath();
        revoked.set(true);

        HttpResponse<String> refused = send("POST", handle, reader("alice"),
                "{\"inputResponses\":{\"steps/confirm\":{\"action\":\"accept\","
                        + "\"content\":{\"confirmed\":true}}}}");

        assertEquals(403, refused.statusCode(), refused.body());
        assertEquals(List.of("decide user=alice&record=42", "decide user=alice&record=42"),
                upstreamCalls);
    }

    /** A policy server that never answers refuses the call once the policy's timeout passes. */
    @Test
    public void operationShouldBeRefusedInBoundedTimeWhenThePolicyNeverAnswers()
            throws Exception {
        long start = System.nanoTime();
        HttpResponse<String> response = send("GET", "/slow/42", reader("alice"));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertEquals(403, response.statusCode(), response.body());
        assertTrue(response.body().startsWith("Forbidden (reference: "), response.body());
        assertTrue(elapsedMs < 10_000, "refused after " + elapsedMs + " ms");
        // The accept thread may record the connection after the refusal on a loaded machine
        for (int i = 0; i < 100 && stalledConnections.isEmpty(); i++) {
            Thread.sleep(100);
        }
        assertFalse(stalledConnections.isEmpty(), "the policy server was called");
        assertEquals(List.of(), upstreamCalls, "a call without a decision must not run");
    }

    /**
     * The policy reads the caller's inputs, never the operation's {@code with}, on the first
     * request and on every answer round alike: here the {@code with} rewrites the input the
     * policy reads, so an answer round asked with the rewritten value would be refused.
     */
    @Test
    public void answerRoundShouldAskThePolicyWithTheCallersInputsBeforeTheOperationsWith()
            throws Exception {
        HttpResponse<String> asked = send("POST", "/reviews/42", reader("alice"));
        assertEquals(202, asked.statusCode(), asked.body());
        String handle = URI.create(asked.headers().firstValue("Location").orElseThrow())
                .getPath();

        HttpResponse<String> answered = send("POST", handle, reader("alice"),
                "{\"inputResponses\":{\"steps/confirm\":{\"action\":\"accept\","
                        + "\"content\":{\"confirmed\":true}}}}");

        assertEquals(200, answered.statusCode(), answered.body());
        assertEquals(List.of("decide user=alice&record=42", "decide user=alice&record=42"),
                upstreamCalls);
    }

    /** A {@code with} value whose input the request leaves out refuses the call (fail closed). */
    @Test
    public void operationShouldBeRefusedWhenThePolicyReadsAnInputTheRequestLeavesOut()
            throws Exception {
        HttpResponse<String> refused = send("GET", "/lookup", reader("alice"));

        assertEquals(403, refused.statusCode(), refused.body());
        assertTrue(refused.body().startsWith("Forbidden (reference: "), refused.body());
        assertEquals(List.of(), upstreamCalls, "the policy must not be asked without its input");

        HttpResponse<String> allowed = send("GET", "/lookup?record=42", reader("alice"));
        assertEquals(200, allowed.statusCode(), allowed.body());
    }

    /** The unescaped and namespace.param forms of an absent input refuse the call too. */
    @Test
    public void operationShouldBeRefusedWhenAnyFormOfAWithValueReadsAnAbsentInput()
            throws Exception {
        for (String method : List.of("GET", "POST")) {
            HttpResponse<String> refused = send(method, "/lookup-forms", reader("alice"));

            assertEquals(403, refused.statusCode(), method + " " + refused.body());
            assertTrue(refused.body().startsWith("Forbidden (reference: "), refused.body());
        }
        assertEquals(List.of(), upstreamCalls, "the policy must not be asked without its input");

        HttpResponse<String> allowed = send("GET", "/lookup-forms?record=42", reader("alice"));
        assertEquals(200, allowed.statusCode(), allowed.body());
        assertEquals("decide user=alice&record=42", upstreamCalls.get(0));
    }

    private String reader(String subject) throws Exception {
        return token(new JWTClaimsSet.Builder().subject(subject).claim("scope", "records.read"));
    }

    private String token(JWTClaimsSet.Builder claims) throws Exception {
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.getKeyID()).build(),
                claims.issuer(issuer)
                        .audience("http://127.0.0.1:" + port + "/api")
                        .expirationTime(new Date(System.currentTimeMillis() + 300_000))
                        .build());
        jwt.sign(new RSASSASigner(signingKey));
        return jwt.serialize();
    }

    private HttpResponse<String> send(String method, String path, String token) throws Exception {
        return send(method, path, token, null);
    }

    private HttpResponse<String> send(String method, String path, String token, String json)
            throws Exception {
        HttpRequest.Builder request = HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + token);
        if (json == null) {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(json));
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void respond(HttpExchange exchange, int status, String text)
            throws java.io.IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type",
                text.startsWith("{") ? "application/json" : "text/plain");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
