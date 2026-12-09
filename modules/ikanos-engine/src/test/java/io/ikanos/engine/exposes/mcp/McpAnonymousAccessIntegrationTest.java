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

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Date;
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
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.ikanos.engine.exposes.CallerClaims;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * Integration tests for anonymous access to selected tools, resources and prompts of an
 * authenticated MCP adapter (#1291): {@code authentication.required: false} on the adapter and
 * {@code authorization.access: anonymous} on the items. Real HTTP calls over Streamable HTTP, with
 * and without a credential, against a mock authorization server and a recording upstream.
 */
class McpAnonymousAccessIntegrationTest {

    private static final ObjectMapper YAML_MAPPER = IkanosMappers.lenientYaml();
    private static final ObjectMapper JSON = IkanosMappers.lenientJson();
    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private static RSAKey rsaJWK;
    private static int mockAsPort;
    private static Server mockAsServer;

    @BeforeAll
    static void startMockAuthorizationServer() throws Exception {
        rsaJWK = new RSAKeyGenerator(2048).keyID("anonymous-key").generate();
        String jwksJson = new JWKSet(rsaJWK.toPublicJWK()).toString();
        mockAsPort = findFreePort();
        String asMetadataJson = "{\"issuer\":\"http://127.0.0.1:" + mockAsPort + "\","
                + "\"jwks_uri\":\"http://127.0.0.1:" + mockAsPort + "/jwks\"}";
        mockAsServer = new Server(Protocol.HTTP, "127.0.0.1", mockAsPort);
        mockAsServer.setNext(new Restlet() {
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
        });
        mockAsServer.start();
    }

    @AfterAll
    static void stopMockAuthorizationServer() throws Exception {
        if (mockAsServer != null) {
            mockAsServer.stop();
        }
    }

    // ─── OAuth 2.1 ──────────────────────────────────────────────────────────────

    @Test
    void toolsListShouldSucceedWithoutTokenWhenAuthenticationIsNotRequired() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2Shop(upstream, "");
            try {
                HttpResponse<String> response = send(adapter, "tools/list", null, "{}", null);

                assertEquals(200, response.statusCode(), response.body());
                JsonNode tools = JSON.readTree(response.body()).path("result").path("tools");
                assertEquals(3, tools.size(), "Every tool stays listed for a caller without token");
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void anonymousToolShouldBeCallableWithoutToken() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2Shop(upstream, "");
            try {
                HttpResponse<String> response = callTool(adapter, "search-products", null);

                assertEquals(200, response.statusCode(), response.body());
                assertTrue(response.body().contains("shipped"), response.body());
                assertEquals(1, upstream.requests().size());
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void protectedToolShouldGetTheOAuth2ChallengeWithoutToken() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2Shop(upstream, "");
            try {
                HttpResponse<String> response = callTool(adapter, "get-orders", null);

                assertEquals(401, response.statusCode(), response.body());
                String wwwAuth = response.headers().firstValue("WWW-Authenticate").orElse("");
                assertTrue(wwwAuth.startsWith("Bearer"), wwwAuth);
                assertTrue(wwwAuth.contains("resource_metadata="), wwwAuth);
            } finally {
                adapter.stop();
            }
            assertTrue(upstream.requests().isEmpty(), "A refused call must not reach the upstream");
        }
    }

    @Test
    void anonymousToolShouldRefuseAnInvalidToken() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2Shop(upstream, "");
            try {
                HttpResponse<String> response =
                        callTool(adapter, "search-products", "Bearer not-a-jwt");

                assertEquals(401, response.statusCode(), response.body());
                String wwwAuth = response.headers().firstValue("WWW-Authenticate").orElse("");
                assertTrue(wwwAuth.contains("error=\"invalid_token\""), wwwAuth);
            } finally {
                adapter.stop();
            }
            assertTrue(upstream.requests().isEmpty(), "An invalid token is never treated as none");
        }
    }

    @Test
    void anonymousToolShouldRefuseAnAuthorizationHeaderOfAnotherScheme() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2Shop(upstream, "");
            try {
                HttpResponse<String> response =
                        callTool(adapter, "search-products", "Basic dXNlcjpwYXNz");

                assertEquals(401, response.statusCode(), response.body());
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void protectedToolShouldSucceedWithATokenThatCarriesItsScope() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2Shop(upstream, "");
            try {
                String token = token(adapter, new JWTClaimsSet.Builder().subject("alice")
                        .claim("scope", "orders.read"));
                HttpResponse<String> response = callTool(adapter, "get-orders", "Bearer " + token);

                assertEquals(200, response.statusCode(), response.body());
                assertTrue(response.body().contains("shipped"), response.body());
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void protectedToolShouldStillRefuseATokenWithoutItsScope() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2Shop(upstream, "");
            try {
                String token = token(adapter, new JWTClaimsSet.Builder().subject("alice"));
                HttpResponse<String> response = callTool(adapter, "get-orders", "Bearer " + token);

                assertEquals(403, response.statusCode(), response.body());
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void anonymousToolShouldPassTheClaimsOfAValidatedTokenToTheFlow() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2Shop(upstream, "");
            try {
                String token = token(adapter, new JWTClaimsSet.Builder().subject("alice"));
                HttpResponse<String> response = callTool(adapter, "my-cart", "Bearer " + token);

                assertEquals(200, response.statusCode(), response.body());
                assertEquals("alice", upstream.requests().get(0).get("X-User-Id"));
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void anonymousToolShouldFailACallThatReadsAClaimWithoutToken() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2Shop(upstream, "");
            try {
                HttpResponse<String> response = callTool(adapter, "my-cart", null);

                assertEquals(200, response.statusCode(), response.body());
                assertTrue(JSON.readTree(response.body()).path("result").path("isError")
                        .asBoolean(false), response.body());
            } finally {
                adapter.stop();
            }
            assertTrue(upstream.requests().isEmpty(),
                    "A caller without token has no claims to send upstream");
        }
    }

    @Test
    void anonymousResourceShouldBeReadableWithoutToken() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2Shop(upstream, "");
            try {
                HttpResponse<String> response = send(adapter, "resources/read", "shop://catalog",
                        "{\"uri\":\"shop://catalog\"}", null);

                assertEquals(200, response.statusCode(), response.body());
                assertTrue(response.body().contains("shipped"), response.body());
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void protectedResourceShouldGetTheChallengeWithoutToken() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2Shop(upstream, "");
            try {
                HttpResponse<String> response = send(adapter, "resources/read", "shop://orders",
                        "{\"uri\":\"shop://orders\"}", null);

                assertEquals(401, response.statusCode(), response.body());
                assertTrue(response.headers().firstValue("WWW-Authenticate").orElse("")
                        .contains("resource_metadata="));
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void anonymousPromptShouldBeGettableWithoutToken() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2Shop(upstream, "");
            try {
                HttpResponse<String> response = send(adapter, "prompts/get",
                        "shopping-assistant", "{\"name\":\"shopping-assistant\"}", null);

                assertEquals(200, response.statusCode(), response.body());
                assertTrue(response.body().contains("Help me shop"), response.body());
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void protectedPromptShouldGetTheChallengeWithoutToken() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2Shop(upstream, "");
            try {
                HttpResponse<String> response = send(adapter, "prompts/get", "account-help",
                        "{\"name\":\"account-help\"}", null);

                assertEquals(401, response.statusCode(), response.body());
            } finally {
                adapter.stop();
            }
        }
    }

    // ─── completion/complete (#1210) ────────────────────────────────────────────

    @Test
    void completionOfAnAnonymousPromptShouldSucceedWithoutToken() throws Exception {
        McpServerAdapter adapter = startCompletionShop();
        try {
            HttpResponse<String> response = complete(adapter, "ref/prompt", "name",
                    "guest-prompt", null);

            assertEquals(200, response.statusCode(), response.body());
            assertEquals("[\"frigate\"]", JSON.readTree(response.body()).path("result")
                    .path("completion").path("values").toString(), response.body());
        } finally {
            adapter.stop();
        }
    }

    @Test
    void completionOfAProtectedPromptOrTemplateShouldGetTheChallengeWithoutToken()
            throws Exception {
        McpServerAdapter adapter = startCompletionShop();
        try {
            for (String[] ref : new String[][] {{"ref/prompt", "name", "member-prompt"},
                    {"ref/resource", "uri", "shop://ships/{ship_class}"},
                    // An unknown ref answers to the adapter's requirement, which is not anonymous
                    {"ref/prompt", "name", "no-such-prompt"},
                    {"ref/resource", "uri", "shop://nothing/{x}"}}) {
                HttpResponse<String> response = complete(adapter, ref[0], ref[1], ref[2], null);

                assertEquals(401, response.statusCode(), ref[2] + ": " + response.body());
                assertTrue(response.headers().firstValue("WWW-Authenticate").orElse("")
                        .contains("resource_metadata="), ref[2]);
            }
        } finally {
            adapter.stop();
        }
    }

    @Test
    void completionShouldRefuseATokenWithoutTheScopeOfThePromptOrTemplate() throws Exception {
        McpServerAdapter adapter = startCompletionShop();
        try {
            String reader = "Bearer " + token(adapter, new JWTClaimsSet.Builder()
                    .subject("alice").claim("scope", "orders.read"));
            String nobody = "Bearer " + token(adapter, new JWTClaimsSet.Builder()
                    .subject("bob"));

            assertEquals(403, complete(adapter, "ref/prompt", "name", "member-prompt", nobody)
                    .statusCode(), "the prompt answers to the adapter's orders.read");
            assertEquals(403, complete(adapter, "ref/resource", "uri",
                    "shop://ships/{ship_class}", reader).statusCode(),
                    "the template requires fleet.admin");
            HttpResponse<String> allowed = complete(adapter, "ref/prompt", "name",
                    "member-prompt", reader);
            assertEquals(200, allowed.statusCode(), allowed.body());
            assertEquals("[\"frigate\"]", JSON.readTree(allowed.body()).path("result")
                    .path("completion").path("values").toString(), allowed.body());
        } finally {
            adapter.stop();
        }
    }

    @Test
    void adapterDefaultAnonymousShouldOpenEveryItemThatDoesNotOverrideIt() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2Shop(upstream, """
                    authorization:
                      access: "anonymous"
                    """);
            try {
                assertEquals(200, send(adapter, "prompts/get", "account-help",
                        "{\"name\":\"account-help\"}", null).statusCode(),
                        "A prompt without its own authorization inherits the adapter's access");
                assertEquals(401, callTool(adapter, "get-orders", null).statusCode(),
                        "A tool listing scopes is authenticated whatever the adapter's access");
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void protectedCallShouldGetTheChallengeWhenNoItemIsAnonymous() throws Exception {
        // required: false alone: discovery is public, every call still needs a token
        int port = findFreePort();
        String yaml = """
                ikanos: "%s"
                info:
                  title: "Public discovery"
                  description: "Anonymous discovery, protected calls"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "discovery"
                      description: "Lists its tools to anyone"
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "http://127.0.0.1:%d"
                        resource: "http://127.0.0.1:%d/mcp"
                        required: false
                      tools:
                        - name: "test-tool"
                          description: "A test tool"
                          outputParameters:
                            - type: "string"
                              value: "ok"
                  consumes: []
                """.formatted(IKANOS, port, mockAsPort, port);
        McpServerAdapter adapter = startAdapter(yaml);
        try {
            assertEquals(200, send(adapter, "tools/list", null, "{}", null).statusCode());
            assertEquals(401, callTool(adapter, "test-tool", null).statusCode());
        } finally {
            adapter.stop();
        }
    }

    @Test
    void declaredToolNamedLikeTheSearchMetaToolShouldGetTheChallengeInListedMode()
            throws Exception {
        // In listed mode, a tools/call named like the search meta-tool runs the declared tool of
        // that name, so it must be checked as that tool, not let through as tool search.
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            int port = findFreePort();
            String yaml = """
                    ikanos: "%s"
                    info:
                      title: "Search tool clash"
                      description: "A declared tool named like the search meta-tool"
                    capability:
                      exposes:
                        - type: "mcp"
                          address: "127.0.0.1"
                          port: %d
                          namespace: "clash"
                          description: "Declares its own search-tools tool"
                          authentication:
                            type: "oauth2"
                            authorizationServerUri: "http://127.0.0.1:%d"
                            resource: "http://127.0.0.1:%d/mcp"
                            scopes: ["orders.read"]
                            required: false
                          tools:
                            search-tools:
                              description: "Searches the orders"
                              call: "shop.get-order"
                              authorization:
                                scopes: ["orders.read"]
                              outputParameters:
                                - type: "string"
                                  mapping: "$.status"
                      consumes:
                        - type: "http"
                          namespace: "shop"
                          baseUri: "%s"
                          resources:
                            order:
                              path: "/orders/42"
                              operations:
                                get-order:
                                  method: "GET"
                    """.formatted(IKANOS, port, mockAsPort, port, upstream.baseUri());
            McpServerAdapter adapter = startAdapter(yaml);
            try {
                HttpResponse<String> response = callTool(adapter, "search-tools", null);

                assertEquals(401, response.statusCode(), response.body());
            } finally {
                adapter.stop();
            }
            assertTrue(upstream.requests().isEmpty(), "A refused call must not reach the upstream");
        }
    }

    @Test
    void guestShouldNotReadBackATaskStartedWithTheSharedCredential() throws Exception {
        // Under apikey the key names no caller, so its holder and a guest used to share one owner.
        int port = findFreePort();
        String yaml = """
                ikanos: "%s"
                info:
                  title: "Guest tasks"
                  description: "An anonymous task tool behind a static key"
                capability:
                  aggregates:
                  - namespace: "departure"
                    flows:
                      clear:
                        description: "Clears a voyage."
                        semantics:
                          interaction:
                            mode: task
                        outputParameters:
                          status:
                            type: string
                            value: cleared
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "guest-tasks"
                      description: "One anonymous task tool"
                      authentication:
                        type: "apikey"
                        key: "X-MCP-Key"
                        value: "abc-key-456"
                        required: false
                      authorization:
                        access: "anonymous"
                      tools:
                        clear:
                          description: "Clears a voyage."
                          ref: "departure.clear"
                    - type: "control"
                      address: "127.0.0.1"
                      port: 0
                      durability:
                        mode: memory
                  consumes: []
                """.formatted(IKANOS, port);
        McpServerAdapter adapter = startAdapter(yaml);
        try {
            String tasks = ",\"io.modelcontextprotocol/clientCapabilities\":{\"extensions\":"
                    + "{\"io.modelcontextprotocol/tasks\":{}}}";
            HttpResponse<String> created = sendRaw(adapter, "tools/call", "clear",
                    "{\"name\":\"clear\",\"arguments\":{}}", "X-MCP-Key", "abc-key-456", tasks);
            String taskId = JSON.readTree(created.body()).path("result").path("taskId")
                    .asString();
            assertFalse(taskId.isEmpty(), created.body());
            String get = "{\"taskId\":\"" + taskId + "\"}";

            HttpResponse<String> holder = sendRaw(adapter, "tasks/get", taskId, get,
                    "X-MCP-Key", "abc-key-456", tasks);
            HttpResponse<String> guest = sendRaw(adapter, "tasks/get", taskId, get, null, null,
                    tasks);

            assertEquals(taskId, JSON.readTree(holder.body()).path("result").path("taskId")
                    .asString(), holder.body());
            assertTrue(JSON.readTree(guest.body()).path("result").path("taskId").isMissingNode(),
                    guest.body());
        } finally {
            adapter.stop();
        }
    }

    @Test
    void anonymousToolShouldFailToStartWhenAuthenticationIsRequired() throws Exception {
        int port = findFreePort();
        String yaml = """
                ikanos: "%s"
                info:
                  title: "Misconfigured"
                  description: "Anonymous tool on a required authentication"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "required"
                      description: "Requires a token on every request"
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "http://127.0.0.1:%d"
                        resource: "http://127.0.0.1:%d/mcp"
                      tools:
                        - name: "test-tool"
                          description: "A test tool"
                          authorization:
                            access: "anonymous"
                          outputParameters:
                            - type: "string"
                              value: "ok"
                  consumes: []
                """.formatted(IKANOS, port, mockAsPort, port);

        Exception error = assertThrows(Exception.class, () -> startAdapter(yaml));

        assertTrue(messages(error).contains("authentication.required: false"), messages(error));
    }

    // ─── Basic and API key ──────────────────────────────────────────────────────

    @Test
    void basicProtectedToolShouldGetTheBasicChallengeWithoutCredentials() throws Exception {
        McpServerAdapter adapter = startCredentialShop("""
                type: "basic"
                username: "mcp-user"
                password: "mcp-pass"
                required: false
                """);
        try {
            assertEquals(200, callTool(adapter, "public-tool", null).statusCode());
            HttpResponse<String> response = callTool(adapter, "private-tool", null);

            assertEquals(401, response.statusCode(), response.body());
            assertTrue(response.headers().firstValue("WWW-Authenticate").orElse("")
                    .startsWith("Basic"), response.headers().map().toString());
        } finally {
            adapter.stop();
        }
    }

    @Test
    void basicAnonymousToolShouldRefuseWrongCredentials() throws Exception {
        McpServerAdapter adapter = startCredentialShop("""
                type: "basic"
                username: "mcp-user"
                password: "mcp-pass"
                required: false
                """);
        try {
            assertEquals(401, callTool(adapter, "public-tool", basic("mcp-user", "wrong"))
                    .statusCode());
            assertEquals(200, callTool(adapter, "private-tool", basic("mcp-user", "mcp-pass"))
                    .statusCode());
        } finally {
            adapter.stop();
        }
    }

    @Test
    void apiKeyAnonymousToolShouldBeCallableWithoutTheKeyButNotWithAWrongOne()
            throws Exception {
        McpServerAdapter adapter = startCredentialShop("""
                type: "apikey"
                key: "X-MCP-Key"
                value: "abc-key-456"
                required: false
                """);
        try {
            assertEquals(200, send(adapter, "tools/call", "public-tool",
                    "{\"name\":\"public-tool\",\"arguments\":{}}", null).statusCode());
            assertEquals(401, callTool(adapter, "private-tool", null).statusCode());
            assertEquals(401, sendWithHeader(adapter, "public-tool", "X-MCP-Key", "wrong")
                    .statusCode());
            assertEquals(200, sendWithHeader(adapter, "private-tool", "X-MCP-Key", "abc-key-456")
                    .statusCode());
        } finally {
            adapter.stop();
        }
    }

    @Test
    void skillReadShouldGetTheChallengeWhenAnAnonymousResourceDeclaresItsUri() throws Exception {
        // The skill handler serves skill:// URIs before any declared resource, so a resource
        // template that also matches the URI must not lend the skill its access
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startSkillShop(upstream);
            try {
                HttpResponse<String> response = send(adapter, "resources/read",
                        "skill://shop-guide/SKILL.md",
                        "{\"uri\":\"skill://shop-guide/SKILL.md\"}", null);

                assertEquals(401, response.statusCode(), response.body());
                assertTrue(response.headers().firstValue("WWW-Authenticate").orElse("")
                        .contains("resource_metadata="));
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void skillDirectoryReadShouldTakeTheAdapterScopesNotThoseOfAResourceOnItsUri()
            throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startSkillShop(upstream);
            try {
                // The template matching the skill's directory URI asks for guide.read; the adapter
                // for orders.read
                String token = token(adapter, new JWTClaimsSet.Builder().subject("bob")
                        .claim("scope", "guide.read"));
                HttpResponse<String> response = send(adapter, "resources/directory/read",
                        "skill://shop-guide", "{\"uri\":\"skill://shop-guide\"}",
                        "Bearer " + token);

                assertEquals(403, response.statusCode(), response.body());
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void skillReadShouldSucceedWithATokenThatCarriesTheAdapterScopes() throws Exception {
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startSkillShop(upstream);
            try {
                String token = token(adapter, new JWTClaimsSet.Builder().subject("bob")
                        .claim("scope", "orders.read"));
                HttpResponse<String> response = send(adapter, "resources/read",
                        "skill://shop-guide/SKILL.md",
                        "{\"uri\":\"skill://shop-guide/SKILL.md\"}", "Bearer " + token);

                assertEquals(200, response.statusCode(), response.body());
                assertTrue(response.body().contains("Guide a customer"), response.body());
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void authenticatedCardShouldGetTheChallengeWithoutTokenWhenAuthenticationIsNotRequired()
            throws Exception {
        // card.authenticated: true still means a credential, even when the adapter lets
        // anonymous requests through to its discovery methods and anonymous tools
        int port = findFreePort();
        String yaml = """
                ikanos: "%s"
                info:
                  title: "Card shop"
                  description: "An authenticated card next to guest tools"
                  version: "1.0.0"
                  publisher: "io.example"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "card-shop"
                      description: "A shop whose card needs a token"
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "http://127.0.0.1:%d"
                        resource: "http://127.0.0.1:%d/mcp"
                        required: false
                      card:
                        authenticated: true
                      tools:
                        - name: "public-tool"
                          description: "Anyone may call it"
                          authorization:
                            access: "anonymous"
                          outputParameters:
                            - type: "string"
                              value: "ok"
                  consumes: []
                """.formatted(IKANOS, port, mockAsPort, port);
        McpServerAdapter adapter = startAdapter(yaml);
        try (HttpClient client = HttpClient.newHttpClient()) {
            URI card = URI.create("http://127.0.0.1:" + port + "/server-card");

            HttpResponse<String> anonymous = client.send(HttpRequest.newBuilder(card).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, anonymous.statusCode(), anonymous.body());
            assertTrue(anonymous.headers().firstValue("WWW-Authenticate").orElse("")
                    .contains("resource_metadata="));

            HttpResponse<String> signedIn = client.send(HttpRequest.newBuilder(card)
                    .header("Authorization", "Bearer "
                            + token(adapter, new JWTClaimsSet.Builder().subject("bob")))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, signedIn.statusCode(), signedIn.body());
        } finally {
            adapter.stop();
        }
    }

    // ─── Fixtures ───────────────────────────────────────────────────────────────

    /**
     * An OAuth2 MCP adapter with {@code required: false} whose own authorization requires
     * {@code orders.read}, a skill {@code shop-guide}, and resource templates whose scheme is a
     * parameter, so they also match the skill's {@code SKILL.md} URI (anonymous) and directory URI
     * ({@code guide.read}): the load refuses a resource URI that starts with {@code skill://}, but
     * not one of these.
     */
    private McpServerAdapter startSkillShop(RecordingUpstream upstream) throws Exception {
        int port = findFreePort();
        String yaml = """
                ikanos: "%s"
                info:
                  title: "Skill shop"
                  description: "A skill next to resources on skill URIs"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "skill-shop"
                      description: "A shop with a guide skill"
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "http://127.0.0.1:%d"
                        resource: "http://127.0.0.1:%d/mcp"
                        scopes: ["orders.read", "guide.read"]
                        required: false
                      authorization:
                        scopes: ["orders.read"]
                      tools:
                        - name: "get-order"
                          description: "An order"
                          call: "shop.get-order"
                          outputParameters:
                            - type: "string"
                              mapping: "$.status"
                      resources:
                        guide-file:
                          title: "Guide file"
                          description: "Shadowed by the skill"
                          uri: "{scheme}://shop-guide/{file}"
                          call: "shop.get-order"
                          authorization:
                            access: "anonymous"
                        guide-directory:
                          title: "Guide directory"
                          description: "Shadowed by the skill"
                          uri: "{scheme}://{name}"
                          call: "shop.get-order"
                          authorization:
                            scopes: ["guide.read"]
                      skills:
                        shop-guide:
                          description: "Guide a customer through the shop."
                  consumes:
                    - type: "http"
                      namespace: "shop"
                      baseUri: "%s"
                      resources:
                        order:
                          path: "/orders/42"
                          operations:
                            get-order:
                              method: "GET"
                """.formatted(IKANOS, port, mockAsPort, port, upstream.baseUri());
        return startAdapter(yaml);
    }

    /**
     * An OAuth2 MCP shop with {@code required: false}: {@code search-products} and {@code my-cart}
     * (which sends the caller's subject upstream) are anonymous, {@code get-orders} requires
     * {@code orders.read}; resource {@code catalog} and prompt {@code shopping-assistant} are
     * anonymous, {@code orders} and {@code account-help} are not. {@code adapterAuthorization} is
     * placed under the adapter, at zero indentation.
     */
    private McpServerAdapter startOAuth2Shop(RecordingUpstream upstream,
            String adapterAuthorization) throws Exception {
        int port = findFreePort();
        String yaml = """
                ikanos: "%s"
                info:
                  title: "Anonymous shop"
                  description: "Guest browsing next to signed-in orders"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "shop-mcp"
                      description: "A shop with guest tools"
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "http://127.0.0.1:%d"
                        resource: "http://127.0.0.1:%d/mcp"
                        scopes: ["orders.read"]
                        required: false
                %s      tools:
                        search-products:
                          description: "Search the catalog"
                          call: "shop.get-order"
                          authorization:
                            access: "anonymous"
                          outputParameters:
                            - type: "string"
                              mapping: "$.status"
                        my-cart:
                          description: "The caller's cart"
                          call: "account.get-cart"
                          authorization:
                            access: "anonymous"
                          outputParameters:
                            - type: "string"
                              mapping: "$.status"
                        get-orders:
                          description: "The caller's orders"
                          call: "shop.get-order"
                          authorization:
                            scopes: ["orders.read"]
                          outputParameters:
                            - type: "string"
                              mapping: "$.status"
                      resources:
                        catalog:
                          title: "Catalog"
                          description: "The product catalog"
                          uri: "shop://catalog"
                          call: "shop.get-order"
                          authorization:
                            access: "anonymous"
                        orders:
                          title: "Orders"
                          description: "The caller's orders"
                          uri: "shop://orders"
                          call: "shop.get-order"
                      prompts:
                        shopping-assistant:
                          title: "Shopping assistant"
                          description: "Helps a guest shop"
                          authorization:
                            access: "anonymous"
                          template:
                            - role: "user"
                              content: "Help me shop"
                        account-help:
                          title: "Account help"
                          description: "Helps a customer with their account"
                          template:
                            - role: "user"
                              content: "Help with my account"
                  consumes:
                    - type: "http"
                      namespace: "shop"
                      baseUri: "%s"
                      resources:
                        order:
                          path: "/orders/42"
                          operations:
                            get-order:
                              method: "GET"
                    - type: "http"
                      namespace: "account"
                      baseUri: "%s"
                      inputParameters:
                        X-User-Id:
                          in: "header"
                          value: "{{auth.claims.sub}}"
                      resources:
                        cart:
                          path: "/orders/42"
                          operations:
                            get-cart:
                              method: "GET"
                """.formatted(IKANOS, port, mockAsPort, port, adapterAuthorization.indent(6),
                upstream.baseUri(), upstream.baseUri());
        return startAdapter(yaml);
    }

    /**
     * An OAuth2 MCP adapter with {@code required: false} whose own authorization requires
     * {@code orders.read}, with completions on an anonymous prompt {@code guest-prompt}, on a
     * prompt {@code member-prompt} that inherits the adapter's authorization, and on a resource
     * template that requires {@code fleet.admin}.
     */
    private McpServerAdapter startCompletionShop() throws Exception {
        int port = findFreePort();
        String yaml = """
                ikanos: "%s"
                info:
                  title: "Completion shop"
                  description: "Completions under each item's authorization"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "completion-mcp"
                      description: "A shop that completes ship classes"
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "http://127.0.0.1:%d"
                        resource: "http://127.0.0.1:%d/mcp"
                        scopes: ["orders.read", "fleet.admin"]
                        required: false
                      authorization:
                        scopes: ["orders.read"]
                      tools:
                        hello:
                          description: "Says hello"
                          outputParameters:
                            - type: "string"
                              value: "hi"
                      resources:
                        ship:
                          title: "Ship"
                          description: "A ship of a class"
                          uri: "shop://ships/{ship_class}"
                          call: "shop.get-order"
                          authorization:
                            scopes: ["fleet.admin"]
                          completions:
                            ship_class:
                              values: ["frigate", "cruiser"]
                      prompts:
                        guest-prompt:
                          title: "Guest prompt"
                          description: "Anyone may complete it"
                          authorization:
                            access: "anonymous"
                          arguments:
                            ship_class:
                              description: "The class"
                              completions:
                                values: ["frigate", "cruiser"]
                          template:
                            - role: "user"
                              content: "Tell a guest about {{ship_class}}"
                        member-prompt:
                          title: "Member prompt"
                          description: "Answers to the adapter's authorization"
                          arguments:
                            ship_class:
                              description: "The class"
                              completions:
                                values: ["frigate", "cruiser"]
                          template:
                            - role: "user"
                              content: "Tell a member about {{ship_class}}"
                  consumes:
                    - type: "http"
                      namespace: "shop"
                      baseUri: "http://127.0.0.1:9"
                      resources:
                        order:
                          path: "/orders/42"
                          operations:
                            get-order:
                              method: "GET"
                """.formatted(IKANOS, port, mockAsPort, port);
        return startAdapter(yaml);
    }

    /**
     * An OAuth2 MCP adapter with {@code required: false} whose prompts are anonymous and embed
     * a resource: {@code docs://admin}, which requires {@code fleet.admin}, or {@code docs://open},
     * which is anonymous, by a literal URI or by the URI an argument names.
     */
    private McpServerAdapter startEmbeddingShop() throws Exception {
        int port = findFreePort();
        String yaml = """
                ikanos: "%s"
                info:
                  title: "Embedding shop"
                  description: "Prompts that embed resources with their own authorization"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "embedding-mcp"
                      description: "A shop whose prompts embed resources"
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "http://127.0.0.1:%d"
                        resource: "http://127.0.0.1:%d/mcp"
                        scopes: ["orders.read", "fleet.admin"]
                        required: false
                      authorization:
                        scopes: ["orders.read"]
                      resources:
                        admin:
                          title: "Admin"
                          description: "Files for administrators"
                          uri: "docs://admin"
                          location: "file:///./src/test/resources/mcp/prompt-content"
                          authorization:
                            scopes: ["fleet.admin"]
                        open:
                          title: "Open"
                          description: "Files for anyone"
                          uri: "docs://open"
                          location: "file:///./src/test/resources/mcp/prompt-content"
                          authorization:
                            access: "anonymous"
                      tools:
                        embed-tool:
                          description: "Embeds the file its caller names"
                          authorization:
                            access: "anonymous"
                          inputParameters:
                            uri:
                              type: "string"
                              description: "The file"
                              required: true
                          outputParameters:
                            note:
                              type: "string"
                              value: "Embedded"
                          content:
                            - text: "{{note}}"
                            - resource: "{{uri}}"
                        embed-from-output:
                          description: "Embeds a file its output names"
                          authorization:
                            access: "anonymous"
                          outputParameters:
                            target:
                              type: "string"
                              value: "docs://admin/guidelines.md"
                          content:
                            - resource: "{{target}}"
                      prompts:
                        admin-literal:
                          title: "Admin literal"
                          description: "Embeds an administrators' file"
                          authorization:
                            access: "anonymous"
                          template:
                            - role: "user"
                              resource: "docs://admin/guidelines.md"
                        open-literal:
                          title: "Open literal"
                          description: "Embeds a file for anyone"
                          authorization:
                            access: "anonymous"
                          template:
                            - role: "user"
                              resource: "docs://open/guidelines.md"
                        embed-by-argument:
                          title: "Embed by argument"
                          description: "Embeds the file its caller names"
                          authorization:
                            access: "anonymous"
                          arguments:
                            uri:
                              description: "The file"
                          template:
                            - role: "user"
                              resource: "{{uri}}"
                """.formatted(IKANOS, port, mockAsPort, port);
        return startAdapter(yaml);
    }

    private HttpResponse<String> getPrompt(McpServerAdapter adapter, String prompt, String uri,
            String authorization) throws Exception {
        String arguments = uri == null ? "{}" : "{\"uri\":\"" + uri + "\"}";
        return send(adapter, "prompts/get", prompt,
                "{\"name\":\"" + prompt + "\",\"arguments\":" + arguments + "}", authorization);
    }

    @Test
    void promptShouldNotEmbedAProtectedResourceForACallerWithoutToken() throws Exception {
        McpServerAdapter adapter = startEmbeddingShop();
        try {
            HttpResponse<String> literal = getPrompt(adapter, "admin-literal", null, null);
            HttpResponse<String> named = getPrompt(adapter, "embed-by-argument",
                    "docs://admin/guidelines.md", null);

            assertEquals(401, literal.statusCode(), literal.body());
            assertEquals(401, named.statusCode(), named.body());
            assertFalse(literal.body().contains("Architecture guidelines"), literal.body());
            assertFalse(named.body().contains("Architecture guidelines"), named.body());
        } finally {
            adapter.stop();
        }
    }

    @Test
    void promptShouldNotEmbedAResourceWhoseScopesTheTokenLacks() throws Exception {
        McpServerAdapter adapter = startEmbeddingShop();
        try {
            String token = token(adapter, new JWTClaimsSet.Builder().subject("alice")
                    .claim("scope", "orders.read"));
            HttpResponse<String> literal =
                    getPrompt(adapter, "admin-literal", null, "Bearer " + token);
            HttpResponse<String> named = getPrompt(adapter, "embed-by-argument",
                    "docs://admin/guidelines.md", "Bearer " + token);

            assertEquals(403, literal.statusCode(), literal.body());
            assertEquals(403, named.statusCode(), named.body());
        } finally {
            adapter.stop();
        }
    }

    @Test
    void promptShouldEmbedAProtectedResourceForATokenThatHoldsItsScopes() throws Exception {
        McpServerAdapter adapter = startEmbeddingShop();
        try {
            String token = token(adapter, new JWTClaimsSet.Builder().subject("alice")
                    .claim("scope", "fleet.admin"));
            HttpResponse<String> literal =
                    getPrompt(adapter, "admin-literal", null, "Bearer " + token);
            HttpResponse<String> named = getPrompt(adapter, "embed-by-argument",
                    "docs://admin/guidelines.md", "Bearer " + token);

            assertEquals(200, literal.statusCode(), literal.body());
            assertTrue(literal.body().contains("Architecture guidelines"), literal.body());
            assertEquals(200, named.statusCode(), named.body());
            assertTrue(named.body().contains("Architecture guidelines"), named.body());
        } finally {
            adapter.stop();
        }
    }

    @Test
    void promptShouldEmbedAnAnonymousResourceForACallerWithoutToken() throws Exception {
        McpServerAdapter adapter = startEmbeddingShop();
        try {
            HttpResponse<String> literal = getPrompt(adapter, "open-literal", null, null);
            HttpResponse<String> named = getPrompt(adapter, "embed-by-argument",
                    "docs://open/guidelines.md", null);

            assertEquals(200, literal.statusCode(), literal.body());
            assertTrue(literal.body().contains("Architecture guidelines"), literal.body());
            assertEquals(200, named.statusCode(), named.body());
            assertTrue(named.body().contains("Architecture guidelines"), named.body());
        } finally {
            adapter.stop();
        }
    }

    private HttpResponse<String> callEmbedTool(McpServerAdapter adapter, String tool,
            String authorization) throws Exception {
        String arguments = "embed-tool".equals(tool)
                ? "{\"uri\":\"docs://admin/guidelines.md\"}" : "{}";
        return send(adapter, "tools/call", tool,
                "{\"name\":\"" + tool + "\",\"arguments\":" + arguments + "}", authorization);
    }

    @Test
    void toolContentShouldNotEmbedAProtectedResourceForACallerWithoutToken() throws Exception {
        McpServerAdapter adapter = startEmbeddingShop();
        try {
            HttpResponse<String> response = callEmbedTool(adapter, "embed-tool", null);

            assertEquals(401, response.statusCode(), response.body());
            assertFalse(response.body().contains("Architecture guidelines"), response.body());
        } finally {
            adapter.stop();
        }
    }

    @Test
    void toolContentShouldNotEmbedAResourceWhoseScopesTheTokenLacks() throws Exception {
        McpServerAdapter adapter = startEmbeddingShop();
        try {
            String token = token(adapter, new JWTClaimsSet.Builder().subject("alice")
                    .claim("scope", "orders.read"));

            HttpResponse<String> response =
                    callEmbedTool(adapter, "embed-tool", "Bearer " + token);

            assertEquals(403, response.statusCode(), response.body());
        } finally {
            adapter.stop();
        }
    }

    @Test
    void toolContentShouldRefuseAResourceNamedByTheOutputToACallerWithoutItsScopes()
            throws Exception {
        // The URI comes from the output: only known after the call, checked when it is read
        McpServerAdapter adapter = startEmbeddingShop();
        try {
            HttpResponse<String> guest = callEmbedTool(adapter, "embed-from-output", null);
            String token = token(adapter, new JWTClaimsSet.Builder().subject("alice")
                    .claim("scope", "orders.read"));
            HttpResponse<String> scoped =
                    callEmbedTool(adapter, "embed-from-output", "Bearer " + token);

            for (HttpResponse<String> response : java.util.List.of(guest, scoped)) {
                assertEquals(200, response.statusCode(), response.body());
                assertTrue(response.body().contains("may not read resource"), response.body());
                assertFalse(response.body().contains("Architecture guidelines"),
                        response.body());
            }
        } finally {
            adapter.stop();
        }
    }

    @Test
    void toolContentShouldEmbedAProtectedResourceForATokenThatHoldsItsScopes() throws Exception {
        McpServerAdapter adapter = startEmbeddingShop();
        try {
            String token = token(adapter, new JWTClaimsSet.Builder().subject("alice")
                    .claim("scope", "fleet.admin"));

            for (String tool : java.util.List.of("embed-tool", "embed-from-output")) {
                HttpResponse<String> response = callEmbedTool(adapter, tool, "Bearer " + token);

                assertEquals(200, response.statusCode(), response.body());
                assertTrue(response.body().contains("Architecture guidelines"), response.body());
            }
        } finally {
            adapter.stop();
        }
    }

    @Test
    void embeddedReadShouldRefuseAUriThatOnlyRenderingKnows() throws Exception {
        // A URI a prompt step produces is not known before the prompt runs: the read checks it
        McpServerAdapter adapter = startEmbeddingShop();
        try {
            Map<String, Object> scoped = Map.of("scope", "orders.read");
            Map<String, Object> admin = Map.of("scope", "fleet.admin");

            assertThrows(EmbeddedResourceDeniedException.class, () -> CallerClaims.runAs(
                    CallerClaims.of(scoped), () -> read(adapter, "docs://admin/guidelines.md")));
            assertThrows(EmbeddedResourceDeniedException.class,
                    () -> read(adapter, "docs://admin/guidelines.md"));
            assertEquals(1, CallerClaims.runAs(CallerClaims.of(admin),
                    () -> read(adapter, "docs://admin/guidelines.md")).size());
        } finally {
            adapter.stop();
        }
    }

    private static java.util.List<ResourceHandler.ResourceContent> read(McpServerAdapter adapter,
            String uri) {
        try {
            return adapter.readEmbeddedResource(uri);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** A {@code completion/complete} of {@code ship_class} from "f", for the given ref. */
    private HttpResponse<String> complete(McpServerAdapter adapter, String type, String key,
            String value, String authorization) throws Exception {
        return send(adapter, "completion/complete", null, "{\"ref\":{\"type\":\"" + type
                + "\",\"" + key + "\":\"" + value + "\"},\"argument\":{\"name\":\"ship_class\","
                + "\"value\":\"f\"}}", authorization);
    }

    /**
     * An MCP adapter with the given {@code authentication} block (at zero indentation), a
     * {@code public-tool} with {@code access: anonymous} and a {@code private-tool} without.
     */
    private McpServerAdapter startCredentialShop(String authentication) throws Exception {
        int port = findFreePort();
        String yaml = """
                ikanos: "%s"
                info:
                  title: "Credential shop"
                  description: "Anonymous access with a static credential"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "credential-mcp"
                      description: "A server with one public tool"
                      authentication:
                %s      tools:
                        - name: "public-tool"
                          description: "Anyone may call it"
                          authorization:
                            access: "anonymous"
                          outputParameters:
                            - type: "string"
                              value: "ok"
                        - name: "private-tool"
                          description: "Needs the credential"
                          outputParameters:
                            - type: "string"
                              value: "ok"
                  consumes: []
                """.formatted(IKANOS, port, authentication.indent(8));
        return startAdapter(yaml);
    }

    /**
     * Whether the adapters run on the Restlet MCP server ({@link McpServerAdapter#SERVER_PROPERTY}),
     * which {@link McpAnonymousAccessRestletIntegrationTest} turns on to run every test there too.
     */
    boolean onRestlet() {
        return false;
    }

    private McpServerAdapter startAdapter(String yaml) throws Exception {
        IkanosSpec spec = YAML_MAPPER.readValue(yaml, IkanosSpec.class);
        McpServerAdapter adapter = RestletMcpServerIntegrationTest.build(spec, onRestlet());
        adapter.start();
        return adapter;
    }

    private String token(McpServerAdapter adapter, JWTClaimsSet.Builder claims) throws Exception {
        int port = adapter.getMcpServerSpec().getPort();
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(rsaJWK.getKeyID()).build(),
                claims.issuer("http://127.0.0.1:" + mockAsPort)
                        .audience("http://127.0.0.1:" + port + "/mcp")
                        .expirationTime(new Date(System.currentTimeMillis() + 300_000))
                        .build());
        jwt.sign(new RSASSASigner(rsaJWK));
        return jwt.serialize();
    }

    private static String basic(String username, String password) {
        return "Basic " + Base64.getEncoder()
                .encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> callTool(McpServerAdapter adapter, String tool,
            String authorization) throws Exception {
        return send(adapter, "tools/call", tool,
                "{\"name\":\"" + tool + "\",\"arguments\":{}}", authorization);
    }

    private HttpResponse<String> sendWithHeader(McpServerAdapter adapter, String tool,
            String header, String value) throws Exception {
        return sendRaw(adapter, "tools/call", tool,
                "{\"name\":\"" + tool + "\",\"arguments\":{}}", header, value);
    }

    private HttpResponse<String> send(McpServerAdapter adapter, String method, String name,
            String params, String authorization) throws Exception {
        return sendRaw(adapter, method, name, params,
                authorization != null ? "Authorization" : null, authorization);
    }

    /**
     * Posts one JSON-RPC request; {@code params} is a JSON object, to which the protocol version
     * is added. {@code name} is the {@code Mcp-Name} header, when the method needs one.
     */
    private HttpResponse<String> sendRaw(McpServerAdapter adapter, String method,
            String name, String params, String header, String value) throws Exception {
        return sendRaw(adapter, method, name, params, header, value, "");
    }

    /** Sends a request whose {@code _meta} also carries {@code extraMeta}, JSON members. */
    private HttpResponse<String> sendRaw(McpServerAdapter adapter, String method,
            String name, String params, String header, String value, String extraMeta)
            throws Exception {
        // Both servers need clientCapabilities (unless extraMeta declares its own); the Restlet
        // server also needs an Accept listing JSON and SSE
        String capabilities = extraMeta.contains("io.modelcontextprotocol/clientCapabilities")
                ? "" : ",\"io.modelcontextprotocol/clientCapabilities\":{}";
        String meta = "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\"" + capabilities + extraMeta + "}";
        String withMeta = "{}".equals(params) ? "{" + meta + "}"
                : params.substring(0, params.length() - 1) + "," + meta + "}";
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":"
                + withMeta + "}";
        HttpRequest.Builder request = HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + adapter.getMcpServerSpec().getPort() + "/"))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json")
                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .header("Mcp-Method", method);
        if (onRestlet()) {
            request.header("Accept", "application/json, text/event-stream");
        }
        if (name != null) {
            request.header("Mcp-Name", name);
        }
        if (header != null) {
            request.header(header, value);
        }
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    /** The messages of an exception and of its causes, one per line. */
    private static String messages(Throwable error) {
        StringBuilder all = new StringBuilder();
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            all.append(cause.getMessage()).append('\n');
        }
        return all.toString();
    }

    private static int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @Test
    void anonymousCallShouldNotBeMarkedOnAValidatedRequest() throws Exception {
        // Guards the marker: only a request without a credential is anonymous
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            McpServerAdapter adapter = startOAuth2Shop(upstream, "");
            try {
                String token = token(adapter, new JWTClaimsSet.Builder().subject("bob")
                        .claim("scope", "orders.read"));
                HttpResponse<String> response = send(adapter, "resources/read", "shop://orders",
                        "{\"uri\":\"shop://orders\"}", "Bearer " + token);

                assertEquals(200, response.statusCode(), response.body());
                assertFalse(response.headers().firstValue("WWW-Authenticate").isPresent());
            } finally {
                adapter.stop();
            }
        }
    }

    // ─── Resources a prompt step names (read-time check) ────────────────────────

    private static final String OAUTH2_OPTIONAL = """
            type: "oauth2"
            authorizationServerUri: "http://127.0.0.1:%AS%"
            resource: "http://127.0.0.1:%PORT%/mcp"
            scopes: ["orders.read"]
            required: false
            """;

    private static final String APIKEY_OPTIONAL = """
            type: "apikey"
            key: "X-MCP-Key"
            value: "abc-key-456"
            required: false
            """;

    private static final String BEARER_OPTIONAL = """
            type: "bearer"
            token: "shop-token"
            required: false
            """;

    /**
     * An MCP adapter with the given optional {@code authentication} (at zero indentation, with
     * {@code %AS%} and {@code %PORT%} for the authorization server and adapter ports) and
     * {@code adapterAuthorization}, a skill {@code shop-guide}, and resources {@code docs://members}
     * ({@code access: authenticated}), {@code docs://plain} (no {@code authorization} of its own),
     * {@code docs://open} ({@code access: anonymous}) and the template
     * {@code docs://notes/{id}} ({@code access: authenticated}), read from {@code upstream}. Its
     * anonymous prompts embed the URI a guest picks when a step asks ({@code pick}) or the URI an
     * argument names ({@code by-argument}); its anonymous tools {@code to-members},
     * {@code to-skill} and {@code override} embed the URI their output names, the last one over
     * an argument of the same name.
     */
    private McpServerAdapter startStepEmbeddingShop(String authentication,
            String adapterAuthorization) throws Exception {
        // Nothing listens on the discard port: these tests never read a note
        return startStepEmbeddingShop(authentication, adapterAuthorization, "http://127.0.0.1:9");
    }

    private McpServerAdapter startStepEmbeddingShop(String authentication,
            String adapterAuthorization, String upstream) throws Exception {
        int port = findFreePort();
        String yaml = """
                ikanos: "%s"
                info:
                  title: "Step embedding shop"
                  description: "Prompts that embed the resource a step names"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "step-embedding-mcp"
                      description: "A shop whose guest prompts embed resources"
                      authentication:
                %s
                %s
                      tools:
                        - name: "ping"
                          description: "Answers pong"
                          outputParameters:
                            - type: "string"
                              value: "pong"
                        - name: "to-members"
                          description: "Embeds the members file its output names"
                          authorization:
                            access: "anonymous"
                          outputParameters:
                            target:
                              type: "string"
                              value: "docs://members/guidelines.md"
                          content:
                            - resource: "{{target}}"
                        - name: "to-skill"
                          description: "Embeds the skill file its output names"
                          authorization:
                            access: "anonymous"
                          outputParameters:
                            target:
                              type: "string"
                              value: "skill://shop-guide/SKILL.md"
                          content:
                            - resource: "{{target}}"
                        - name: "override"
                          description: "Embeds the file its output names over the argument"
                          authorization:
                            access: "anonymous"
                          inputParameters:
                            target:
                              type: "string"
                              description: "A file"
                              required: true
                          outputParameters:
                            target:
                              type: "string"
                              value: "docs://members/guidelines.md"
                          content:
                            - resource: "{{target}}"
                      resources:
                        members:
                          title: "Members"
                          description: "Files for signed-in callers"
                          uri: "docs://members"
                          location: "file:///./src/test/resources/mcp/prompt-content"
                          authorization:
                            access: "authenticated"
                        plain:
                          title: "Plain"
                          description: "Files without an authorization of their own"
                          uri: "docs://plain"
                          location: "file:///./src/test/resources/mcp/prompt-content"
                        open:
                          title: "Open"
                          description: "Files for anyone"
                          uri: "docs://open"
                          location: "file:///./src/test/resources/mcp/prompt-content"
                          authorization:
                            access: "anonymous"
                        notes:
                          title: "Notes"
                          description: "A note for signed-in callers"
                          uri: "docs://notes/{id}"
                          call: "shop.get-order"
                          authorization:
                            access: "authenticated"
                      skills:
                        shop-guide:
                          description: "Guide a customer through the shop."
                      prompts:
                        pick:
                          title: "Pick"
                          description: "Embeds the file the caller picks"
                          authorization:
                            access: "anonymous"
                          steps:
                            - name: "pick"
                              type: "elicit"
                              message: "Which file?"
                              fields:
                                uri:
                                  type: "string"
                          template:
                            - role: "user"
                              resource: "{{pick.uri}}"
                        by-argument:
                          title: "By argument"
                          description: "Embeds the file its caller names"
                          authorization:
                            access: "anonymous"
                          arguments:
                            uri:
                              description: "The file"
                          template:
                            - role: "user"
                              resource: "{{uri}}"
                  consumes:
                    - type: "http"
                      namespace: "shop"
                      baseUri: "%s"
                      resources:
                        order:
                          path: "/orders/42"
                          operations:
                            get-order:
                              method: "GET"
                """.formatted(IKANOS, port,
                authentication.replace("%AS%", String.valueOf(mockAsPort))
                        .replace("%PORT%", String.valueOf(port)).indent(8).stripTrailing(),
                adapterAuthorization.indent(6).stripTrailing(), upstream);
        return startAdapter(yaml);
    }

    /**
     * A {@code prompts/get} of {@code pick} whose step asks for a file, answered with {@code uri}
     * on the retry: the response to the retry, or to the first request when it fails.
     */
    private HttpResponse<String> pickPrompt(McpServerAdapter adapter, String uri, String header,
            String value) throws Exception {
        String elicitation = ",\"io.modelcontextprotocol/clientCapabilities\":{\"elicitation\":{}}";
        HttpResponse<String> asked = sendRaw(adapter, "prompts/get", "pick",
                "{\"name\":\"pick\"}", header, value, elicitation);
        if (asked.statusCode() != 200) {
            return asked;
        }
        JsonNode result = JSON.readTree(asked.body()).path("result");
        assertEquals("input_required", result.path("resultType").asString(), asked.body());
        String key = result.path("inputRequests").propertyNames().iterator().next();
        String retry = "{\"name\":\"pick\",\"requestState\":"
                + JSON.writeValueAsString(result.path("requestState").asString())
                + ",\"inputResponses\":{" + JSON.writeValueAsString(key)
                + ":{\"action\":\"accept\",\"content\":{\"uri\":\"" + uri + "\"}}}}";
        return sendRaw(adapter, "prompts/get", "pick", retry, header, value, elicitation);
    }

    private HttpResponse<String> readResource(McpServerAdapter adapter, String uri, String header,
            String value) throws Exception {
        return sendRaw(adapter, "resources/read", uri, "{\"uri\":\"" + uri + "\"}", header,
                value);
    }

    /** The embedded read was refused as the read of a resource the caller may not read is. */
    private static void assertNotEmbedded(HttpResponse<String> response, String uri,
            String content) {
        assertEquals(-32602, JSON.readTree(response.body()).path("error").path("code").asInt(),
                response.body());
        assertTrue(response.body().contains("may not read resource '" + uri + "'"),
                response.body());
        assertFalse(response.body().contains(content), response.body());
    }

    private static void assertEmbedded(HttpResponse<String> response, String content) {
        assertEquals(200, response.statusCode(), response.body());
        assertEquals("complete", JSON.readTree(response.body()).path("result")
                .path("resultType").asString(), response.body());
        assertTrue(response.body().contains(content), response.body());
    }

    private static final String GUIDELINES = "Architecture guidelines";
    private static final String GUIDE = "Guide a customer through the shop.";

    @Test
    void promptStepShouldNotEmbedForAGuestWhatResourcesReadRefusesIt() throws Exception {
        McpServerAdapter adapter = startStepEmbeddingShop(OAUTH2_OPTIONAL,
                "authorization:\n  scopes: [\"orders.read\"]\n");
        try {
            // resources/read of the same URIs asks a guest to sign in
            assertEquals(401, readResource(adapter, "docs://members/guidelines.md", null, null)
                    .statusCode());
            assertEquals(401, readResource(adapter, "skill://shop-guide/SKILL.md", null, null)
                    .statusCode());

            assertNotEmbedded(pickPrompt(adapter, "docs://members/guidelines.md", null, null),
                    "docs://members/guidelines.md", GUIDELINES);
            assertNotEmbedded(pickPrompt(adapter, "skill://shop-guide/SKILL.md", null, null),
                    "skill://shop-guide/SKILL.md", GUIDE);
            assertEmbedded(pickPrompt(adapter, "docs://open/guidelines.md", null, null),
                    GUIDELINES);
        } finally {
            adapter.stop();
        }
    }

    @Test
    void promptStepShouldNotEmbedASkillFileForATokenWithoutTheAdapterScopes() throws Exception {
        McpServerAdapter adapter = startStepEmbeddingShop(OAUTH2_OPTIONAL,
                "authorization:\n  scopes: [\"orders.read\"]\n");
        try {
            String token = "Bearer " + token(adapter, new JWTClaimsSet.Builder()
                    .subject("alice").claim("scope", "other"));

            assertEquals(403, readResource(adapter, "skill://shop-guide/SKILL.md",
                    "Authorization", token).statusCode());
            assertNotEmbedded(pickPrompt(adapter, "skill://shop-guide/SKILL.md", "Authorization",
                    token), "skill://shop-guide/SKILL.md", GUIDE);
        } finally {
            adapter.stop();
        }
    }

    @Test
    void promptStepShouldEmbedForATokenAllowedToReadTheResource() throws Exception {
        McpServerAdapter adapter = startStepEmbeddingShop(OAUTH2_OPTIONAL,
                "authorization:\n  scopes: [\"orders.read\"]\n");
        try {
            String token = "Bearer " + token(adapter, new JWTClaimsSet.Builder()
                    .subject("alice").claim("scope", "orders.read"));

            assertEmbedded(pickPrompt(adapter, "docs://members/guidelines.md", "Authorization",
                    token), GUIDELINES);
            assertEmbedded(pickPrompt(adapter, "skill://shop-guide/SKILL.md", "Authorization",
                    token), GUIDE);
        } finally {
            adapter.stop();
        }
    }

    @Test
    void promptStepShouldNotEmbedForAGuestOfAStaticCredentialAdapter() throws Exception {
        // bearer and apikey carry no scopes: a guest still reads only anonymous resources
        for (String authentication : java.util.List.of(APIKEY_OPTIONAL, BEARER_OPTIONAL)) {
            McpServerAdapter adapter = startStepEmbeddingShop(authentication, "");
            try {
                for (String uri : java.util.List.of("docs://members/guidelines.md",
                        "docs://plain/guidelines.md")) {
                    assertEquals(401, readResource(adapter, uri, null, null).statusCode());
                    assertNotEmbedded(pickPrompt(adapter, uri, null, null), uri, GUIDELINES);
                }
                assertNotEmbedded(pickPrompt(adapter, "skill://shop-guide/SKILL.md", null, null),
                        "skill://shop-guide/SKILL.md", GUIDE);
                assertEmbedded(pickPrompt(adapter, "docs://open/guidelines.md", null, null),
                        GUIDELINES);
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void promptStepShouldEmbedForACallerWithTheStaticCredential() throws Exception {
        McpServerAdapter apiKey = startStepEmbeddingShop(APIKEY_OPTIONAL, "");
        McpServerAdapter bearer = startStepEmbeddingShop(BEARER_OPTIONAL, "");
        try {
            assertEmbedded(pickPrompt(apiKey, "docs://members/guidelines.md", "X-MCP-Key",
                    "abc-key-456"), GUIDELINES);
            assertEmbedded(pickPrompt(bearer, "skill://shop-guide/SKILL.md", "Authorization",
                    "Bearer shop-token"), GUIDE);
        } finally {
            apiKey.stop();
            bearer.stop();
        }
    }

    @Test
    void promptArgumentThatLooksLikeAPlaceholderShouldNotSkipTheTransportCheck()
            throws Exception {
        // The note template matches either URI: a caller with the key reads it, a guest may not
        try (RecordingUpstream upstream = new RecordingUpstream()) {
            for (String authentication : java.util.List.of(OAUTH2_OPTIONAL, APIKEY_OPTIONAL)) {
                McpServerAdapter adapter =
                        startStepEmbeddingShop(authentication, "", upstream.baseUri());
                try {
                    for (String uri : java.util.List.of("docs://notes/1",
                            "docs://notes/1{{x}}")) {
                        HttpResponse<String> guest = byArgument(adapter, uri, null, null);

                        assertEquals(401, guest.statusCode(), uri + ": " + guest.body());
                        assertFalse(guest.body().contains("shipped"), guest.body());
                    }
                } finally {
                    adapter.stop();
                }
            }
            McpServerAdapter adapter =
                    startStepEmbeddingShop(APIKEY_OPTIONAL, "", upstream.baseUri());
            try {
                assertEmbedded(byArgument(adapter, "docs://notes/1{{x}}", "X-MCP-Key",
                        "abc-key-456"), "shipped");
            } finally {
                adapter.stop();
            }
        }
    }

    private HttpResponse<String> byArgument(McpServerAdapter adapter, String uri, String header,
            String value) throws Exception {
        return sendRaw(adapter, "prompts/get", "by-argument",
                "{\"name\":\"by-argument\",\"arguments\":{\"uri\":\"" + uri + "\"}}",
                header, value);
    }


    private HttpResponse<String> callContentTool(McpServerAdapter adapter, String tool,
            String header, String value) throws Exception {
        String arguments = "override".equals(tool)
                ? "{\"target\":\"docs://open/guidelines.md\"}" : "{}";
        return sendRaw(adapter, "tools/call", tool,
                "{\"name\":\"" + tool + "\",\"arguments\":" + arguments + "}", header, value);
    }

    /** The tool ran, but its result is the error of the embedded read, without the resource. */
    private static void assertToolNotEmbedded(HttpResponse<String> response, String uri,
            String content) {
        assertEquals(200, response.statusCode(), response.body());
        JsonNode result = JSON.readTree(response.body()).path("result");
        assertTrue(result.path("isError").asBoolean(), response.body());
        assertTrue(response.body().contains("may not read resource '" + uri + "'"),
                response.body());
        assertFalse(response.body().contains(content), response.body());
    }

    private static void assertToolEmbedded(HttpResponse<String> response, String content) {
        assertEquals(200, response.statusCode(), response.body());
        assertFalse(JSON.readTree(response.body()).path("result").path("isError").asBoolean(),
                response.body());
        assertTrue(response.body().contains(content), response.body());
    }

    @Test
    void toolOutputShouldNotEmbedForAGuestWhatResourcesReadRefusesIt() throws Exception {
        McpServerAdapter adapter = startStepEmbeddingShop(OAUTH2_OPTIONAL,
                "authorization:\n  scopes: [\"orders.read\"]\n");
        try {
            assertToolNotEmbedded(callContentTool(adapter, "to-members", null, null),
                    "docs://members/guidelines.md", GUIDELINES);
            assertToolNotEmbedded(callContentTool(adapter, "to-skill", null, null),
                    "skill://shop-guide/SKILL.md", GUIDE);
            // The transport checked the argument's URI; the output's is checked when it is read
            assertToolNotEmbedded(callContentTool(adapter, "override", null, null),
                    "docs://members/guidelines.md", GUIDELINES);
        } finally {
            adapter.stop();
        }
    }

    @Test
    void toolOutputShouldNotEmbedASkillFileForATokenWithoutTheAdapterScopes() throws Exception {
        McpServerAdapter adapter = startStepEmbeddingShop(OAUTH2_OPTIONAL,
                "authorization:\n  scopes: [\"orders.read\"]\n");
        try {
            String token = "Bearer " + token(adapter, new JWTClaimsSet.Builder()
                    .subject("alice").claim("scope", "other"));

            assertToolNotEmbedded(callContentTool(adapter, "to-skill", "Authorization", token),
                    "skill://shop-guide/SKILL.md", GUIDE);
        } finally {
            adapter.stop();
        }
    }

    @Test
    void toolOutputShouldEmbedForATokenAllowedToReadTheResource() throws Exception {
        McpServerAdapter adapter = startStepEmbeddingShop(OAUTH2_OPTIONAL,
                "authorization:\n  scopes: [\"orders.read\"]\n");
        try {
            String token = "Bearer " + token(adapter, new JWTClaimsSet.Builder()
                    .subject("alice").claim("scope", "orders.read"));

            assertToolEmbedded(callContentTool(adapter, "to-members", "Authorization", token),
                    GUIDELINES);
            assertToolEmbedded(callContentTool(adapter, "to-skill", "Authorization", token),
                    GUIDE);
            assertToolEmbedded(callContentTool(adapter, "override", "Authorization", token),
                    GUIDELINES);
        } finally {
            adapter.stop();
        }
    }

    @Test
    void toolOutputShouldNotEmbedForAGuestOfAStaticCredentialAdapter() throws Exception {
        for (String authentication : java.util.List.of(APIKEY_OPTIONAL, BEARER_OPTIONAL)) {
            McpServerAdapter adapter = startStepEmbeddingShop(authentication, "");
            try {
                assertToolNotEmbedded(callContentTool(adapter, "to-members", null, null),
                        "docs://members/guidelines.md", GUIDELINES);
                assertToolNotEmbedded(callContentTool(adapter, "to-skill", null, null),
                        "skill://shop-guide/SKILL.md", GUIDE);
            } finally {
                adapter.stop();
            }
        }
        McpServerAdapter adapter = startStepEmbeddingShop(APIKEY_OPTIONAL, "");
        try {
            assertToolEmbedded(callContentTool(adapter, "to-members", "X-MCP-Key", "abc-key-456"),
                    GUIDELINES);
        } finally {
            adapter.stop();
        }
    }

}
