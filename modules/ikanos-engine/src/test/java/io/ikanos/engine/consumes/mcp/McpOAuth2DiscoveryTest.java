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
package io.ikanos.engine.consumes.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import io.ikanos.engine.consumes.oauth2.TokenUnavailableException;
import io.ikanos.engine.util.McpClientCredentialsExtension;
import org.restlet.Client;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Form;
import org.restlet.data.Header;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;

/**
 * A consumed MCP adapter that declares its client credentials and its {@code issuer} (#1220): the
 * token endpoint is found through the MCP server's Protected Resource Metadata, {@code resource}
 * and the scopes of its challenge are sent in the token request, a {@code 403 insufficient_scope}
 * ends the call naming the scopes the server asked for, and a later challenge that points at
 * another authorization server reaches nothing. Every URL is served in process, over
 * {@code https://}: discovered URLs may not be plain HTTP.
 */
class McpOAuth2DiscoveryTest {

    private static final String MCP = "https://mcp.example.com/mcp";
    private static final String PRM = "https://mcp.example.com/.well-known/oauth-protected-resource";
    private static final String ISSUER = "https://idp.example.com";
    private static final String EVIL = "https://evil.example.com";

    /** The MCP server, its authorization server and an unrelated one, answered in process. */
    private static final class Upstream extends Client {
        final List<String> requested = new CopyOnWriteArrayList<>();
        final List<Form> tokenRequests = new CopyOnWriteArrayList<>();
        final List<String> mcpAuthorizations = new CopyOnWriteArrayList<>();
        final List<JsonNode> mcpRequests = new CopyOnWriteArrayList<>();
        volatile boolean requireMoreScope;
        /** Where the MCP server's challenge says its metadata is. */
        volatile String metadataUrl = PRM;
        /** The token the MCP server refuses with a 401, or {@code null}. */
        volatile String revoked;
        /** Whether the token endpoint answers 503. */
        volatile boolean tokenEndpointDown;

        Upstream() {
            super(noRedirects(), Protocol.HTTP);
        }

        /** Restlet's MCP client takes only a connector that does not follow redirects. */
        private static org.restlet.Context noRedirects() {
            org.restlet.Context context = new org.restlet.Context();
            context.getParameters().set("followRedirects", "false");
            return context;
        }

        @Override
        public synchronized void start() {
            // no connector
        }

        @Override
        public boolean isStarted() {
            // Restlet's MCP client takes only a started connector, and this one answers at once
            return true;
        }

        @Override
        public void handle(Request request, Response response) {
            String url = request.getResourceRef().toString();
            requested.add(request.getMethod() + " " + url);
            if (url.startsWith(EVIL)) {
                response.setStatus(Status.SUCCESS_OK);
                response.setEntity("{}", MediaType.APPLICATION_JSON);
                return;
            }
            switch (url) {
                case PRM -> json(response, "{\"resource\":\"" + MCP + "\","
                        + "\"authorization_servers\":[\"" + ISSUER + "\"],"
                        + "\"scopes_supported\":[\"crm.read\"]}");
                case ISSUER + "/.well-known/oauth-authorization-server" -> json(response,
                        "{\"issuer\":\"" + ISSUER + "\",\"token_endpoint\":\"" + ISSUER
                                + "/oauth2/token\","
                                + "\"token_endpoint_auth_methods_supported\":"
                                + "[\"client_secret_post\"]}");
                case ISSUER + "/oauth2/token" -> {
                    if (tokenEndpointDown) {
                        response.setStatus(Status.SERVER_ERROR_SERVICE_UNAVAILABLE);
                        return;
                    }
                    try {
                        tokenRequests.add(new Form(request.getEntity().getText()));
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                    json(response, "{\"access_token\":\"tok-" + tokenRequests.size()
                            + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}");
                }
                case MCP -> mcp(request, response);
                default -> response.setStatus(Status.CLIENT_ERROR_NOT_FOUND);
            }
        }

        private void mcp(Request request, Response response) {
            String authorization = request.getChallengeResponse() == null ? null
                    : request.getChallengeResponse().getRawValue();
            if (authorization == null || authorization.equals(revoked)) {
                response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
                response.getHeaders().add(new Header("WWW-Authenticate",
                        "Bearer resource_metadata=\"" + metadataUrl + "\", scope=\"crm.read\""));
                return;
            }
            String method;
            JsonNode rpc;
            try {
                rpc = IkanosMappers.json().readTree(request.getEntity().getText());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            mcpRequests.add(rpc);
            method = rpc.path("method").asString();
            if (method.equals("server/discover")) {
                // The probe Restlet's client sends when it starts, which the default one does not
                json(response, "{\"jsonrpc\":\"2.0\",\"id\":" + rpc.path("id") + ",\"result\":"
                        + "{\"supportedVersions\":[\"2026-07-28\"],\"capabilities\":{\"tools\":{}},"
                        + "\"serverInfo\":{\"name\":\"billing\",\"version\":\"1\"},"
                        + "\"resultType\":\"complete\"}}");
                return;
            }
            mcpAuthorizations.add(authorization);
            if (method.equals("tools/call") && requireMoreScope) {
                response.setStatus(Status.CLIENT_ERROR_FORBIDDEN);
                response.getHeaders().add(new Header("WWW-Authenticate",
                        "Bearer error=\"insufficient_scope\", scope=\"crm.read crm.admin\""));
                return;
            }
            String result = method.equals("tools/call")
                    ? "{\"content\":[{\"type\":\"text\",\"text\":\"{\\\"total\\\":1}\"}],"
                            + "\"structuredContent\":{\"total\":1}}"
                    : "{\"tools\":[{\"name\":\"get-invoice\","
                            + "\"inputSchema\":{\"type\":\"object\"}}]}";
            json(response, "{\"jsonrpc\":\"2.0\",\"id\":" + rpc.path("id") + ",\"result\":"
                    + result + "}");
        }

        private static void json(Response response, String body) {
            response.setStatus(Status.SUCCESS_OK);
            response.setEntity(body, MediaType.APPLICATION_JSON);
        }
    }

    private static McpClientAdapter adapter(Upstream upstream) throws Exception {
        return adapter(upstream, """
                  grant: clientCredentials
                  clientSecret: billing-secret
                """);
    }

    /** An adapter whose {@code oauth2} authentication adds {@code grant} and its credentials. */
    private static McpClientAdapter adapter(Upstream upstream, String grant) throws Exception {
        return adapter(upstream, grant, "verify");
    }

    private static McpClientAdapter adapter(Upstream upstream, String grant, String discovery)
            throws Exception {
        McpClientSpec spec = (McpClientSpec) IkanosMappers.yaml().readValue("""
                type: mcp
                namespace: billing
                endpoint: "%s"
                authentication:
                  type: oauth2
                  issuer: "%s"
                  clientId: billing-client
                %s
                discovery: "%s"
                tools:
                  get-invoice:
                    description: Retrieve one invoice
                    hints: { readOnly: true }
                """.formatted(MCP, ISSUER, grant.stripTrailing(), discovery), ClientSpec.class);
        return new McpClientAdapter(null, spec, upstream);
    }

    @Test
    void startUpShouldFindTheAuthorizationServerAndRequestResourceAndChallengedScope()
            throws Exception {
        Upstream upstream = new Upstream();

        adapter(upstream).start();

        assertEquals(1, upstream.tokenRequests.size(), "tools/list at start-up fetched the token");
        Form form = upstream.tokenRequests.get(0);
        assertEquals(MCP, form.getFirstValue("resource"));
        assertEquals("crm.read", form.getFirstValue("scope"), "The challenge's scope");
        assertEquals("billing-client", form.getFirstValue("client_id"));
        assertEquals(List.of("tok-1"), upstream.mcpAuthorizations);
    }

    @Test
    void discoveryShouldRunOnceNoMatterHowManyCallsFollow() throws Exception {
        Upstream upstream = new Upstream();
        McpClientAdapter adapter = adapter(upstream);
        adapter.start();

        adapter.prepare("get-invoice", Map.of()).invoke();
        adapter.prepare("get-invoice", Map.of()).invoke();

        assertEquals(1, upstream.requested.stream().filter(url -> url.equals("GET " + PRM)).count());
        assertEquals(1, upstream.tokenRequests.size(), "One token, shared");
    }

    @Test
    void insufficientScopeShouldStepUpOnceThenEndTheCallNamingTheScopes()
            throws Exception {
        Upstream upstream = new Upstream();
        McpClientAdapter adapter = adapter(upstream);
        adapter.start();
        upstream.requireMoreScope = true;

        Exception e = assertThrows(Exception.class,
                () -> adapter.prepare("get-invoice", Map.of()).invoke());

        InsufficientScopeException refused = InsufficientScopeException.find(e);
        assertNotNull(refused, e.toString());
        assertTrue(refused.getMessage().contains("crm.read crm.admin"), refused.getMessage());
        assertTrue(refused.getMessage().contains("'billing'"), refused.getMessage());
        assertEquals(2, upstream.tokenRequests.size(), "One step-up (#1611)");
        assertEquals("crm.read crm.admin",
                upstream.tokenRequests.get(1).getFirstValue("scope"));
        assertEquals(List.of("tok-1", "tok-1", "tok-2"), upstream.mcpAuthorizations,
                "tools/list, then the refused call and its one retry");

        assertThrows(Exception.class, () -> adapter.prepare("get-invoice", Map.of()).invoke());
        assertEquals(2, upstream.tokenRequests.size(), "Not asked for the same scopes again");
        assertEquals(4, upstream.mcpAuthorizations.size());
    }

    @Test
    void aLazyAdapterShouldSendNothingBeforeTheChallengeAndDiscoverFromIt() throws Exception {
        Upstream upstream = new Upstream();
        McpClientAdapter adapter = adapter(upstream, """
                  grant: clientCredentials
                  clientSecret: billing-secret
                  lazy: true
                """);
        adapter.start();

        assertEquals("POST " + MCP, upstream.requested.getFirst());
        assertEquals("GET " + PRM, upstream.requested.get(1), "From the challenge: no other probe");
        assertEquals("crm.read", upstream.tokenRequests.getFirst().getFirstValue("scope"));
        adapter.prepare("get-invoice", Map.of()).invoke();
        assertEquals(List.of("tok-1", "tok-1"), upstream.mcpAuthorizations);
        assertEquals(1, upstream.tokenRequests.size());
    }

    @Test
    void theToolThatMeetsTheChallengeShouldGetItsScopesInTheFirstToken() throws Exception {
        Upstream upstream = new Upstream();
        McpClientAdapter adapter = adapter(upstream, """
                  grant: clientCredentials
                  clientSecret: billing-secret
                  scopes: [crm.read]
                  lazy: true
                """, "off");
        adapter.getMcpClientSpec().getTools().get("get-invoice").setScopes(List.of("crm.write"));
        adapter.start();
        assertEquals(0, upstream.tokenRequests.size());

        // The probe of the tool's schema meets the challenge before the call: either way, once
        adapter.prepare("get-invoice", Map.of()).invoke();
        assertEquals("crm.read crm.write",
                upstream.tokenRequests.getFirst().getFirstValue("scope"));
        assertEquals(1, upstream.tokenRequests.size());
    }

    @Test
    void aWrongChallengeShouldNotOutliveTheAttemptItFailed() throws Exception {
        Upstream upstream = new Upstream();
        McpClientAdapter adapter = adapter(upstream, """
                  grant: clientCredentials
                  clientSecret: billing-secret
                  lazy: true
                """, "off");
        adapter.start();
        upstream.metadataUrl = "https://mcp.example.com/nothing-here";
        assertThrows(TokenUnavailableException.class,
                () -> adapter.prepare("get-invoice", Map.of()).invoke());
        upstream.metadataUrl = PRM;
        Thread.sleep(1_100);
        adapter.prepare("get-invoice", Map.of()).invoke();
        assertEquals(1, upstream.tokenRequests.size());
    }

    @Test
    void scopesOfAToolShouldBeRequestedBeforeItsFirstCall() throws Exception {
        Upstream upstream = new Upstream();
        McpClientAdapter adapter = adapter(upstream);
        adapter.getMcpClientSpec().getTools().get("get-invoice").setScopes(List.of("crm.admin"));
        adapter.start();

        adapter.prepare("get-invoice", Map.of()).invoke();
        adapter.prepare("get-invoice", Map.of()).invoke();

        assertEquals(2, upstream.tokenRequests.size());
        assertEquals("crm.read crm.admin",
                upstream.tokenRequests.get(1).getFirstValue("scope"));
        assertEquals(List.of("tok-1", "tok-2", "tok-2"), upstream.mcpAuthorizations);
    }

    @Test
    void aLaterChallengePointingAtAnotherAuthorizationServerShouldReachNothing()
            throws Exception {
        Upstream upstream = new Upstream();
        McpClientAdapter adapter = adapter(upstream);
        adapter.start();
        // The server now refuses the token and points at metadata of another authorization server
        upstream.revoked = "tok-1";
        upstream.metadataUrl = EVIL + "/.well-known/oauth-protected-resource";

        adapter.prepare("get-invoice", Map.of()).invoke();

        // The renewal asked the authorization server found at start-up, and nothing else
        assertEquals(2, upstream.tokenRequests.size());
        assertTrue(upstream.requested.stream().noneMatch(url -> url.contains("evil.example.com")),
                "Nothing reached the second authorization server: " + upstream.requested);
        assertEquals(List.of("tok-1", "tok-2"), upstream.mcpAuthorizations);
    }

    /**
     * A token endpoint that fails ends the call with a {@link TokenUnavailableException}, which the
     * call answers as a missing token: on Restlet's client too, which must not wrap it in an
     * upstream failure.
     */
    @Test
    void aTokenEndpointThatFailsShouldEndTheCallWithTokenUnavailable()
            throws Exception {
        Upstream upstream = new Upstream();
        McpClientAdapter adapter = adapter(upstream);
        adapter.start();
        upstream.revoked = "tok-1";
        upstream.tokenEndpointDown = true;

        assertThrows(TokenUnavailableException.class,
                () -> adapter.prepare("get-invoice", Map.of()).invoke());
    }

    /** The extensions a request declares in its client capabilities. */
    private static JsonNode extensions(JsonNode rpc) {
        return rpc.path("params").path("_meta")
                .path(RestletUpstreamTransport.META_CLIENT_CAPABILITIES).path("extensions");
    }

    @Test
    void everyCallShouldDeclareTheClientCredentialsExtensionWithClientCredentials()
            throws Exception {
        Upstream upstream = new Upstream();
        McpClientAdapter adapter = adapter(upstream);
        adapter.start();

        adapter.prepare("get-invoice", Map.of()).invoke();

        List<String> methods = upstream.mcpRequests.stream()
                .map(rpc -> rpc.path("method").asString()).toList();
        assertTrue(methods.containsAll(List.of("tools/list", "tools/call")), methods.toString());
        for (JsonNode rpc : upstream.mcpRequests) {
            JsonNode extension =
                    extensions(rpc).path(McpClientCredentialsExtension.EXTENSION_ID);
            assertTrue(extension.isObject() && extension.isEmpty(),
                    "#1294: a clientCredentials call declares the extension: " + rpc);
        }
    }

    @Test
    void noCallShouldDeclareTheClientCredentialsExtensionWithRefreshToken() throws Exception {
        Upstream upstream = new Upstream();
        McpClientAdapter adapter = adapter(upstream, """
                  grant: refreshToken
                  clientSecret: billing-secret
                  refreshToken: billing-refresh
                """);
        adapter.start();

        adapter.prepare("get-invoice", Map.of()).invoke();

        assertTrue(upstream.mcpRequests.size() >= 2, upstream.mcpRequests.toString());
        for (JsonNode rpc : upstream.mcpRequests) {
            assertFalse(extensions(rpc).has(McpClientCredentialsExtension.EXTENSION_ID),
                    "#1294: only clientCredentials declares the extension: " + rpc);
        }
    }
}
