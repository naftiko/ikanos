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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.restlet.Client;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Form;
import org.restlet.data.Header;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import io.ikanos.engine.LogCapture;
import io.ikanos.engine.consumes.oauth2.TokenEndpointDiscovery.Discovered;
import io.ikanos.engine.consumes.oauth2.TokenEndpointDiscovery.DiscoveryException;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;

/**
 * {@code allowLoopbackHttpDiscovery} (#1337): authorization server discovery over plain HTTP, for
 * an MCP server and an authorization server that both run on the loopback interface, as in a
 * local test harness. Without the flag, nothing over plain HTTP is followed. With it, an
 * {@code http://} URL is followed only on the loopback interface, and only when the adapter's own
 * endpoint is loopback: an upstream reached over the network cannot use it to point the token
 * request at a loopback listener. Every URL is answered in process, by URL.
 */
class McpLoopbackHttpDiscoveryTest {

    private static final String MCP = "http://localhost:9000/mcp";
    private static final String PRM = "http://localhost:9000/.well-known/oauth-protected-resource/mcp";
    private static final String ISSUER = "http://127.0.0.1:9001";
    private static final String AS_METADATA =
            ISSUER + "/.well-known/oauth-authorization-server";
    private static final String TOKEN = ISSUER + "/token";

    /** Answers by URL; the MCP endpoint challenges a request without a token. */
    private static final class Upstream extends Client {
        final Map<String, String> documents = new HashMap<>();
        final List<String> requested = new CopyOnWriteArrayList<>();
        final List<Form> tokenRequests = new CopyOnWriteArrayList<>();
        final List<String> mcpAuthorizations = new CopyOnWriteArrayList<>();
        /** The MCP endpoint and the metadata its challenge names. */
        final String endpoint;
        volatile String metadataUrl;

        Upstream(String endpoint, String metadataUrl) {
            super(noRedirects(), Protocol.HTTP);
            this.endpoint = endpoint;
            this.metadataUrl = metadataUrl;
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
            if (url.equals(endpoint)) {
                mcp(request, response);
                return;
            }
            if (url.endsWith("/token")) {
                try {
                    tokenRequests.add(new Form(request.getEntity().getText()));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                json(response, "{\"access_token\":\"tok-" + tokenRequests.size()
                        + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}");
                return;
            }
            String document = documents.get(url);
            if (document == null) {
                response.setStatus(Status.CLIENT_ERROR_NOT_FOUND);
                return;
            }
            json(response, document);
        }

        private void mcp(Request request, Response response) {
            String authorization = request.getChallengeResponse() == null ? null
                    : request.getChallengeResponse().getRawValue();
            if (authorization == null) {
                response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
                response.getHeaders().add(new Header("WWW-Authenticate",
                        "Bearer resource_metadata=\"" + metadataUrl + "\""));
                return;
            }
            JsonNode rpc;
            try {
                rpc = IkanosMappers.json().readTree(request.getEntity().getText());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            if (rpc.path("method").asString().equals("server/discover")) {
                // The probe Restlet's client sends when it starts
                json(response, "{\"jsonrpc\":\"2.0\",\"id\":" + rpc.path("id") + ",\"result\":"
                        + "{\"supportedVersions\":[\"2026-07-28\"],\"capabilities\":{\"tools\":{}},"
                        + "\"serverInfo\":{\"name\":\"harness\",\"version\":\"1\"},"
                        + "\"resultType\":\"complete\"}}");
                return;
            }
            mcpAuthorizations.add(authorization);
            json(response, "{\"jsonrpc\":\"2.0\",\"id\":" + rpc.path("id") + ",\"result\":"
                    + "{\"tools\":[{\"name\":\"test-tool\",\"inputSchema\":{\"type\":\"object\"}}]}}");
        }

        private static void json(Response response, String body) {
            response.setStatus(Status.SUCCESS_OK);
            response.setEntity(body, MediaType.APPLICATION_JSON);
        }

        /** Serves the protected resource metadata of {@code resource} and its server's. */
        Upstream serve(String prm, String resource, String issuer, String asMetadata,
                String tokenEndpoint) {
            documents.put(prm, "{\"resource\":\"" + resource + "\","
                    + "\"authorization_servers\":[\"" + issuer + "\"]}");
            documents.put(asMetadata, "{\"issuer\":\"" + issuer + "\",\"token_endpoint\":\""
                    + tokenEndpoint + "\",\"token_endpoint_auth_methods_supported\":"
                    + "[\"client_secret_basic\"]}");
            return this;
        }

        boolean reached(String prefix) {
            return requested.stream().anyMatch(line -> line.substring(line.indexOf(' ') + 1)
                    .startsWith(prefix));
        }
    }

    private static Upstream loopbackUpstream() {
        return new Upstream(MCP, PRM).serve(PRM, MCP, ISSUER, AS_METADATA, TOKEN);
    }

    private static McpClientAdapter adapter(Upstream upstream, String endpoint, String issuer,
            boolean flag) throws Exception {
        McpClientSpec spec = (McpClientSpec) IkanosMappers.yaml().readValue("""
                type: mcp
                namespace: harness
                endpoint: "%s"
                authentication:
                  type: oauth2
                  grant: clientCredentials
                  issuer: "%s"
                  clientId: harness-client
                  clientSecret: harness-secret
                  %s
                discovery: verify
                tools:
                  test-tool:
                    description: The scenario's tool
                    hints: { readOnly: true }
                """.formatted(endpoint, issuer, flag ? "allowLoopbackHttpDiscovery: true" : ""),
                ClientSpec.class);
        return new McpClientAdapter(null, spec, upstream);
    }

    // ─── Through the adapter ─────────────────────────────────────────────────────────────────

    @Test
    void startShouldDiscoverOverLoopbackHttpWithTheFlag() throws Exception {
        Upstream upstream = loopbackUpstream();

        adapter(upstream, MCP, ISSUER, true).start();

        assertEquals(1, upstream.tokenRequests.size(), upstream.requested.toString());
        assertEquals(MCP, upstream.tokenRequests.get(0).getFirstValue("resource"));
        assertEquals(List.of("tok-1"), upstream.mcpAuthorizations);
        assertTrue(upstream.reached(PRM) && upstream.reached(AS_METADATA),
                upstream.requested.toString());
    }

    @Test
    void startShouldLogOneWarningNamingOnlyTheNamespaceWithTheFlag() throws Exception {
        // Built first: building an adapter may change the current Restlet context, whose logger
        // is the one the capture attaches to
        McpClientAdapter adapter = adapter(loopbackUpstream(), MCP, ISSUER, true);
        List<String> warnings;
        try (LogCapture logs = new LogCapture()) {
            adapter.start();
            warnings = logs.messages().stream()
                    .filter(m -> m.contains("allowLoopbackHttpDiscovery")).toList();
        }

        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("'harness'"), warnings.get(0));
        assertTrue(!warnings.get(0).contains("harness-secret")
                && !warnings.get(0).contains("harness-client")
                && !warnings.get(0).contains("localhost"), warnings.get(0));
    }

    @Test
    void startShouldFailWithoutTheFlagAndSendNoCredential() throws Exception {
        Upstream upstream = loopbackUpstream();
        McpClientAdapter adapter = adapter(upstream, MCP, ISSUER, false);

        assertThrows(Exception.class, adapter::start);

        assertTrue(upstream.tokenRequests.isEmpty(), upstream.requested.toString());
        assertTrue(!upstream.reached(PRM), "Not even the metadata: " + upstream.requested);
    }

    @Test
    void constructorShouldRefuseTheFlagOnAnEndpointThatIsNotLoopback() {
        Upstream upstream = new Upstream("https://mcp.example.com/mcp", PRM);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> adapter(upstream, "https://mcp.example.com/mcp", ISSUER, true));

        assertTrue(e.getMessage().contains("loopback"), e.getMessage());
        assertTrue(upstream.requested.isEmpty(), upstream.requested.toString());
    }

    // ─── The discovery itself ────────────────────────────────────────────────────────────────

    @Test
    void discoverShouldRefuseAnHttpMetadataUrlOnARemoteHostEvenWithTheFlag() {
        String remotePrm = "http://evil.example.com/.well-known/oauth-protected-resource/mcp";
        Upstream upstream = new Upstream(MCP, remotePrm)
                .serve(remotePrm, MCP, ISSUER, AS_METADATA, TOKEN);

        DiscoveryException e = assertThrows(DiscoveryException.class,
                () -> new McpAuthorizationDiscovery(upstream, MCP, ISSUER, true).discover());

        assertTrue(e.getMessage().contains(remotePrm), e.getMessage());
        assertTrue(!upstream.reached("http://evil.example.com"), upstream.requested.toString());
    }

    @Test
    void discoverShouldRefuseAnHttpTokenEndpointOnARemoteHostEvenWithTheFlag() {
        String remoteToken = "http://idp.example.com/token";
        Upstream upstream = new Upstream(MCP, PRM)
                .serve(PRM, MCP, ISSUER, AS_METADATA, remoteToken);

        DiscoveryException e = assertThrows(DiscoveryException.class,
                () -> new McpAuthorizationDiscovery(upstream, MCP, ISSUER, true).discover());

        assertTrue(e.getMessage().contains("token endpoint"), e.getMessage());
        assertTrue(!upstream.reached("http://idp.example.com"), upstream.requested.toString());
    }

    @Test
    void discoverShouldRefuseAUserinfoBypassEvenWithTheFlag() {
        String bypass = "http://localhost:pw@evil.example.com/token";
        Upstream upstream = new Upstream(MCP, PRM).serve(PRM, MCP, ISSUER, AS_METADATA, bypass);

        assertThrows(DiscoveryException.class,
                () -> new McpAuthorizationDiscovery(upstream, MCP, ISSUER, true).discover());
    }

    @Test
    void discoverShouldIgnoreTheFlagWhenTheEndpointIsRemote() {
        // A remote upstream points its challenge at a loopback listener: the flag must not help it
        String endpoint = "https://mcp.example.com/mcp";
        Upstream upstream = new Upstream(endpoint, PRM)
                .serve(PRM, endpoint, ISSUER, AS_METADATA, TOKEN);

        DiscoveryException e = assertThrows(DiscoveryException.class,
                () -> new McpAuthorizationDiscovery(upstream, endpoint, ISSUER, true).discover());

        assertTrue(e.getMessage().contains("must be https://"), e.getMessage());
        assertTrue(!upstream.reached("http://localhost:9000/.well-known"),
                upstream.requested.toString());
    }

    @Test
    void discoverShouldStillFollowHttpsWithTheFlag() {
        String issuer = "https://idp.example.com";
        String asMetadata = issuer + "/.well-known/oauth-authorization-server";
        Upstream upstream = new Upstream(MCP, PRM)
                .serve(PRM, MCP, issuer, asMetadata, issuer + "/token");

        Discovered found = new McpAuthorizationDiscovery(upstream, MCP, issuer, true).discover();

        assertEquals(issuer + "/token", found.tokenEndpoint());
    }

    @Test
    void discoverShouldAcceptAnyAddressOfTheLoopbackNetwork() {
        String issuer = "http://127.4.5.6:9001";
        Upstream upstream = new Upstream(MCP, PRM).serve(PRM, MCP, issuer,
                issuer + "/.well-known/oauth-authorization-server", "http://[::1]:9002/token");

        Discovered found = new McpAuthorizationDiscovery(upstream, MCP, issuer, true).discover();

        assertEquals("http://[::1]:9002/token", found.tokenEndpoint());
    }

    @Test
    void discoverShouldStillBindTheDeclaredIssuerWithTheFlag() {
        Upstream upstream = loopbackUpstream();
        upstream.documents.put(AS_METADATA, "{\"issuer\":\"http://127.0.0.1:9999\","
                + "\"token_endpoint\":\"" + TOKEN + "\"}");

        DiscoveryException e = assertThrows(DiscoveryException.class,
                () -> new McpAuthorizationDiscovery(upstream, MCP, ISSUER, true).discover());

        assertTrue(e.getMessage().contains("declares another issuer"), e.getMessage());
    }
}
