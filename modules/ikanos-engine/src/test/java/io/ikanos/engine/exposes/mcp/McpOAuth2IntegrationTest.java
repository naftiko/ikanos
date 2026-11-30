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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Date;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.Server;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.ikanos.Capability;
import io.ikanos.engine.observability.OtelTestFixtures;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.engine.util.McpClientCredentialsExtension;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.VersionHelper;
import io.ikanos.spec.util.IkanosMappers;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;

/**
 * Integration tests for MCP OAuth 2.1 authentication. Starts a mock authorization server
 * (serving AS metadata and JWKS) and an OAuth2-protected MCP server, then exercises the
 * full authentication flow with real HTTP calls.
 */
class McpOAuth2IntegrationTest {

    private static final ObjectMapper YAML_MAPPER = IkanosMappers.lenientYaml();
    private static final ObjectMapper JSON = IkanosMappers.lenientJson();

    private static RSAKey rsaJWK;
    private static int mockAsPort;
    private static Server mockAsServer;
    private static String jwksJson;

    @BeforeAll
    static void startMockAuthorizationServer() throws Exception {
        rsaJWK = new RSAKeyGenerator(2048).keyID("integration-key").generate();
        RSAKey publicKey = rsaJWK.toPublicJWK();
        JWKSet jwkSet = new JWKSet(publicKey);
        jwksJson = jwkSet.toString();

        mockAsPort = findFreePort();

        // Create AS metadata JSON
        ObjectNode asMetadata = JSON.createObjectNode();
        asMetadata.put("issuer", "http://127.0.0.1:" + mockAsPort);
        asMetadata.put("jwks_uri", "http://127.0.0.1:" + mockAsPort + "/jwks");
        asMetadata.put("authorization_endpoint",
                "http://127.0.0.1:" + mockAsPort + "/authorize");
        asMetadata.put("token_endpoint", "http://127.0.0.1:" + mockAsPort + "/token");

        String asMetadataJson = JSON.writeValueAsString(asMetadata);

        // Use plain Restlet chain for the mock AS (no Router/ServerResource needed)
        Restlet handler = new Restlet() {

            @Override
            public void handle(Request request, Response response) {
                String path = request.getResourceRef().getPath();
                if ("/.well-known/oauth-authorization-server".equals(path)) {
                    response.setStatus(Status.SUCCESS_OK);
                    response.setEntity(asMetadataJson, MediaType.APPLICATION_JSON);
                } else if ("/jwks".equals(path)) {
                    response.setStatus(Status.SUCCESS_OK);
                    response.setEntity(jwksJson, MediaType.APPLICATION_JSON);
                } else {
                    response.setStatus(Status.CLIENT_ERROR_NOT_FOUND);
                }
            }
        };

        mockAsServer = new Server(Protocol.HTTP, "127.0.0.1", mockAsPort);
        mockAsServer.setNext(handler);
        mockAsServer.start();
    }

    @AfterAll
    static void stopMockAuthorizationServer() throws Exception {
        if (mockAsServer != null) {
            mockAsServer.stop();
        }
    }

    @Test
    void oauth2ShouldRejectRequestWithoutToken() throws Exception {
        McpServerAdapter adapter = startOAuth2Server();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String baseUrl = baseUrlFor(adapter);

            try {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl))
                                .POST(HttpRequest.BodyPublishers.ofString(discoverBody()))
                                .header("Content-Type", "application/json")
                                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                                .header("Mcp-Method", "server/discover")
                                .build(),
                        HttpResponse.BodyHandlers.ofString());

                assertEquals(401, response.statusCode(),
                        "Request without bearer token should return 401");

                String wwwAuth = response.headers().firstValue("WWW-Authenticate").orElse("");
                assertTrue(wwwAuth.contains("Bearer"), "Should contain Bearer challenge");
                assertTrue(wwwAuth.contains("resource_metadata"),
                        "Should contain resource_metadata URL");
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void oauth2ShouldRejectExpiredToken() throws Exception {
        McpServerAdapter adapter = startOAuth2Server();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String baseUrl = baseUrlFor(adapter);

            try {
                String token = signedJwt(new JWTClaimsSet.Builder()
                        .issuer("http://127.0.0.1:" + mockAsPort)
                        .audience("http://127.0.0.1:" + adapter.getMcpServerSpec().getPort() + "/mcp")
                        .expirationTime(new Date(System.currentTimeMillis() - 60_000))
                        .claim("scope", "tools:read")
                        .build());

                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl))
                                .POST(HttpRequest.BodyPublishers.ofString(discoverBody()))
                                .header("Content-Type", "application/json")
                                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                                .header("Mcp-Method", "server/discover")
                                .header("Authorization", "Bearer " + token)
                                .build(),
                        HttpResponse.BodyHandlers.ofString());

                assertEquals(401, response.statusCode(),
                        "Expired token should return 401");
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void oauth2ShouldAcceptValidToken() throws Exception {
        McpServerAdapter adapter = startOAuth2Server();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String baseUrl = baseUrlFor(adapter);

            try {
                String resourceUri = "http://127.0.0.1:" + adapter.getMcpServerSpec().getPort() + "/mcp";
                String token = signedJwt(new JWTClaimsSet.Builder()
                        .issuer("http://127.0.0.1:" + mockAsPort)
                        .audience(resourceUri)
                        .expirationTime(new Date(System.currentTimeMillis() + 300_000))
                        .claim("scope", "tools:read")
                        .build());

                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl))
                                .POST(HttpRequest.BodyPublishers.ofString(discoverBody()))
                                .header("Content-Type", "application/json")
                                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                                .header("Mcp-Method", "server/discover")
                                .header("Authorization", "Bearer " + token)
                                .build(),
                        HttpResponse.BodyHandlers.ofString());

                assertEquals(200, response.statusCode(),
                        "Valid token should return 200");

                JsonNode body = JSON.readTree(response.body());
                assertNotNull(body.path("result").path("supportedVersions"),
                        "server/discover response should contain supportedVersions");
            } finally {
                adapter.stop();
            }
        }
    }

    /**
     * MCP enterprise-managed authorization (#1153), seen from the MCP server: the server
     * declares nothing of its own. The client is challenged, reads the Protected Resource
     * Metadata, gets a token from the first authorization server it lists by presenting an
     * identity assertion (ID-JAG, jwt-bearer grant), and that token, audience-restricted to the
     * metadata's {@code resource}, is checked like any other.
     */
    @Test
    void oauth2ShouldAcceptAnEnterpriseManagedTokenWhenBoundToTheMetadataResource()
            throws Exception {
        McpServerAdapter adapter = startOAuth2Server();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String issuer = "http://127.0.0.1:" + mockAsPort;
            // 1. A call without a token is challenged, naming the metadata
            HttpResponse<String> challenged = client.send(discoverRequest(adapter).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, challenged.statusCode());
            String challenge = challenged.headers().firstValue("WWW-Authenticate").orElse("");
            java.util.regex.Matcher metadataUrl = java.util.regex.Pattern
                    .compile("resource_metadata=\"([^\"]+)\"").matcher(challenge);
            assertTrue(metadataUrl.find(), challenge);

            // 2. The metadata names the resource and, first, the authorization server
            JsonNode metadata = JSON.readTree(client.send(
                    HttpRequest.newBuilder(URI.create(metadataUrl.group(1))).GET().build(),
                    HttpResponse.BodyHandlers.ofString()).body());
            String resource = metadata.path("resource").asString();
            assertEquals(issuer, metadata.path("authorization_servers").path(0).asString());

            // 3. The token the authorization server issues for an ID-JAG is accepted
            JWTClaimsSet.Builder issued = new JWTClaimsSet.Builder()
                    .issuer(issuer)
                    .subject("employee-4711")
                    .claim("client_id", "https://client.example.com/client.json")
                    .claim("scope", "tools:read")
                    .expirationTime(new Date(System.currentTimeMillis() + 300_000));
            HttpResponse<String> accepted = sendDiscover(adapter,
                    signedJwt(issued.audience(resource).build()));
            assertEquals(200, accepted.statusCode(), accepted.body());

            // 4. The same grant for another MCP server is refused here
            HttpResponse<String> refused = sendDiscover(adapter,
                    signedJwt(issued.audience("https://other-mcp.example.org/mcp").build()));
            assertEquals(401, refused.statusCode());
            assertTrue(refused.headers().firstValue("WWW-Authenticate").orElse("")
                    .contains("Invalid audience"));
        } finally {
            adapter.stop();
        }
    }

    @Test
    void oauth2ShouldServeProtectedResourceMetadata() throws Exception {
        McpServerAdapter adapter = startOAuth2Server();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String baseUrl = "http://127.0.0.1:" + adapter.getMcpServerSpec().getPort();

            try {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(
                                        URI.create(baseUrl + "/.well-known/oauth-protected-resource/mcp"))
                                .GET()
                                .build(),
                        HttpResponse.BodyHandlers.ofString());

                assertEquals(200, response.statusCode(),
                        "Protected Resource Metadata should be served");

                JsonNode metadata = JSON.readTree(response.body());
                assertNotNull(metadata.get("resource"), "Metadata should contain resource");
                assertNotNull(metadata.get("authorization_servers"),
                        "Metadata should contain authorization_servers");
                assertEquals("header",
                        metadata.get("bearer_methods_supported").get(0).asString());
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void oauth2ShouldNotRequireTheAdapterScopesOnEveryCall() throws Exception {
        // #999: authentication.scopes only lists the scopes the adapter recognizes
        McpServerAdapter adapter = startOAuth2ServerWithScopes();
        try {
            HttpResponse<String> response = sendDiscover(adapter,
                    tokenFor(adapter, new JWTClaimsSet.Builder().claim("scope", "tools:read")));

            assertEquals(200, response.statusCode(), response.body());
        } finally {
            adapter.stop();
        }
    }

    @Test
    void toolAuthorizationShouldRefuseCallBeforeUpstreamWithInsufficientScope() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2ServerWithAuthorization(upstream);
            try {
                HttpResponse<String> response = sendOrderStatusCall(adapter, tokenWithClaims(adapter,
                        new JWTClaimsSet.Builder().claim("scope", "tools:read")
                                .claim("roles", List.of("editor"))));

                assertEquals(403, response.statusCode(), response.body());
                String wwwAuth = response.headers().firstValue("WWW-Authenticate").orElse("");
                assertTrue(wwwAuth.contains("error=\"insufficient_scope\""), wwwAuth);
                assertTrue(wwwAuth.contains("resource_metadata="), wwwAuth);
            } finally {
                adapter.stop();
            }
            assertTrue(upstream.requests().isEmpty(), "A refused call must not reach the upstream");
        }
    }

    @Test
    void toolAuthorizationShouldChallengeForTheToolScopesAndTheGrantedScopesStillRequired()
            throws Exception {
        // MCP 2025-11-25, Scope Challenge Handling: the challenge keeps tools:read, which the
        // token holds and the adapter requires, so stepping up for tools:execute does not lose it
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2ServerWithAuthorization(upstream);
            try {
                HttpResponse<String> response = sendOrderStatusCall(adapter, tokenWithClaims(adapter,
                        new JWTClaimsSet.Builder().claim("scope", "tools:read")
                                .claim("roles", List.of("editor"))));

                assertEquals(403, response.statusCode(), response.body());
                String wwwAuth = response.headers().firstValue("WWW-Authenticate").orElse("");
                assertTrue(wwwAuth.contains("scope=\"tools:execute tools:read\""), wwwAuth);
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void adapterAuthorizationShouldChallengeForItsScopesAndTheGrantedScopesStillRequired()
            throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2ServerWithAuthorization(upstream);
            try {
                HttpResponse<String> response = sendDiscover(adapter, tokenWithClaims(adapter,
                        new JWTClaimsSet.Builder().claim("scope", "tools:execute")));

                assertEquals(403, response.statusCode(), response.body());
                String wwwAuth = response.headers().firstValue("WWW-Authenticate").orElse("");
                assertTrue(wwwAuth.contains("scope=\"tools:read tools:execute\""), wwwAuth);
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void toolAuthorizationShouldChallengeWithoutScopesWhenOnlyAClaimIsMissing() throws Exception {
        // The token holds every scope the tool requires: asking for scopes again cannot help
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2ServerWithAuthorization(upstream);
            try {
                HttpResponse<String> response = sendOrderStatusCall(adapter, tokenWithClaims(adapter,
                        new JWTClaimsSet.Builder().claim("scope", "tools:execute")
                                .claim("roles", List.of("viewer"))));

                assertEquals(403, response.statusCode(), response.body());
                String wwwAuth = response.headers().firstValue("WWW-Authenticate").orElse("");
                assertTrue(wwwAuth.contains("error=\"insufficient_scope\""), wwwAuth);
                assertFalse(wwwAuth.contains("scope=\""), wwwAuth);
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void toolAuthorizationShouldRefuseCallWhoseTokenLacksAnAllowedRole() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2ServerWithAuthorization(upstream);
            try {
                HttpResponse<String> response = sendOrderStatusCall(adapter, tokenWithClaims(adapter,
                        new JWTClaimsSet.Builder().claim("scope", "tools:execute")
                                .claim("roles", List.of("viewer"))));

                assertEquals(403, response.statusCode(), response.body());
            } finally {
                adapter.stop();
            }
            assertTrue(upstream.requests().isEmpty(), "A refused call must not reach the upstream");
        }
    }

    @Test
    void toolAuthorizationShouldReplaceTheAdapterAuthorization() throws Exception {
        // The tool requires tools:execute and a role, not the adapter's tools:read
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2ServerWithAuthorization(upstream);
            try {
                HttpResponse<String> response = sendOrderStatusCall(adapter, tokenWithClaims(adapter,
                        new JWTClaimsSet.Builder().claim("scp", List.of("tools:execute"))
                                .claim("roles", List.of("viewer", "editor"))));

                assertEquals(200, response.statusCode(), response.body());
                assertTrue(response.body().contains("shipped"), response.body());
            } finally {
                adapter.stop();
            }
            assertEquals(1, upstream.requests().size());
        }
    }

    @Test
    void toolsListShouldListToolsTheTokenCannotCall() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2ServerWithAuthorization(upstream);
            try (HttpClient client = HttpClient.newHttpClient()) {
                String token = tokenWithClaims(adapter,
                        new JWTClaimsSet.Builder().claim("scope", "tools:read"));
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrlFor(adapter)))
                                .POST(HttpRequest.BodyPublishers.ofString(toolsListBody()))
                                .header("Content-Type", "application/json")
                                .header("MCP-Protocol-Version",
                                        ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                                .header("Mcp-Method", "tools/list")
                                .header("Authorization", "Bearer " + token)
                                .build(),
                        HttpResponse.BodyHandlers.ofString());

                assertEquals(200, response.statusCode(), response.body());
                assertTrue(response.body().contains("order-status"), response.body());
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void adapterAuthorizationShouldRefuseOtherRequestsOfTokenWithoutItsScope() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2ServerWithAuthorization(upstream);
            try {
                HttpResponse<String> response = sendDiscover(adapter, tokenWithClaims(adapter,
                        new JWTClaimsSet.Builder().claim("scope", "tools:execute")));

                assertEquals(403, response.statusCode(), response.body());
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void requiresShouldFailStartupWhenItsScopeIsNotRecognized() {
        String yaml = """
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: 0
                      namespace: "oauth2-test-mcp"
                      description: "OAuth2 protected MCP server"
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "http://127.0.0.1:%d"
                        resource: "http://127.0.0.1/mcp"
                        scopes: ["tools:read"]
                      tools:
                        test-tool:
                          description: "A test tool"
                          authorization:
                            scopes: ["tools:admin"]
                          outputParameters:
                            - type: "string"
                              value: "ok"
                  consumes: []
                """.formatted(VersionHelper.getSchemaVersion(), mockAsPort);

        Exception error = assertThrows(Exception.class,
                () -> new Capability(YAML_MAPPER.readValue(yaml, IkanosSpec.class)));
        assertTrue(messages(error).contains("'tools:admin'"), messages(error));
    }

    // ─── Caller identity passed to consumed APIs (#998) ─────────────────────────

    @Test
    void toolShouldSendTheValidatedSubjectToTheConsumedApi() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2ServerWithCallerIdentity(upstream);
            try {
                HttpResponse<String> response = sendOrderStatusCall(adapter,
                        tokenFor(adapter, new JWTClaimsSet.Builder().subject("alice")),
                        "{\"auth\":{\"claims\":{\"sub\":\"mallory\"}}}");

                assertEquals(200, response.statusCode(), response.body());
                assertTrue(response.body().contains("shipped"), response.body());
            } finally {
                adapter.stop();
            }
            assertEquals(1, upstream.requests().size());
            assertEquals("alice", upstream.requests().get(0).get("X-User-Id"),
                    "#998: the validated subject is sent, never a value from the arguments");
        }
    }

    @Test
    void toolShouldReturnAnErrorWithoutCallingTheUpstreamWhenAClaimIsMissing()
            throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2ServerWithCallerIdentity(upstream);
            try {
                HttpResponse<String> response = sendOrderStatusCall(adapter,
                        tokenFor(adapter, new JWTClaimsSet.Builder().claim("client_id", "app")),
                        "{}");

                assertEquals(200, response.statusCode(), response.body());
                JsonNode result = JSON.readTree(response.body()).path("result");
                assertTrue(result.path("isError").asBoolean(), response.body());
                assertTrue(response.body().contains("auth.claims.sub"), response.body());
            } finally {
                adapter.stop();
            }
            assertTrue(upstream.requests().isEmpty(),
                    "#998: no empty identity may reach the upstream");
        }
    }

    @Test
    void toolStepsAndWithShouldReturnAnErrorResultWhenAClaimIsMissing() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2ServerWithCallerIdentity(upstream);
            try {
                String noSubject = tokenFor(adapter,
                        new JWTClaimsSet.Builder().claim("client_id", "app"));
                for (String tool : new String[] {"order-steps", "order-contact"}) {
                    HttpResponse<String> response = sendToolCall(adapter, noSubject, tool);

                    assertEquals(200, response.statusCode(), tool + ": " + response.body());
                    assertTrue(JSON.readTree(response.body()).path("result").path("isError")
                            .asBoolean(), "#998: an error result, not a protocol error, for "
                                    + tool + ": " + response.body());
                }
            } finally {
                adapter.stop();
            }
            assertTrue(upstream.requests().isEmpty(),
                    "#998: no empty identity may reach the upstream");
        }
    }

    @Test
    void restletServerShouldRefuseCallBeforeUpstreamWithInsufficientScope() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2ServerWithAuthorization(upstream);
            try {
                HttpResponse<String> response = sendOnRestlet(adapter, tokenWithClaims(adapter,
                        new JWTClaimsSet.Builder().claim("scope", "tools:read")
                                .claim("roles", List.of("editor"))), "{}");

                assertEquals(403, response.statusCode(), response.body());
                String wwwAuth = response.headers().firstValue("WWW-Authenticate").orElse("");
                assertTrue(wwwAuth.contains("error=\"insufficient_scope\""), wwwAuth);
                assertTrue(wwwAuth.contains("tools:execute"), wwwAuth);
            } finally {
                adapter.stop();
            }
            assertTrue(upstream.requests().isEmpty(), "A refused call must not reach the upstream");
        }
    }

    @Test
    void restletServerShouldSendTheValidatedSubjectToTheConsumedApi() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2ServerWithCallerIdentity(upstream);
            try {
                HttpResponse<String> response = sendOnRestlet(adapter,
                        tokenFor(adapter, new JWTClaimsSet.Builder().subject("alice")), "{}");

                assertEquals(200, response.statusCode(), response.body());
                assertTrue(response.body().contains("shipped"), response.body());
            } finally {
                adapter.stop();
            }
            assertEquals(1, upstream.requests().size());
            assertEquals("alice", upstream.requests().get(0).get("X-User-Id"));
        }
    }

    @Test
    void restletServerShouldRefuseANotificationOfATokenWithoutTheAdapterScope() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2ServerWithAuthorization(upstream);
            try (HttpClient client = HttpClient.newHttpClient()) {
                String body = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                        + "\"params\":{\"requestId\":7,"
                        + "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                        + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrlFor(adapter)))
                                .POST(HttpRequest.BodyPublishers.ofString(body))
                                .header("Content-Type", "application/json")
                                .header("Accept", "application/json, text/event-stream")
                                .header("MCP-Protocol-Version",
                                        ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                                .header("Mcp-Method", "notifications/cancelled")
                                .header("Authorization", "Bearer " + tokenWithClaims(adapter,
                                        new JWTClaimsSet.Builder().claim("scope", "other")))
                                .build(), HttpResponse.BodyHandlers.ofString());

                // The adapter's tools:read is required on every message
                assertEquals(403, response.statusCode(), response.body());
                assertTrue(response.headers().firstValue("WWW-Authenticate").orElse("")
                        .contains("insufficient_scope"));
            } finally {
                adapter.stop();
            }
        }
    }

    /**
     * A task's tool keeps its {@code authorization} on {@code tasks/get}: the same caller whose
     * token lost the tool's scope cannot read its own task (#999,
     * {@code ProtocolDispatcher.requirementsFor}).
     */
    @Test
    void tasksGetShouldNeedTheToolScope() throws Exception {
        McpServerAdapter adapter = startOAuth2ServerWithATaskTool();
        try {
            HttpResponse<String> started = sendWithTasks(adapter, tokenWithClaims(adapter,
                    new JWTClaimsSet.Builder().subject("alice")
                            .claim("scope", "tools:read tools:execute")), "tools/call",
                    "audit-fleet", "{\"name\":\"audit-fleet\",\"arguments\":{}");
            assertEquals(200, started.statusCode(), started.body());
            String taskId = IkanosMappers.json().readTree(started.body()).path("result")
                    .path("taskId").asString();
            assertFalse(taskId.isEmpty(), started.body());

            HttpResponse<String> read = sendWithTasks(adapter, tokenWithClaims(adapter,
                    new JWTClaimsSet.Builder().subject("alice").claim("scope", "tools:read")),
                    "tasks/get", taskId, "{\"taskId\":\"" + taskId + "\"");

            assertEquals(403, read.statusCode(), read.body());
            String challenge = read.headers().firstValue("WWW-Authenticate").orElse("");
            assertTrue(challenge.contains("error=\"insufficient_scope\""), challenge);
            assertTrue(challenge.contains("tools:execute"), challenge);
        } finally {
            adapter.stop();
        }
    }

    /** An OAuth2 adapter whose {@code audit-fleet} tool runs as a task and needs a scope. */
    private McpServerAdapter startOAuth2ServerWithATaskTool() throws Exception {
        int port = findFreePort();
        String resourceUri = "http://127.0.0.1:" + port + "/mcp";
        String yaml = """
                ikanos: "%s"
                info:
                  title: "OAuth2 MCP Test"
                  description: "OAuth2 task authorization integration test"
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
                      namespace: "oauth2-task-mcp"
                      description: "OAuth2 protected MCP server with a task tool"
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "http://127.0.0.1:%d"
                        resource: "%s"
                        scopes: ["tools:read", "tools:execute"]
                      authorization:
                        scopes: ["tools:read"]
                      tools:
                        audit-fleet:
                          description: "Audit the fleet"
                          ref: "fleet.audit"
                          authorization:
                            scopes: ["tools:execute"]
                    - type: "control"
                      address: "127.0.0.1"
                      port: 0
                      durability:
                        mode: memory
                """.formatted(VersionHelper.getSchemaVersion(), port, mockAsPort, resourceUri);
        return startAdapter(yaml);
    }

    /** A request of a client that declares the tasks extension; {@code params} is left open. */
    private static HttpResponse<String> sendWithTasks(McpServerAdapter adapter, String token,
            String method, String name, String params) throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":"
                + params + ",\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\","
                + "\"io.modelcontextprotocol/clientCapabilities\":{\"extensions\":"
                + "{\"io.modelcontextprotocol/tasks\":{}}}}}}";
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create(baseUrlFor(adapter)))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                    .header("Mcp-Method", method)
                    .header("Mcp-Name", name)
                    .header("Authorization", "Bearer " + token)
                    .build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    /** An {@code order-status} call as a 2026-07-28 client sends it to the Restlet server. */
    private static HttpResponse<String> sendOnRestlet(McpServerAdapter adapter, String token,
            String arguments) throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"order-status\",\"arguments\":" + arguments + ","
                + "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\","
                + "\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create(baseUrlFor(adapter)))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                    .header("Mcp-Method", "tools/call")
                    .header("Mcp-Name", "order-status")
                    .header("Authorization", "Bearer " + token)
                    .build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private static HttpResponse<String> sendToolCall(McpServerAdapter adapter, String token,
            String tool) throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"" + tool + "\",\"arguments\":{},"
                + "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create(baseUrlFor(adapter)))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .header("Content-Type", "application/json")
                    .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                    .header("Mcp-Method", "tools/call")
                    .header("Mcp-Name", tool)
                    .header("Authorization", "Bearer " + token)
                    .build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    /**
     * An OAuth2 MCP adapter whose {@code order-status} tool calls the stub through an adapter that
     * sends the caller's subject as {@code X-User-Id} (#998).
     */
    private McpServerAdapter startOAuth2ServerWithCallerIdentity(RecordingUpstream upstream)
            throws Exception {
        int port = findFreePort();
        String yaml = """
                ikanos: "%s"
                info:
                  title: "OAuth2 MCP Test"
                  description: "Caller identity integration test"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "oauth2-test-mcp"
                      description: "OAuth2 protected MCP server passing the caller on"
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "http://127.0.0.1:%d"
                        resource: "http://127.0.0.1:%d/mcp"
                      tools:
                        order-status:
                          description: "Status of order 42"
                          call: "shop.get-order"
                          outputParameters:
                            - type: "string"
                              mapping: "$.status"
                        order-steps:
                          description: "Status of order 42, through a step"
                          steps:
                            - name: fetch
                              type: call
                              what: "shop.get-order"
                        order-contact:
                          description: "Status of order 42, for the caller's email"
                          with:
                            contact: "{{auth.claims.email}}"
                          call: "shop.get-order"
                  consumes:
                    - type: "http"
                      namespace: "shop"
                      baseUri: "%s"
                      inputParameters:
                        X-User-Id:
                          in: "header"
                          value: "{{auth.claims.sub}}"
                      resources:
                        order:
                          path: "/orders/42"
                          operations:
                            get-order:
                              method: "GET"
                """.formatted(VersionHelper.getSchemaVersion(), port, mockAsPort, port,
                upstream.baseUri());
        return startAdapter(yaml);
    }

    private static HttpResponse<String> sendOrderStatusCall(McpServerAdapter adapter, String token,
            String arguments) throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"order-status\",\"arguments\":" + arguments + ","
                + "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create(baseUrlFor(adapter)))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .header("Content-Type", "application/json")
                    .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                    .header("Mcp-Method", "tools/call")
                    .header("Mcp-Name", "order-status")
                    .header("Authorization", "Bearer " + token)
                    .build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    // ─── Server Helpers ─────────────────────────────────────────────────────────

    private McpServerAdapter startOAuth2Server() throws Exception {
        return startOAuth2Server(null);
    }

    /**
     * Same, with {@code machineClients} declared on the adapter's {@code oauth2} authentication
     * when not {@code null}.
     */
    private McpServerAdapter startOAuth2Server(Boolean machineClients) throws Exception {
        int port = findFreePort();
        String resourceUri = "http://127.0.0.1:" + port + "/mcp";
        String yaml = """
                ikanos: "%s"
                info:
                  title: "OAuth2 MCP Test"
                  description: "OAuth2 integration test"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "oauth2-test-mcp"
                      description: "OAuth2 protected MCP server"
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "http://127.0.0.1:%d"
                        resource: "%s"
                        scopes:
                          - "tools:read"%s
                      tools:
                        - name: "test-tool"
                          description: "A test tool"
                          outputParameters:
                            - type: "string"
                              value: "ok"
                  consumes: []
                """.formatted(VersionHelper.getSchemaVersion(), port, mockAsPort, resourceUri,
                machineClients == null ? ""
                        : "\n        machineClients: " + machineClients);

        return startAdapter(yaml);
    }

    @Test
    void verifyTrustShouldRecordValidatedTokenSubjectOnSpan() throws Exception {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        TelemetryBootstrap.init(OpenTelemetrySdk.builder()
                .setTracerProvider(OtelTestFixtures.tracerProvider(exporter))
                .build());
        try {
            McpServerAdapter adapter = startOAuth2ServerWithTrust("verify");
            try (HttpClient client = HttpClient.newHttpClient()) {
                String resourceUri =
                        "http://127.0.0.1:" + adapter.getMcpServerSpec().getPort() + "/mcp";
                String token = signedJwt(new JWTClaimsSet.Builder()
                        .issuer("http://127.0.0.1:" + mockAsPort)
                        .audience(resourceUri)
                        .subject("agent-42")
                        .expirationTime(new Date(System.currentTimeMillis() + 300_000))
                        .claim("scope", "tools:read")
                        .build());
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrlFor(adapter)))
                                .POST(HttpRequest.BodyPublishers.ofString(
                                        toolCallBody("test-tool")))
                                .header("Content-Type", "application/json")
                                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                                .header("Mcp-Method", "tools/call")
                                .header("Mcp-Name", "test-tool")
                                .header("Authorization", "Bearer " + token)
                                .header("X-Agent-Id", "spoofed-agent")
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode(), response.body());
            } finally {
                adapter.stop();
            }
            SpanData span = exporter.getFinishedSpanItems().stream()
                    .filter(s -> s.getName().equals("mcp.request"))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Missing mcp.request span"));
            assertEquals("agent-42", OtelTestFixtures.stringAttribute(span.getAttributes(),
                    TelemetryBootstrap.ATTR_AGENT_ID));
            assertEquals("verified", OtelTestFixtures.stringAttribute(span.getAttributes(),
                    TelemetryBootstrap.ATTR_AGENT_ID_SOURCE));
        } finally {
            TelemetryBootstrap.reset();
        }
    }

    @Test
    void verifyTrustShouldRecordTokenActorOnSpan() throws Exception {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        TelemetryBootstrap.init(OpenTelemetrySdk.builder()
                .setTracerProvider(OtelTestFixtures.tracerProvider(exporter))
                .build());
        try {
            McpServerAdapter adapter = startOAuth2ServerWithTrust("verify");
            try {
                String token = tokenFor(adapter, new JWTClaimsSet.Builder().subject("agent-42")
                        .claim("act", Map.of("sub", "gateway-1")));
                HttpResponse<String> response;
                try (HttpClient client = HttpClient.newHttpClient()) {
                    response = client.send(toolCallRequest(adapter, "test-tool")
                            .header("Authorization", "Bearer " + token).build(),
                            HttpResponse.BodyHandlers.ofString());
                }
                assertEquals(200, response.statusCode(), response.body());
            } finally {
                adapter.stop();
            }
            SpanData span = mcpRequestSpan(exporter);
            assertEquals("agent-42", OtelTestFixtures.stringAttribute(span.getAttributes(),
                    TelemetryBootstrap.ATTR_AGENT_ID));
            assertEquals("gateway-1", OtelTestFixtures.stringAttribute(span.getAttributes(),
                    TelemetryBootstrap.ATTR_AGENT_ACTOR_ID));
        } finally {
            TelemetryBootstrap.reset();
        }
    }

    @Test
    void verifyTrustShouldNeverForwardTheValidatedTokenToConsumedApis() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2Server("""
                    trust:
                      mode: "verify"
                    """, upstream);
            String token;
            try (HttpClient client = HttpClient.newHttpClient()) {
                token = tokenFor(adapter, new JWTClaimsSet.Builder().subject("agent-42"));
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrlFor(adapter)))
                                .POST(HttpRequest.BodyPublishers.ofString(orderStatusCallBody()))
                                .header("Content-Type", "application/json")
                                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                                .header("Mcp-Method", "tools/call")
                                .header("Mcp-Name", "order-status")
                                .header("Authorization", "Bearer " + token)
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode(), response.body());
                assertTrue(response.body().contains("shipped"), response.body());
            } finally {
                adapter.stop();
            }
            assertEquals(1, upstream.requests().size());
            Map<String, String> upstreamHeaders = upstream.requests().get(0);
            assertFalse(upstreamHeaders.containsKey("Authorization"),
                    "The agent's token must not be passed through: " + upstreamHeaders);
            assertFalse(upstreamHeaders.values().stream().anyMatch(v -> v.contains(token)),
                    "No upstream header may carry the agent's token: " + upstreamHeaders);
        }
    }

    @Test
    void forwardedTrustShouldWorkTogetherWithOAuth2Authentication() throws Exception {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        TelemetryBootstrap.init(OpenTelemetrySdk.builder()
                .setTracerProvider(OtelTestFixtures.tracerProvider(exporter))
                .build());
        try {
            McpServerAdapter adapter = startOAuth2Server(FORWARDED_FROM_LOOPBACK, null);
            try (HttpClient client = HttpClient.newHttpClient()) {
                String token = tokenFor(adapter, new JWTClaimsSet.Builder().subject("gateway"));
                HttpResponse<String> response = client.send(
                        toolCallRequest(adapter, "test-tool")
                                .header("Authorization", "Bearer " + token)
                                .header("X-Agent-Id", "agent-42").build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode(), response.body());
            } finally {
                adapter.stop();
            }
            SpanData span = mcpRequestSpan(exporter);
            assertEquals("agent-42", OtelTestFixtures.stringAttribute(span.getAttributes(),
                    TelemetryBootstrap.ATTR_AGENT_ID));
            assertEquals("forwarded", OtelTestFixtures.stringAttribute(span.getAttributes(),
                    TelemetryBootstrap.ATTR_AGENT_ID_SOURCE));
        } finally {
            TelemetryBootstrap.reset();
        }
    }

    @Test
    void forwardedTrustWithOAuth2ShouldStillRejectTrustedPeerWithoutToken() throws Exception {
        McpServerAdapter adapter = startOAuth2Server(FORWARDED_FROM_LOOPBACK, null);
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> response = client.send(
                    discoverRequest(adapter).header("X-Agent-Id", "agent-42").build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, response.statusCode(), response.body());
        } finally {
            adapter.stop();
        }
    }

    @Test
    void forwardedTrustWithOAuth2ShouldRefuseUntrustedPeerEvenWithValidToken() throws Exception {
        McpServerAdapter adapter = startOAuth2Server("""
                trust:
                  mode: "forwarded"
                  agentIdentityHeader: "X-Agent-Id"
                  trustedNetworks: ["10.0.0.0/8"]
                """, null);
        try (HttpClient client = HttpClient.newHttpClient()) {
            String token = tokenFor(adapter, new JWTClaimsSet.Builder().subject("gateway"));
            HttpResponse<String> response = client.send(
                    discoverRequest(adapter).header("Authorization", "Bearer " + token).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(403, response.statusCode(), response.body());
        } finally {
            adapter.stop();
        }
    }

    private static final String FORWARDED_FROM_LOOPBACK = """
            trust:
              mode: "forwarded"
              agentIdentityHeader: "X-Agent-Id"
              trustedNetworks: ["127.0.0.0/8", "::1/128"]
            """;

    /** A valid token for the adapter carrying exactly the given scopes and claims (#999). */
    private String tokenWithClaims(McpServerAdapter adapter, JWTClaimsSet.Builder claims)
            throws Exception {
        String resourceUri = "http://127.0.0.1:" + adapter.getMcpServerSpec().getPort() + "/mcp";
        return signedJwt(claims
                .issuer("http://127.0.0.1:" + mockAsPort)
                .audience(resourceUri)
                .expirationTime(new Date(System.currentTimeMillis() + 300_000))
                .build());
    }

    private String tokenFor(McpServerAdapter adapter, JWTClaimsSet.Builder claims)
            throws Exception {
        String resourceUri = "http://127.0.0.1:" + adapter.getMcpServerSpec().getPort() + "/mcp";
        return signedJwt(claims
                .issuer("http://127.0.0.1:" + mockAsPort)
                .audience(resourceUri)
                .expirationTime(new Date(System.currentTimeMillis() + 300_000))
                .claim("scope", "tools:read")
                .build());
    }

    private static HttpRequest.Builder discoverRequest(McpServerAdapter adapter) {
        return HttpRequest.newBuilder(URI.create(baseUrlFor(adapter)))
                .POST(HttpRequest.BodyPublishers.ofString(discoverBody()))
                .header("Content-Type", "application/json")
                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .header("Mcp-Method", "server/discover");
    }

    /** A {@code tools/call}: Restlet answers {@code server/discover} itself, with no request span. */
    private static HttpRequest.Builder toolCallRequest(McpServerAdapter adapter, String tool) {
        return HttpRequest.newBuilder(URI.create(baseUrlFor(adapter)))
                .POST(HttpRequest.BodyPublishers.ofString(toolCallBody(tool)))
                .header("Content-Type", "application/json")
                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .header("Mcp-Method", "tools/call")
                .header("Mcp-Name", tool);
    }

    private static String toolCallBody(String tool) {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"" + tool + "\",\"arguments\":{},"
                + "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                + ProtocolDispatcher.MCP_PROTOCOL_VERSION
                + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
    }

    private static HttpResponse<String> sendDiscover(McpServerAdapter adapter, String token)
            throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(discoverRequest(adapter)
                    .header("Authorization", "Bearer " + token).build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }

    private static SpanData mcpRequestSpan(InMemorySpanExporter exporter) {
        return exporter.getFinishedSpanItems().stream()
                .filter(s -> s.getName().equals("mcp.request"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing mcp.request span"));
    }

    private static String orderStatusCallBody() {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"order-status\",\"arguments\":{},"
                + "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
    }

    /**
     * Starts an OAuth2-protected MCP adapter with the given {@code trust} block (written at zero
     * indentation; it is placed under the adapter here). With an
     * {@code upstream}, it exposes the {@code order-status} tool calling that stub; otherwise a
     * constant tool.
     */
    private McpServerAdapter startOAuth2Server(String trustBlock, RecordingUpstream upstream)
            throws Exception {
        int port = findFreePort();
        String resourceUri = "http://127.0.0.1:" + port + "/mcp";
        String tools = upstream != null ? RecordingUpstream.orderStatusToolYaml() : """
                      tools:
                        - name: "test-tool"
                          description: "A test tool"
                          outputParameters:
                            - type: "string"
                              value: "ok"
                """;
        String consumes = upstream != null ? upstream.consumesYaml() : "  consumes: []\n";
        String yaml = """
                ikanos: "%s"
                info:
                  title: "OAuth2 MCP Test"
                  description: "OAuth2 trust integration test"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "oauth2-test-mcp"
                      description: "OAuth2 protected MCP server recording the caller"
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "http://127.0.0.1:%d"
                        resource: "%s"
                        scopes:
                          - "tools:read"
                %s%s%s""".formatted(VersionHelper.getSchemaVersion(), port, mockAsPort,
                resourceUri, trustBlock.indent(6), tools, consumes);
        return startAdapter(yaml);
    }

    private McpServerAdapter startOAuth2ServerWithTrust(String mode) throws Exception {
        return startOAuth2Server("""
                trust:
                  mode: "%s"
                """.formatted(mode), null);
    }

    private McpServerAdapter startOAuth2ServerWithScopes() throws Exception {
        int port = findFreePort();
        String resourceUri = "http://127.0.0.1:" + port + "/mcp";
        String yaml = """
                ikanos: "%s"
                info:
                  title: "OAuth2 MCP Test"
                  description: "OAuth2 scope integration test"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "oauth2-test-mcp"
                      description: "OAuth2 protected MCP server with scopes"
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "http://127.0.0.1:%d"
                        resource: "%s"
                        scopes:
                          - "tools:read"
                          - "tools:execute"
                      tools:
                        - name: "test-tool"
                          description: "A test tool"
                          outputParameters:
                            - type: "string"
                              value: "ok"
                  consumes: []
                """.formatted(VersionHelper.getSchemaVersion(), port, mockAsPort, resourceUri);

        return startAdapter(yaml);
    }

    /**
     * An OAuth2 MCP adapter requiring {@code tools:read} on every request, whose
     * {@code order-status} tool (calling the stub) requires {@code tools:execute} and the
     * {@code editor} or {@code admin} role instead (#999).
     */
    @Test
    void authenticatedCardShouldTakeTheAdapterAuthorization() throws Exception {
        int port = findFreePort();
        String resourceUri = "http://127.0.0.1:" + port + "/mcp";
        McpServerAdapter adapter = startAdapter("""
                ikanos: "%s"
                info:
                  title: "OAuth2 MCP Test"
                  description: "Authenticated server card with authorization"
                  version: "1.0.0"
                  publisher: "io.example"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "oauth2-test-mcp"
                      description: "OAuth2 protected MCP server with a card"
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "http://127.0.0.1:%d"
                        resource: "%s"
                        scopes: ["tools:read", "tools:execute"]
                      authorization:
                        scopes: ["tools:read"]
                      card:
                        authenticated: true
                      tools:
                        hello:
                          description: "Say hello"
                          outputParameters:
                            - type: "string"
                              value: "hi"
                """.formatted(VersionHelper.getSchemaVersion(), port, mockAsPort, resourceUri));
        try (HttpClient client = HttpClient.newHttpClient()) {
            URI card = URI.create("http://127.0.0.1:" + port + "/mcp/server-card");

            HttpResponse<String> denied = client.send(HttpRequest.newBuilder(card)
                    .header("Authorization", "Bearer " + tokenWithClaims(adapter,
                            new JWTClaimsSet.Builder().claim("scope", "tools:execute")))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(403, denied.statusCode(), "the MCP endpoint refuses this token");
            String wwwAuth = denied.headers().firstValue("WWW-Authenticate").orElse("");
            assertTrue(wwwAuth.contains("error=\"insufficient_scope\""), wwwAuth);

            HttpResponse<String> allowed = client.send(HttpRequest.newBuilder(card)
                    .header("Authorization", "Bearer " + tokenWithClaims(adapter,
                            new JWTClaimsSet.Builder().claim("scope", "tools:read")))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, allowed.statusCode(), allowed.body());
        } finally {
            adapter.stop();
        }
    }

    private McpServerAdapter startOAuth2ServerWithAuthorization(RecordingUpstream upstream)
            throws Exception {
        int port = findFreePort();
        String resourceUri = "http://127.0.0.1:" + port + "/mcp";
        String yaml = """
                ikanos: "%s"
                info:
                  title: "OAuth2 MCP Test"
                  description: "OAuth2 authorization integration test"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "oauth2-test-mcp"
                      description: "OAuth2 protected MCP server with authorization"
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "http://127.0.0.1:%d"
                        resource: "%s"
                        scopes: ["tools:read", "tools:execute"]
                      authorization:
                        scopes: ["tools:read"]
                      tools:
                        order-status:
                          description: "Status of order 42"
                          call: "shop.get-order"
                          authorization:
                            scopes: ["tools:execute"]
                            claims:
                              roles: ["editor", "admin"]
                          outputParameters:
                            - type: "string"
                              mapping: "$.status"
                %s""".formatted(VersionHelper.getSchemaVersion(), port, mockAsPort, resourceUri,
                upstream.consumesYaml());
        return startAdapter(yaml);
    }

    private static HttpResponse<String> sendOrderStatusCall(McpServerAdapter adapter, String token)
            throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create(baseUrlFor(adapter)))
                    .POST(HttpRequest.BodyPublishers.ofString(orderStatusCallBody()))
                    .header("Content-Type", "application/json")
                    .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                    .header("Mcp-Method", "tools/call")
                    .header("Mcp-Name", "order-status")
                    .header("Authorization", "Bearer " + token)
                    .build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private static String toolsListBody() {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\","
                + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
    }

    /** The messages of an exception and of its causes, one per line. */
    private static String messages(Throwable error) {
        StringBuilder all = new StringBuilder();
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            all.append(cause.getMessage()).append('\n');
        }
        return all.toString();
    }

    private McpServerAdapter startAdapter(String yaml) throws Exception {
        IkanosSpec spec = YAML_MAPPER.readValue(yaml, IkanosSpec.class);
        McpServerAdapter adapter = RestletMcpServerIntegrationTest.build(spec);
        adapter.start();
        return adapter;
    }

    private static String signedJwt(JWTClaimsSet claims) throws Exception {
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(rsaJWK.getKeyID()).build(),
                claims);
        jwt.sign(new RSASSASigner(rsaJWK));
        return jwt.serialize();
    }

    private static String baseUrlFor(McpServerAdapter adapter) {
        return "http://127.0.0.1:" + adapter.getMcpServerSpec().getPort() + "/";
    }

    private static int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /**
     * {@code server/discover} sent over HTTP with a valid token, through the whole server path:
     * the endpoint, authentication and dispatch, whichever MCP server implementation runs them.
     * The request declares its client capabilities, which 2026-07-28 requires.
     */
    private JsonNode discoverOverHttp(McpServerAdapter adapter) throws Exception {
        String resourceUri =
                "http://127.0.0.1:" + adapter.getMcpServerSpec().getPort() + "/mcp";
        String token = signedJwt(new JWTClaimsSet.Builder()
                .issuer("http://127.0.0.1:" + mockAsPort)
                .audience(resourceUri)
                .subject("billing-batch")
                .expirationTime(new Date(System.currentTimeMillis() + 300_000))
                .claim("scope", "tools:read")
                .build());
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"server/discover\","
                + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\","
                + "\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> response = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrlFor(adapter)))
                            .POST(HttpRequest.BodyPublishers.ofString(body))
                            .header("Content-Type", "application/json")
                            .header("Accept", "application/json, text/event-stream")
                            .header("MCP-Protocol-Version",
                                    ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                            .header("Mcp-Method", "server/discover")
                            .header("Authorization", "Bearer " + token)
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), response.body());
            return JSON.readTree(response.body());
        }
    }

    /** The OAuth Client Credentials extension (#1294) is read end to end on the Restlet server. */
    @Test
    void serverDiscoverShouldListClientCredentialsExtensionWhenAdapterAcceptsMachineClients()
            throws Exception {
        McpServerAdapter adapter = startOAuth2Server(true);
        try {
            JsonNode extensions = discoverOverHttp(adapter).path("result")
                    .path("capabilities").path("extensions");

            JsonNode extension = extensions.path(McpClientCredentialsExtension.EXTENSION_ID);
            assertTrue(extension.isObject() && extension.isEmpty(), extensions.toString());
        } finally {
            adapter.stop();
        }
    }

    @Test
    void serverDiscoverShouldNotListClientCredentialsExtensionWithoutMachineClients()
            throws Exception {
        McpServerAdapter adapter = startOAuth2Server();
        try {
            JsonNode result = discoverOverHttp(adapter).path("result");

            assertFalse(result.path("capabilities").path("extensions")
                    .has(McpClientCredentialsExtension.EXTENSION_ID), result.toString());
        } finally {
            adapter.stop();
        }
    }

    private static String discoverBody() {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"server/discover\","
                + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
    }

}
