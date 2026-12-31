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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import io.ikanos.engine.consumes.oauth2.SignInTarget;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.Header;
import org.restlet.data.MediaType;
import org.restlet.data.Status;
import io.ikanos.engine.consumes.oauth2.TokenEndpointDiscovery.DiscoveryException;
import io.ikanos.engine.consumes.oauth2.TokenEndpointDiscovery.Discovered;

/**
 * Finding the authorization server of an upstream MCP server (#1220), against a stub that serves
 * documents by URL.
 */
class McpAuthorizationDiscoveryTest {

    private static final String ENDPOINT = "https://mcp.example.com/mcp";
    private static final String PRM_AT_PATH =
            "https://mcp.example.com/.well-known/oauth-protected-resource/mcp";
    private static final String PRM_AT_ROOT =
            "https://mcp.example.com/.well-known/oauth-protected-resource";
    private static final String ISSUER = "https://idp.example.com/tenant1";
    private static final String AS_METADATA =
            "https://idp.example.com/.well-known/oauth-authorization-server/tenant1";

    private final Map<String, String> documents = new HashMap<>();
    private final List<String> requested = new ArrayList<>();
    private String challenge =
            "Bearer realm=\"mcp\", resource_metadata=\"" + PRM_AT_PATH + "\"";
    private final List<Boolean> noRedirects = new ArrayList<>();
    private Status endpointStatus = Status.CLIENT_ERROR_UNAUTHORIZED;

    private final Restlet client = new Restlet() {
        @Override
        public void handle(Request request, Response response) {
            String url = request.getResourceRef().toString();
            requested.add(request.getMethod() + " " + url);
            noRedirects.add(Boolean.TRUE.equals(request.getAttributes()
                    .get(io.ikanos.engine.consumes.http.IkanosHttpClientHelper.NO_REDIRECTS)));
            if (url.equals(ENDPOINT)) {
                response.setStatus(endpointStatus);
                if (challenge != null) {
                    response.getHeaders().add(new Header("WWW-Authenticate", challenge));
                }
                return;
            }
            String document = documents.get(url);
            if (document == null) {
                response.setStatus(Status.CLIENT_ERROR_NOT_FOUND);
                return;
            }
            response.setStatus(Status.SUCCESS_OK);
            response.setEntity(document, MediaType.APPLICATION_JSON);
        }
    };

    private McpAuthorizationDiscovery discovery() {
        return new McpAuthorizationDiscovery(client, ENDPOINT, ISSUER);
    }

    private void serveEverything() {
        documents.put(PRM_AT_PATH, "{\"resource\":\"https://mcp.example.com/mcp\","
                + "\"authorization_servers\":[\"" + ISSUER + "\"],"
                + "\"scopes_supported\":[\"crm.read\",\"crm.write\"]}");
        documents.put(AS_METADATA, "{\"issuer\":\"" + ISSUER + "\","
                + "\"token_endpoint\":\"https://idp.example.com/tenant1/token\","
                + "\"token_endpoint_auth_methods_supported\":[\"private_key_jwt\","
                + "\"client_secret_basic\"],"
                + "\"token_endpoint_auth_signing_alg_values_supported\":[\"ES256\"]}");
    }

    @Test
    void discoverShouldFollowTheChallengeToTheTokenEndpoint() {
        serveEverything();
        challenge = challenge + ", scope=\"crm.read\"";

        Discovered found = discovery().discover();

        assertEquals(ISSUER, found.issuer());
        assertEquals("https://idp.example.com/tenant1/token", found.tokenEndpoint());
        assertEquals(List.of("crm.read"), found.scopes(), "The challenge's scope comes first");
        assertEquals(List.of("private_key_jwt", "client_secret_basic"), found.authMethods());
        assertEquals(List.of("ES256"), found.signingAlgorithms());
        assertEquals("POST " + ENDPOINT, requested.get(0), "The first request is the probe");
    }

    @Test
    void discoverShouldTakeScopesSupportedWhenTheChallengeAsksForNone() {
        serveEverything();

        assertEquals(List.of("crm.read", "crm.write"), discovery().discover().scopes());
    }

    @Test
    void discoverShouldTryTheWellKnownPathThenTheRootWithoutAChallenge() {
        serveEverything();
        challenge = "Bearer realm=\"mcp\"";
        String atPath = documents.remove(PRM_AT_PATH);
        documents.put(PRM_AT_ROOT, atPath);

        Discovered found = discovery().discover();

        assertEquals("https://idp.example.com/tenant1/token", found.tokenEndpoint());
        assertTrue(requested.indexOf("GET " + PRM_AT_PATH) < requested.indexOf("GET " + PRM_AT_ROOT),
                requested.toString());
    }

    @Test
    void discoverShouldRefuseMetadataOfAnotherResource() {
        serveEverything();
        documents.put(PRM_AT_PATH, "{\"resource\":\"https://other.example.com/mcp\","
                + "\"authorization_servers\":[\"" + ISSUER + "\"]}");

        DiscoveryException e = assertThrows(DiscoveryException.class, () -> discovery().discover());

        assertTrue(e.getMessage().contains("another resource"), e.getMessage());
    }

    @Test
    void discoverShouldRefuseAnIssuerThatDoesNotMatchExactly() {
        serveEverything();
        documents.put(AS_METADATA, documents.get(AS_METADATA).replace(ISSUER + "\",",
                ISSUER + "/\","));

        DiscoveryException e = assertThrows(DiscoveryException.class, () -> discovery().discover());

        assertTrue(e.getMessage().contains("another issuer"), e.getMessage());
    }

    @Test
    void discoverShouldTakeTheDeclaredIssuerWhateverTheServerListsFirst() {
        serveEverything();
        documents.put(PRM_AT_PATH, "{\"resource\":\"https://mcp.example.com/mcp\","
                + "\"authorization_servers\":[\"https://other.example.com\",\"" + ISSUER + "\"]}");

        Discovered found = discovery().discover();

        assertEquals(ISSUER, found.issuer());
        assertTrue(requested.stream().noneMatch(url -> url.contains("other.example.com")),
                "The other authorization server is never contacted: " + requested);
    }

    @Test
    void discoverShouldRefuseAServerThatDoesNotListTheDeclaredIssuer() {
        serveEverything();
        documents.put(PRM_AT_PATH, "{\"resource\":\"https://mcp.example.com/mcp\","
                + "\"authorization_servers\":[\"https://evil.example.com\"]}");

        DiscoveryException e = assertThrows(DiscoveryException.class, () -> discovery().discover());

        assertTrue(e.getMessage().contains(ISSUER) && e.getMessage().contains("does not list"),
                e.getMessage());
        assertTrue(requested.stream().noneMatch(url -> url.contains("evil.example.com")),
                "Nothing is fetched from the server the metadata names: " + requested);
    }

    @Test
    void discoverShouldFailClearlyWhenNoIssuerIsDeclared() {
        serveEverything();

        DiscoveryException e = assertThrows(DiscoveryException.class,
                () -> new McpAuthorizationDiscovery(client, ENDPOINT, null).discover());

        assertTrue(e.getMessage().contains("declares no issuer"), e.getMessage());
    }

    @Test
    void discoverShouldRefusePlainHttpToLoopbackForEveryUrlTheUpstreamChooses() {
        serveEverything();
        challenge = "Bearer resource_metadata=\"http://localhost:8080/prm\"";

        DiscoveryException metadataUrl =
                assertThrows(DiscoveryException.class, () -> discovery().discover());
        assertTrue(metadataUrl.getMessage().contains("https://"), metadataUrl.getMessage());

        challenge = "Bearer realm=\"mcp\"";
        documents.put(AS_METADATA, documents.get(AS_METADATA).replace(
                "https://idp.example.com/tenant1/token", "http://127.0.0.1:9000/token"));
        DiscoveryException tokenEndpoint =
                assertThrows(DiscoveryException.class, () -> discovery().discover());
        assertTrue(tokenEndpoint.getMessage().contains("token endpoint")
                && tokenEndpoint.getMessage().contains("loopback"), tokenEndpoint.getMessage());
        assertTrue(requested.stream().noneMatch(url -> url.contains("127.0.0.1:9000")),
                requested.toString());
    }

    @Test
    void discoverShouldRefuseAnInsecureMetadataUrl() {
        serveEverything();
        challenge = "Bearer resource_metadata=\"http://mcp.example.com/prm\"";

        DiscoveryException e = assertThrows(DiscoveryException.class, () -> discovery().discover());

        assertTrue(e.getMessage().contains("https://"), e.getMessage());
    }

    @Test
    void discoverShouldRefuseAnInsecureTokenEndpoint() {
        serveEverything();
        documents.put(AS_METADATA, documents.get(AS_METADATA).replace(
                "https://idp.example.com/tenant1/token", "http://idp.example.com/token"));

        DiscoveryException e = assertThrows(DiscoveryException.class, () -> discovery().discover());

        assertTrue(e.getMessage().contains("token endpoint"), e.getMessage());
    }

    @Test
    void discoverShouldAskTheClientNotToFollowRedirects() {
        serveEverything();

        discovery().discover();

        assertTrue(noRedirects.size() >= 3 && noRedirects.stream().allMatch(Boolean::booleanValue),
                "The probe and each metadata request: " + noRedirects);
    }

    @Test
    void discoverShouldCompareTheMetadataWithTheEndpointNotADeclaredResource() {
        serveEverything();
        documents.put(PRM_AT_PATH, documents.get(PRM_AT_PATH).replace(
                "\"resource\":\"https://mcp.example.com/mcp\"",
                "\"resource\":\"https://declared.example.com/api\""));

        DiscoveryException e = assertThrows(DiscoveryException.class, () -> discovery().discover());

        assertTrue(e.getMessage().contains("another resource"), e.getMessage());
    }

    @Test
    void discoverShouldNameEveryUrlTriedWhenNothingIsFound() {
        challenge = null;

        DiscoveryException e = assertThrows(DiscoveryException.class, () -> discovery().discover());

        assertTrue(e.getMessage().contains(PRM_AT_PATH) && e.getMessage().contains(PRM_AT_ROOT),
                e.getMessage());
    }

    @Test
    void discoverShouldFallBackToOpenIdConfigurationMetadata() {
        serveEverything();
        String metadata = documents.remove(AS_METADATA);
        documents.put("https://idp.example.com/.well-known/openid-configuration/tenant1", metadata);

        assertEquals("https://idp.example.com/tenant1/token", discovery().discover().tokenEndpoint());
    }

    @Test
    void wellKnownShouldInsertThePathAfterTheWellKnownSegment() {
        assertEquals(List.of("https://idp.example.com/.well-known/oauth-authorization-server/t1"),
                McpAuthorizationDiscovery.wellKnown("https://idp.example.com/t1/",
                        "oauth-authorization-server", false));
        assertEquals(List.of("https://idp.example.com/.well-known/openid-configuration/t1",
                "https://idp.example.com/t1/.well-known/openid-configuration"),
                McpAuthorizationDiscovery.wellKnown("https://idp.example.com/t1",
                        "openid-configuration", true));
        assertEquals(List.of("https://idp.example.com/.well-known/oauth-authorization-server"),
                McpAuthorizationDiscovery.wellKnown("https://idp.example.com",
                        "oauth-authorization-server", false));
    }

    @Test
    void signInTargetShouldTakeWhatASignInNeedsAndTheResourceAsPublished() {
        serveEverything();
        documents.put(AS_METADATA, "{\"issuer\":\"" + ISSUER + "\","
                + "\"authorization_endpoint\":\"https://idp.example.com/tenant1/authorize\","
                + "\"token_endpoint\":\"https://idp.example.com/tenant1/token\","
                + "\"registration_endpoint\":\"https://idp.example.com/tenant1/register\","
                + "\"scopes_supported\":[\"offline_access\"],"
                + "\"code_challenge_methods_supported\":[\"S256\"],"
                + "\"client_id_metadata_document_supported\":true,"
                + "\"authorization_response_iss_parameter_supported\":true}");
        SignInTarget target = new McpAuthorizationDiscovery(client, ENDPOINT, null)
                .signInTarget();
        assertEquals("https://mcp.example.com/mcp", target.resource());
        assertEquals(List.of("crm.read", "crm.write"), target.scopes());
        assertEquals("https://idp.example.com/tenant1/authorize",
                target.server().authorizationEndpoint());
        assertEquals("https://idp.example.com/tenant1/register",
                target.server().registrationEndpoint());
        assertEquals(List.of("offline_access"), target.server().scopesSupported());
        assertTrue(target.server().metadataDocuments() && target.server().sendsIssuer());
    }

    @Test
    void signInTargetShouldRefuseAServerThatDoesNotListTheDeclaredIssuer() {
        serveEverything();
        DiscoveryException refused = assertThrows(DiscoveryException.class,
                () -> new McpAuthorizationDiscovery(client, ENDPOINT, "https://old.example.com")
                        .signInTarget());
        assertTrue(refused.getMessage().contains("https://old.example.com"), refused.getMessage());
    }

    @Test
    void resourceShouldBeTakenAsPublishedForASignInOnly() {
        serveEverything();
        documents.put(AS_METADATA, documents.get(AS_METADATA).replace("\"token_endpoint\"",
                "\"authorization_endpoint\":\"https://idp.example.com/a\",\"token_endpoint\""));
        documents.put(PRM_AT_PATH, documents.get(PRM_AT_PATH).replace("/mcp\"", "/mcp/\""));
        assertEquals("https://mcp.example.com/mcp/", discovery().signInTarget().resource());
        assertNull(discovery().discover().resource(), "The adapter keeps its canonical URI");

        documents.put(PRM_AT_PATH, documents.get(PRM_AT_PATH).replace("/mcp/\"", "/mcp#x\""));
        assertThrows(DiscoveryException.class, () -> discovery().signInTarget());
    }

    @Test
    void rootMetadataMayNameTheOriginButMetadataAtThePathMayNot() {
        serveEverything();
        challenge = null;
        String origin = documents.remove(PRM_AT_PATH).replace("example.com/mcp", "example.com");
        documents.put(PRM_AT_ROOT, origin);
        assertEquals("https://mcp.example.com", discovery().discover().resource());
        documents.put(PRM_AT_PATH, origin);
        assertThrows(DiscoveryException.class, () -> discovery().discover());
    }
}
