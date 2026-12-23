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
package io.ikanos.toolsearch.lucene;

import static io.ikanos.toolsearch.lucene.McpTestServer.JSON;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.ProtocolDispatcher;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Code mode over the real HTTP endpoint, with OAuth 2.1 tokens: the authorization interceptor
 * checks {@code codeMode.authorization} before a meta-tool runs, {@code tools/list} lists only
 * the meta-tools, and a request cannot select deferred tool search on a code mode endpoint.
 *
 * <p>The adapter requires a credential on every request; its meta-tools require the
 * {@code code:run} scope.</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class McpCodeModeHttpIntegrationTest {

    private static final List<String> META_TOOLS = List.of("search-tools", "get-schema",
            "run-flow");
    private static final String FLOW = "steps:\n  - {name: p, type: call, what: ping}\n"
            + "mappings:\n  - {target: answer, value: $.p}\n";

    private RSAKey signingKey;
    private Server authorizationServer;
    private int authorizationServerPort;
    private McpServerAdapter adapter;
    private String baseUrl;

    @BeforeAll
    void start() throws Exception {
        signingKey = new RSAKeyGenerator(2048).keyID("code-mode-key").generate();
        String jwks = new JWKSet(signingKey.toPublicJWK()).toString();
        authorizationServerPort = freePort();
        String issuer = "http://127.0.0.1:" + authorizationServerPort;
        ObjectNode metadata = JSON.createObjectNode();
        metadata.put("issuer", issuer);
        metadata.put("jwks_uri", issuer + "/jwks");
        metadata.put("authorization_endpoint", issuer + "/authorize");
        metadata.put("token_endpoint", issuer + "/token");
        String metadataJson = JSON.writeValueAsString(metadata);
        authorizationServer = new Server(Protocol.HTTP, "127.0.0.1", authorizationServerPort);
        authorizationServer.setNext(new Restlet() {

            @Override
            public void handle(Request request, Response response) {
                String path = request.getResourceRef().getPath();
                if ("/.well-known/oauth-authorization-server".equals(path)) {
                    response.setEntity(metadataJson, MediaType.APPLICATION_JSON);
                } else if ("/jwks".equals(path)) {
                    response.setEntity(jwks, MediaType.APPLICATION_JSON);
                } else {
                    response.setStatus(Status.CLIENT_ERROR_NOT_FOUND);
                }
            }
        });
        authorizationServer.start();

        int port = freePort();
        baseUrl = "http://127.0.0.1:" + port + "/";
        String yaml = """
                ikanos: "%s"
                info:
                  title: "Code mode over HTTP"
                  description: "Code mode meta-tools behind OAuth 2.1"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "fleet"
                      description: "Fleet tools behind OAuth 2.1"
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "%s"
                        resource: "http://127.0.0.1:%d/mcp"
                        scopes: ["code:run", "fleet:read"]
                      codeMode:
                        mode: code
                        authorization:
                          scopes: ["code:run"]
                      tools:
                        - name: "ping"
                          description: "Answers pong"
                          hints:
                            readOnly: true
                          codeMode: { dataFlow: none }
                          outputParameters:
                            - type: "string"
                              value: "pong"
                    - type: control
                      port: 0
                      authentication:
                        type: bearer
                        token: "control-token"
                      management:
                        codeMode:
                          enabled: true
                  consumes: []
                """.formatted(VersionHelper.getSchemaVersion(), port, issuer, port);
        adapter = McpTestServer.adapterOf(new Capability(
                IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class)));
        adapter.start();
    }

    @AfterAll
    void stop() throws Exception {
        if (adapter != null) {
            adapter.stop();
        }
        if (authorizationServer != null) {
            authorizationServer.stop();
        }
    }

    @Test
    void runFlowShouldBeRefusedWithoutACredential() throws Exception {
        HttpResponse<String> response = send(null, "tools/call", "run-flow", runFlow(), null);

        assertEquals(401, response.statusCode(), response.body());
    }

    @Test
    void runFlowShouldBeRefusedForATokenWithoutTheCodeModeScope() throws Exception {
        String token = token(new JWTClaimsSet.Builder().subject("bob")
                .claim("scope", "fleet:read"));

        HttpResponse<String> response = send(null, "tools/call", "run-flow", runFlow(), token);

        assertEquals(403, response.statusCode(), response.body());
        String challenge = response.headers().firstValue("WWW-Authenticate").orElse("");
        assertTrue(challenge.contains("error=\"insufficient_scope\""), challenge);
        assertTrue(challenge.contains("code:run"), challenge);
    }

    @Test
    void runFlowShouldRunForATokenWithTheCodeModeScope() throws Exception {
        String token = token(new JWTClaimsSet.Builder().subject("alice")
                .claim("scope", "code:run"));

        HttpResponse<String> response = send(null, "tools/call", "run-flow", runFlow(), token);

        assertEquals(200, response.statusCode(), response.body());
        JsonNode result = JSON.readTree(response.body()).path("result");
        assertFalse(result.path("isError").asBoolean(), result.toString());
        assertTrue(result.toString().contains("pong"), result.toString());
    }

    @Test
    void toolsListShouldListOnlyTheMetaTools() throws Exception {
        String token = token(new JWTClaimsSet.Builder().subject("alice")
                .claim("scope", "code:run"));

        assertEquals(META_TOOLS, listedNames(null, token));
    }

    @Test
    void toolsListShouldIgnoreARequestForDeferredToolSearch() throws Exception {
        // A code mode endpoint never lets a request select deferred mode: it keeps listing
        // its own meta-tools, not those of deferred tool search
        String token = token(new JWTClaimsSet.Builder().subject("alice")
                .claim("scope", "code:run"));

        assertEquals(META_TOOLS, listedNames("toolSearch=deferred", token));
    }

    private static ObjectNode runFlow() {
        ObjectNode params = JSON.createObjectNode();
        params.put("name", "run-flow");
        ObjectNode arguments = params.putObject("arguments");
        arguments.put("flow", FLOW);
        arguments.putObject("inputs");
        return params;
    }

    private List<String> listedNames(String query, String token) throws Exception {
        HttpResponse<String> response = send(query, "tools/list", null, JSON.createObjectNode(),
                token);
        assertEquals(200, response.statusCode(), response.body());
        List<String> names = new ArrayList<>();
        JSON.readTree(response.body()).path("result").path("tools")
                .forEach(tool -> names.add(tool.path("name").asString()));
        return names;
    }

    private HttpResponse<String> send(String query, String method, String name,
            ObjectNode params, String token) throws Exception {
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion", ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities");
        ObjectNode body = JSON.createObjectNode();
        body.put("jsonrpc", "2.0");
        body.put("id", 1);
        body.put("method", method);
        body.set("params", params);
        HttpRequest.Builder request = HttpRequest.newBuilder(
                URI.create(query == null ? baseUrl : baseUrl + "?" + query))
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .header("Mcp-Method", method);
        if (name != null) {
            request.header("Mcp-Name", name);
        }
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private String token(JWTClaimsSet.Builder claims) throws Exception {
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.getKeyID()).build(),
                claims.issuer("http://127.0.0.1:" + authorizationServerPort)
                        .audience(baseUrl + "mcp")
                        .expirationTime(new Date(System.currentTimeMillis() + 300_000))
                        .build());
        jwt.sign(new RSASSASigner(signingKey));
        return jwt.serialize();
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
