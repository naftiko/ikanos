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
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.restlet.data.Form;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.ToolHandler;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.modelcontextprotocol.spec.McpSchema;
import tools.jackson.databind.JsonNode;

/**
 * A consumed MCP adapter that declares only its client credentials (#1220): the authorization
 * server is found through the MCP server's Protected Resource Metadata, {@code resource} and the
 * scopes of its challenge are sent in the token request, and a {@code 403 insufficient_scope} ends
 * the call naming the scopes the server asked for, without a retry.
 */
class McpOAuth2DiscoveryIntegrationTest {

    private final List<Form> tokenRequests = new CopyOnWriteArrayList<>();
    private final List<String> mcpAuthorizations = new CopyOnWriteArrayList<>();
    private final AtomicInteger metadataFetches = new AtomicInteger();
    private volatile boolean requireMoreScope;

    private HttpServer upstream;
    private int upstreamPort;
    private Capability capability;

    @BeforeEach
    void start() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        upstreamPort = upstream.getAddress().getPort();
        String base = "http://localhost:" + upstreamPort;
        upstream.createContext("/.well-known/oauth-protected-resource", exchange -> {
            metadataFetches.incrementAndGet();
            reply(exchange, 200, "{\"resource\":\"" + base + "/mcp\","
                    + "\"authorization_servers\":[\"" + base + "\"],"
                    + "\"scopes_supported\":[\"crm.read\"]}", null);
        });
        upstream.createContext("/.well-known/oauth-authorization-server", exchange -> reply(
                exchange, 200, "{\"issuer\":\"" + base + "\","
                        + "\"token_endpoint\":\"" + base + "/oauth2/token\","
                        + "\"token_endpoint_auth_methods_supported\":[\"client_secret_post\"]}",
                null));
        upstream.createContext("/oauth2/token", exchange -> {
            tokenRequests.add(new Form(new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8)));
            reply(exchange, 200, "{\"access_token\":\"tok-" + tokenRequests.size()
                    + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}", null);
        });
        upstream.createContext("/mcp", exchange -> {
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            if (authorization == null) {
                reply(exchange, 401, "", "Bearer resource_metadata=\"" + base
                        + "/.well-known/oauth-protected-resource\", scope=\"crm.read\"");
                return;
            }
            mcpAuthorizations.add(authorization);
            JsonNode rpc = IkanosMappers.json().readTree(
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String method = rpc.path("method").asString();
            if (method.equals("tools/call") && requireMoreScope) {
                reply(exchange, 403, "", "Bearer error=\"insufficient_scope\","
                        + " scope=\"crm.read crm.admin\"");
                return;
            }
            String result = method.equals("tools/call")
                    ? "{\"content\":[{\"type\":\"text\",\"text\":\"{\\\"total\\\":1}\"}],"
                            + "\"structuredContent\":{\"total\":1}}"
                    : "{\"tools\":[{\"name\":\"get-invoice\","
                            + "\"inputSchema\":{\"type\":\"object\"}}]}";
            reply(exchange, 200, "{\"jsonrpc\":\"2.0\",\"id\":" + rpc.path("id")
                    + ",\"result\":" + result + "}", null);
        });
        upstream.start();

        String yaml = """
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "localhost"
                      port: %d
                      namespace: "assistant"
                      tools:
                        get-invoice:
                          description: "Retrieve one invoice"
                          call: "billing.get-invoice"
                  consumes:
                    - type: "mcp"
                      namespace: "billing"
                      endpoint: "http://localhost:%d/mcp"
                      authentication:
                        type: "oauth2"
                        grant: "clientCredentials"
                        clientId: "billing-client"
                        clientSecret: "billing-secret"
                      tools:
                        get-invoice:
                          description: "Retrieve one invoice"
                          hints: { readOnly: true }
                """.formatted(VersionHelper.getSchemaVersion(), freePort(), upstreamPort);
        capability = new Capability(IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class));
        capability.start();
    }

    @AfterEach
    void stop() throws Exception {
        capability.stop();
        upstream.stop(0);
    }

    private ToolHandler tools() {
        McpServerSpec mcp = (McpServerSpec) capability.getSpec().getCapability().getExposes()
                .get(0);
        return new ToolHandler(capability, mcp.getTools());
    }

    @Test
    void startUpShouldFindTheAuthorizationServerAndRequestResourceAndChallengedScope()
            throws Exception {
        assertEquals(1, tokenRequests.size(), "tools/list at start-up fetched the token");
        Form form = tokenRequests.get(0);
        assertEquals("http://localhost:" + upstreamPort + "/mcp", form.getFirstValue("resource"));
        assertEquals("crm.read", form.getFirstValue("scope"), "The challenge's scope");
        assertEquals("billing-client", form.getFirstValue("client_id"));
        assertEquals(List.of("Bearer tok-1"), mcpAuthorizations);
    }

    @Test
    void discoveryShouldRunOnceNoMatterHowManyCallsFollow() throws Exception {
        McpSchema.CallToolResult first = tools().handleToolCall("get-invoice", Map.of());
        McpSchema.CallToolResult second = tools().handleToolCall("get-invoice", Map.of());

        assertFalse(Boolean.TRUE.equals(first.isError()), first.toString());
        assertFalse(Boolean.TRUE.equals(second.isError()), second.toString());
        assertEquals(1, metadataFetches.get());
        assertEquals(1, tokenRequests.size(), "One token, shared");
    }

    @Test
    void insufficientScopeShouldEndTheCallNamingTheScopesWithoutARetry() throws Exception {
        requireMoreScope = true;

        McpSchema.CallToolResult result = tools().handleToolCall("get-invoice", Map.of());

        assertTrue(Boolean.TRUE.equals(result.isError()), result.toString());
        String text = ((McpSchema.TextContent) result.content().get(0)).text();
        assertTrue(text.contains("crm.read crm.admin"), text);
        assertTrue(text.contains("'billing'"), text);
        assertEquals(1, tokenRequests.size(), "A 403 is not retried with a renewed token");
        assertEquals(2, mcpAuthorizations.size(), "tools/list, then the refused tools/call");
    }

    private static void reply(HttpExchange exchange, int status, String body, String challenge)
            throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        if (challenge != null) {
            exchange.getResponseHeaders().set("WWW-Authenticate", challenge);
        }
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
