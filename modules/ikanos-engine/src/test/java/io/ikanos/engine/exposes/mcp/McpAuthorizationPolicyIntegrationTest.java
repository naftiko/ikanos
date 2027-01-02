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
package io.ikanos.engine.exposes.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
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
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * End to end: an MCP tool whose {@code authorization.policy} asks a consumed entitlements
 * operation, with the tool's arguments and the caller's claims, whether a call may go through
 * (#1068). A refusal is {@code 403} with the JSON-RPC error {@code -32600} "Forbidden", without
 * the {@code insufficient_scope} challenge, before the tool's upstream call.
 */
class McpAuthorizationPolicyIntegrationTest {

    private static RSAKey signingKey;
    private static HttpServer authorizationServer;
    private static String issuer;

    private final List<String> upstreamCalls = new CopyOnWriteArrayList<>();
    private HttpServer upstream;
    private McpServerAdapter adapter;
    private int port;

    @BeforeAll
    static void startAuthorizationServer() throws Exception {
        signingKey = new RSAKeyGenerator(2048).keyID("mcp-policy").generate();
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
    static void stopAuthorizationServer() {
        authorizationServer.stop(0);
    }

    @BeforeEach
    void startUpstream() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/decide", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            upstreamCalls.add("decide " + query);
            if (query.contains("order=boom")) {
                respond(exchange, 503, "{\"error\":\"down\"}");
            } else {
                // alice may see order 42 and run the audit, nothing else
                boolean permit = query.contains("user=alice")
                        && (query.contains("order=42") || query.contains("order=audit"));
                respond(exchange, 200, "{\"decision\":\"" + (permit ? "permit" : "deny")
                        + "\",\"reason\":\"secret-rule\"}");
            }
        });
        upstream.createContext("/orders", exchange -> {
            upstreamCalls.add("GET " + exchange.getRequestURI().getPath());
            respond(exchange, 200, "{\"status\":\"shipped\"}");
        });
        upstream.start();
        port = freePort();
    }

    @AfterEach
    void stopAll() throws Exception {
        if (adapter != null) {
            adapter.stop();
        }
        upstream.stop(0);
    }

    @Test
    void toolShouldRunWhenThePolicyAllowsTheCallerAndTheArguments() throws Exception {
        start(capability(""));

        HttpResponse<String> response = callOrderStatus(token("alice"), "42");

        assertEquals(200, response.statusCode(), response.body());
        JsonNode result = IkanosMappers.json().readTree(response.body()).path("result");
        assertFalse(result.path("isError").asBoolean(), response.body());
        assertTrue(response.body().contains("shipped"), response.body());
        assertEquals(List.of("decide user=alice&order=42", "GET /orders/42"), upstreamCalls);
    }

    @Test
    void toolShouldBeRefusedWith403AndAJsonRpcErrorWhenThePolicyDenies() throws Exception {
        start(capability(""));

        HttpResponse<String> response = callOrderStatus(token("alice"), "43");

        assertEquals(403, response.statusCode(), response.body());
        JsonNode error = IkanosMappers.json().readTree(response.body()).path("error");
        assertEquals(-32600, error.path("code").asInt(), response.body());
        assertEquals("Forbidden", error.path("message").asString(), response.body());
        assertFalse(response.body().contains("secret-rule"), "Never echo the policy's answer");
        String challenge = response.headers().firstValue("WWW-Authenticate").orElse("");
        assertFalse(challenge.contains("insufficient_scope"), challenge);
        assertEquals(List.of("decide user=alice&order=43"), upstreamCalls,
                "A refused call must not reach the tool's upstream");
    }

    @Test
    void toolShouldBeRefusedWithAReferenceWhenThePolicyCallFails() throws Exception {
        start(capability(""));

        HttpResponse<String> response = callOrderStatus(token("alice"), "boom");

        assertEquals(403, response.statusCode(), response.body());
        String message = IkanosMappers.json().readTree(response.body()).path("error")
                .path("message").asString();
        assertTrue(message.startsWith("Forbidden (reference: "), message);
        assertEquals(List.of("decide user=alice&order=boom"), upstreamCalls);
    }

    @Test
    void taskToolShouldBeRefusedBeforeItsTaskIsCreated() throws Exception {
        start(capability("""
                    - type: "control"
                      address: "127.0.0.1"
                      port: 0
                      durability:
                        mode: memory
                """));

        HttpResponse<String> response = send(token("bob"), "audit-fleet",
                "{\"name\":\"audit-fleet\",\"arguments\":{}", true);

        assertEquals(403, response.statusCode(), response.body());
        assertFalse(response.body().contains("taskId"), response.body());
        assertEquals(List.of("decide user=bob&order=audit"), upstreamCalls);
    }

    @Test
    void taskToolShouldAskThePolicyOnceWhenItAllowsTheCall() throws Exception {
        start(capability("""
                    - type: "control"
                      address: "127.0.0.1"
                      port: 0
                      durability:
                        mode: memory
                """));

        HttpResponse<String> response = send(token("alice"), "audit-fleet",
                "{\"name\":\"audit-fleet\",\"arguments\":{}", true);

        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.body().contains("taskId"), response.body());
        // The task finishes on another thread: give it time to ask again, if it would
        Thread.sleep(500);
        assertEquals(List.of("decide user=alice&order=audit"), upstreamCalls);
    }

    @Test
    void capabilityShouldNotLoadWhenThePolicyCallsAnUnknownOperation() {
        String yaml = capability("").replace("entitlements.can-see", "entitlements.can-fly");

        Exception error = assertThrows(Exception.class,
                () -> new Capability(IkanosMappers.lenientYaml().readValue(yaml,
                        IkanosSpec.class)));
        assertTrue(messages(error).contains("can-fly"), messages(error));
    }

    @Test
    void capabilityShouldNotLoadWhenThePolicyRuleDoesNotParse() {
        String yaml = capability("").replace("$.decision == 'permit'", "$.decision");

        Exception error = assertThrows(Exception.class,
                () -> new Capability(IkanosMappers.lenientYaml().readValue(yaml,
                        IkanosSpec.class)));
        assertTrue(messages(error).contains("'allow' does not parse"), messages(error));
    }

    /** A policy that reads an argument the call leaves out refuses it, without being asked. */
    @Test
    void toolShouldBeRefusedWhenThePolicyReadsAnArgumentTheCallLeavesOut() throws Exception {
        start(capability(""));

        HttpResponse<String> response = send(token("alice"), "find-order",
                "{\"name\":\"find-order\",\"arguments\":{}", false);

        assertEquals(403, response.statusCode(), response.body());
        String message = IkanosMappers.json().readTree(response.body()).path("error")
                .path("message").asString();
        assertTrue(message.startsWith("Forbidden (reference: "), message);
        assertEquals(List.of(), upstreamCalls);
    }

    @Test
    void capabilityShouldNotLoadWhenThePolicyReadsAnArgumentTheToolDoesNotDeclare() {
        String tail = "\"\n              allow: \"$.decision == 'permit'\"\n          outputParameters:";
        String yaml = capability("").replace("{{order-id}}" + tail, "{{order}}" + tail);
        assertTrue(yaml.contains("{{order}}"), yaml);

        Exception error = assertThrows(Exception.class,
                () -> new Capability(IkanosMappers.lenientYaml().readValue(yaml,
                        IkanosSpec.class)));
        assertTrue(messages(error).contains("reads '{{order}}'"), messages(error));
    }

    private void start(String yaml) throws Exception {
        adapter = RestletMcpServerIntegrationTest.build(
                IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class));
        adapter.start();
    }

    /** The capability, with {@code extraExposes} appended to its exposes. */
    private String capability(String extraExposes) {
        return """
                ikanos: "%s"
                info:
                  title: "Policy"
                  description: "Authorization policy integration test"
                capability:
                  aggregates:
                    - namespace: "fleet"
                      flows:
                        audit:
                          description: "Audit the fleet."
                          semantics:
                            interaction:
                              mode: task
                          outputParameters:
                            status:
                              type: string
                              value: audited
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "orders-mcp"
                      description: "Orders"
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "%s"
                        resource: "http://127.0.0.1:%d/mcp"
                      tools:
                        order-status:
                          description: "Status of an order"
                          inputParameters:
                            order-id:
                              type: string
                              description: "The order"
                              required: true
                          call: "shop.get-order"
                          authorization:
                            policy:
                              call: "entitlements.can-see"
                              with:
                                user: "{{auth.claims.sub}}"
                                order: "{{order-id}}"
                              allow: "$.decision == 'permit'"
                          outputParameters:
                            - type: "string"
                              mapping: "$.status"
                        find-order:
                          description: "Finds an order"
                          inputParameters:
                            order-id:
                              type: string
                              description: "The order, if known"
                              required: false
                          call: "shop.get-order"
                          authorization:
                            policy:
                              call: "entitlements.can-see"
                              with:
                                user: "{{auth.claims.sub}}"
                                order: "{{order-id}}"
                              allow: "$.decision == 'permit'"
                        audit-fleet:
                          description: "Audit the fleet"
                          ref: "fleet.audit"
                          authorization:
                            policy:
                              call: "entitlements.can-see"
                              with:
                                user: "{{auth.claims.sub}}"
                                order: "audit"
                              allow: "$.decision == 'permit'"
                %s  consumes:
                    - type: "http"
                      namespace: "shop"
                      baseUri: "http://127.0.0.1:%d"
                      resources:
                        order:
                          path: "/orders/{{order-id}}"
                          operations:
                            get-order:
                              method: "GET"
                    - type: "http"
                      namespace: "entitlements"
                      baseUri: "http://127.0.0.1:%d"
                      resources:
                        decision:
                          path: "/decide"
                          queryParameters: [user, order]
                          operations:
                            can-see:
                              method: "GET"
                """.formatted(VersionHelper.getSchemaVersion(), port, issuer, port,
                extraExposes, upstream.getAddress().getPort(), upstream.getAddress().getPort());
    }

    private HttpResponse<String> callOrderStatus(String token, String orderId) throws Exception {
        return send(token, "order-status", "{\"name\":\"order-status\",\"arguments\":"
                + "{\"order-id\":\"" + orderId + "\"}", false);
    }

    /** A {@code tools/call}; {@code params} is left open for the {@code _meta} this adds. */
    private HttpResponse<String> send(String token, String tool, String params, boolean tasks)
            throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":"
                + params + ",\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\","
                + "\"io.modelcontextprotocol/clientCapabilities\":"
                + (tasks ? "{\"extensions\":{\"io.modelcontextprotocol/tasks\":{}}}" : "{}")
                + "}}}";
        try (HttpClient client =
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            return client.send(HttpRequest
                    .newBuilder(URI.create("http://127.0.0.1:" + port + "/"))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                    .header("Mcp-Method", "tools/call")
                    .header("Mcp-Name", tool)
                    .header("Authorization", "Bearer " + token)
                    .build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private String token(String subject) throws Exception {
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.getKeyID()).build(),
                new JWTClaimsSet.Builder().subject(subject).issuer(issuer)
                        .audience("http://127.0.0.1:" + port + "/mcp")
                        .expirationTime(new Date(System.currentTimeMillis() + 300_000))
                        .build());
        jwt.sign(new RSASSASigner(signingKey));
        return jwt.serialize();
    }

    private static String messages(Throwable error) {
        StringBuilder all = new StringBuilder();
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            all.append(cause.getMessage()).append('\n');
        }
        return all.toString();
    }

    private static void respond(HttpExchange exchange, int status, String json)
            throws java.io.IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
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
