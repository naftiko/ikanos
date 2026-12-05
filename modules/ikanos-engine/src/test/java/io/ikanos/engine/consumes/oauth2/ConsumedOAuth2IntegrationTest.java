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
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.restlet.Application;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.Form;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.routing.Router;
import org.restlet.routing.Template;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.ProtocolDispatcher;
import io.ikanos.engine.exposes.mcp.ToolHandler;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.modelcontextprotocol.spec.McpSchema;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A capability whose consumed HTTP adapter uses {@code oauth2} client credentials (#260), against
 * an in-process token endpoint and API: the token is fetched once and sent as a bearer token by
 * declared calls, forward mode and MCP tools, and a token endpoint that fails answers {@code 503}
 * with {@code Retry-After} (REST) or an error result (MCP) without calling the API.
 */
class ConsumedOAuth2IntegrationTest {

    private static final String SECRET = "integration-secret";

    @TempDir
    Path tempDir;

    private final List<Form> tokenRequests = new CopyOnWriteArrayList<>();
    private final List<String> apiAuthorizations = new CopyOnWriteArrayList<>();
    private final AtomicInteger tokenStatus = new AtomicInteger(200);

    private Component upstream;
    private int upstreamPort;
    private int restPort;
    private Capability capability;

    @BeforeEach
    void startUpstream() throws Exception {
        upstreamPort = freePort();
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, upstreamPort);
        upstream.getDefaultHost().attach(new Application() {
            @Override
            public Restlet createInboundRoot() {
                Router router = new Router(getContext());
                router.setDefaultMatchingMode(Template.MODE_STARTS_WITH);
                router.attach("/oauth2/token", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        tokenRequests.add(new Form(request.getEntity()));
                        if (tokenStatus.get() != 200) {
                            response.setStatus(Status.valueOf(tokenStatus.get()));
                            return;
                        }
                        response.setEntity("{\"access_token\":\"tok-" + tokenRequests.size()
                                + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}",
                                MediaType.APPLICATION_JSON);
                    }
                });
                router.attach("/api/accounts", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        String authorization =
                                request.getHeaders().getFirstValue("Authorization", true);
                        apiAuthorizations.add(String.valueOf(authorization));
                        if (authorization == null || !authorization.startsWith("Bearer tok-")) {
                            response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
                            return;
                        }
                        response.setEntity("[{\"id\":\"a1\"}]", MediaType.APPLICATION_JSON);
                    }
                });
                return router;
            }
        });
        upstream.start();
    }

    @AfterEach
    void stop() throws Exception {
        if (capability != null) {
            capability.stop();
        }
        upstream.stop();
    }

    private void startCapability() throws Exception {
        restPort = freePort();
        Path secrets = tempDir.resolve("secrets.yaml");
        Files.writeString(secrets, "crm-client-id: \"crm-client\"\ncrm-client-secret: \""
                + SECRET + "\"\n");
        String yaml = """
                ikanos: "%s"
                capability:
                  binds:
                    - namespace: "secrets"
                      location: "%s"
                      keys:
                        CRM_CLIENT_ID: "crm-client-id"
                        CRM_CLIENT_SECRET: "crm-client-secret"
                  exposes:
                    - type: "rest"
                      address: "localhost"
                      port: %d
                      namespace: "api"
                      resources:
                        - path: "/accounts"
                          operations:
                            - method: "GET"
                              name: "list-accounts"
                              call: "crm.list-accounts"
                        - path: "/raw/{{path}}"
                          forward:
                            targetNamespace: "crm"
                    - type: "mcp"
                      port: %d
                      namespace: "assistant"
                      tools:
                        list-accounts:
                          description: "List accounts"
                          call: "crm.list-accounts"
                      resources:
                        accounts:
                          uri: "crm://accounts"
                          description: "Accounts"
                          call: "crm.list-accounts"
                        accounts-steps:
                          uri: "crm://accounts/steps"
                          description: "Accounts, through steps"
                          steps:
                            - type: call
                              name: fetch
                              what: "crm.list-accounts"
                  consumes:
                    - type: "http"
                      namespace: "crm"
                      baseUri: "http://localhost:%d"
                      authentication:
                        type: "oauth2"
                        grant: "clientCredentials"
                        tokenEndpoint: "http://localhost:%d/oauth2/token"
                        clientId: "{{CRM_CLIENT_ID}}"
                        clientAuthentication: "clientSecretPost"
                        clientSecret: "{{CRM_CLIENT_SECRET}}"
                        scopes: [ "crm.read" ]
                      resources:
                        accounts:
                          path: "/api/accounts"
                          operations:
                            list-accounts:
                              method: "GET"
                """.formatted(VersionHelper.getSchemaVersion(), secrets.toUri(), restPort,
                freePort(), upstreamPort, upstreamPort);
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);
        capability = new Capability(spec);
        capability.start();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + restPort + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void declaredCallShouldSendTheFetchedTokenAndReuseIt() throws Exception {
        startCapability();

        HttpResponse<String> first = get("/accounts");
        HttpResponse<String> second = get("/accounts");

        assertEquals(200, first.statusCode(), first.body());
        assertEquals(200, second.statusCode(), second.body());
        assertEquals(List.of("Bearer tok-1", "Bearer tok-1"), apiAuthorizations);
        assertEquals(1, tokenRequests.size());
        Form form = tokenRequests.get(0);
        assertEquals("client_credentials", form.getFirstValue("grant_type"));
        assertEquals("crm-client", form.getFirstValue("client_id"));
        assertEquals(SECRET, form.getFirstValue("client_secret"));
        assertEquals("crm.read", form.getFirstValue("scope"));
    }

    @Test
    void forwardModeShouldSendTheFetchedToken() throws Exception {
        startCapability();

        HttpResponse<String> response = get("/raw/api/accounts");

        assertEquals(200, response.statusCode(), response.body());
        assertEquals(List.of("Bearer tok-1"), apiAuthorizations);
    }

    @Test
    void tokenEndpointFailureShouldAnswer503WithRetryAfterWithoutCallingTheApi()
            throws Exception {
        tokenStatus.set(500);
        startCapability();

        HttpResponse<String> response = get("/accounts");

        assertEquals(503, response.statusCode(), response.body());
        assertTrue(response.headers().firstValue("Retry-After").isPresent(),
                response.headers().map().toString());
        assertTrue(response.body().contains("Could not get an access token for 'crm'"),
                response.body());
        assertFalse(response.body().contains(SECRET), response.body());
        assertTrue(apiAuthorizations.isEmpty(), "The API must not be called without a token");
    }

    @Test
    void forwardModeShouldAnswer503WhenNoTokenCanBeObtained() throws Exception {
        tokenStatus.set(401);
        startCapability();

        HttpResponse<String> response = get("/raw/api/accounts");

        assertEquals(503, response.statusCode(), response.body());
        assertTrue(apiAuthorizations.isEmpty());
    }

    @Test
    void mcpToolShouldSendTheTokenAndReportAFailureAsAnErrorResult() throws Exception {
        startCapability();
        McpServerSpec mcp = (McpServerSpec) capability.getSpec().getCapability().getExposes()
                .get(1);
        ToolHandler handler = new ToolHandler(capability, mcp.getTools());

        McpSchema.CallToolResult ok = handler.handleToolCall("list-accounts", Map.of());
        assertFalse(Boolean.TRUE.equals(ok.isError()), ok.toString());
        assertEquals(List.of("Bearer tok-1"), apiAuthorizations);

        // A fresh capability whose token endpoint refuses the client
        capability.stop();
        tokenRequests.clear();
        apiAuthorizations.clear();
        tokenStatus.set(400);
        startCapability();
        mcp = (McpServerSpec) capability.getSpec().getCapability().getExposes().get(1);
        handler = new ToolHandler(capability, mcp.getTools());

        McpSchema.CallToolResult failed = handler.handleToolCall("list-accounts", Map.of());
        assertTrue(Boolean.TRUE.equals(failed.isError()), failed.toString());
        String text = ((McpSchema.TextContent) failed.content().get(0)).text();
        assertTrue(text.contains("Could not get an access token for 'crm'"), text);
        assertTrue(apiAuthorizations.isEmpty());
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private JsonNode readResource(String uri) {
        McpServerAdapter mcp = (McpServerAdapter) capability.getServerAdapters().get(1);
        ObjectNode request = IkanosMappers.json().createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", "resources/read");
        ObjectNode params = request.putObject("params");
        params.put("uri", uri);
        ((ObjectNode) params.putObject("_meta").set("io.modelcontextprotocol/clientCapabilities", params.objectNode())).put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        return new ProtocolDispatcher(mcp).dispatch(request).responseBody();
    }

    @ParameterizedTest
    @ValueSource(strings = {"crm://accounts", "crm://accounts/steps"})
    void mcpResourceShouldReportAMissingTokenNeitherAsInvalidParamsNorAsUpstream(String uri)
            throws Exception {
        tokenStatus.set(503);
        startCapability();

        JsonNode response = readResource(uri);

        assertEquals(-32603, response.path("error").path("code").asInt(), response.toString());
        String message = response.path("error").path("message").asString();
        assertTrue(message.contains("Could not get an access token for 'crm'"), message);
        assertTrue(apiAuthorizations.isEmpty());
    }

    @Test
    void mcpResourceShouldSendTheFetchedToken() throws Exception {
        startCapability();

        JsonNode response = readResource("crm://accounts");

        assertTrue(response.has("result"), response.toString());
        assertEquals(List.of("Bearer tok-1"), apiAuthorizations);
    }
}
