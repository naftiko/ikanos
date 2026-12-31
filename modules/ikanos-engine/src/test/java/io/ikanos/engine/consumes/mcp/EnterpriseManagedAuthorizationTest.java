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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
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
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.ikanos.Capability;
import io.ikanos.engine.LogCapture;
import io.ikanos.engine.consumes.http.ConsumedOAuth2Checks;
import io.ikanos.engine.consumes.oauth2.OAuth2Login;
import io.ikanos.engine.consumes.oauth2.TokenUnavailableException;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;

/**
 * {@code grant: jwtBearer} (#1611) end to end against a fake identity provider, MCP authorization
 * server and MCP server, each at its own origin and checking what it is sent as the MCP
 * Enterprise-Managed Authorization extension (2026-07-28) and the ID-JAG draft say.
 */
class EnterpriseManagedAuthorizationTest {

    private static final String IDP = "https://acme.idp.example";
    private static final String AS = "https://auth.crm.example";
    private static final String MCP = "https://mcp.crm.example/mcp";
    /** Written with a trailing slash, to see that the identity provider gets it unchanged. */
    private static final String RESOURCE = MCP + "/";
    private static final byte[] KEY = new byte[32];
    /** What must stay between the engine and one server, by server. */
    private static final List<String> IDP_ONLY =
            List.of("idp-secret", "idp-refresh", "idp-client");
    private static final List<String> AS_ONLY = List.of("as-secret", "as-client");

    private record Sent(String url, String authorization, String body) {
    }

    private static String jwt(String type, String issuer, String subject, String audience,
            long seconds, Map<String, Object> more) {
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder().issuer(issuer).subject(subject)
                .audience(audience).expirationTime(Date.from(Instant.now().plusSeconds(seconds)));
        more.forEach(claims::claim);
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256)
                    .type(new JOSEObjectType(type)).build(), claims.build());
            jwt.sign(new MACSigner(KEY));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String idToken(String issuer, String subject, String audience, long seconds) {
        return jwt("JWT", issuer, subject, audience, seconds, Map.of());
    }

    /** The three servers, behind the adapter's HTTP client. */
    private static final class Servers extends Client {
        final List<Sent> sent = new CopyOnWriteArrayList<>();
        final List<Form> refreshes = new CopyOnWriteArrayList<>();
        final List<Form> exchanges = new CopyOnWriteArrayList<>();
        final List<Form> trades = new CopyOnWriteArrayList<>();
        final List<String> tokens = new CopyOnWriteArrayList<>();
        final List<JsonNode> rpcs = new CopyOnWriteArrayList<>();
        volatile String idpIssuer = IDP;
        volatile String subject = "user-1";
        volatile boolean answersIdToken = true;
        volatile String exchangeError;
        volatile String issuedType = "urn:ietf:params:oauth:token-type:id-jag";
        volatile String exchangeScope;
        volatile String tradeError;
        volatile String neededScope;

        Servers() {
            super(noRedirects(), Protocol.HTTPS);
        }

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
            return true;
        }

        @Override
        public synchronized void handle(Request request, Response response) {
            String url = request.getResourceRef().toString();
            String body;
            try {
                body = request.getEntity() == null ? "" : request.getEntity().getText();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            var challenge = request.getChallengeResponse();
            sent.add(new Sent(url, challenge == null ? ""
                    : challenge.getRawValue() != null ? challenge.getRawValue()
                            : challenge.getIdentifier() + ":"
                                    + new String(challenge.getSecret()), String.valueOf(body)));
            switch (url) {
                case IDP + "/.well-known/oauth-authorization-server" ->
                        response.setStatus(Status.CLIENT_ERROR_NOT_FOUND);
                case IDP + "/.well-known/openid-configuration" -> json(response,
                        "{\"issuer\":\"" + idpIssuer + "\",\"token_endpoint\":\"" + IDP
                                + "/token\",\"token_endpoint_auth_methods_supported\":"
                                + "[\"client_secret_post\"]}");
                case IDP + "/token" -> idp(new Form(body), response);
                case "https://mcp.crm.example/.well-known/oauth-protected-resource/mcp" ->
                        json(response, "{\"resource\":\"" + RESOURCE
                                + "\",\"authorization_servers\":[\"" + AS
                                + "\"],\"scopes_supported\":[\"crm.read\"]}");
                case AS + "/.well-known/oauth-authorization-server" -> json(response,
                        "{\"issuer\":\"" + AS + "\",\"token_endpoint\":\"" + AS + "/token\","
                                + "\"token_endpoint_auth_methods_supported\":"
                                + "[\"client_secret_basic\"]}");
                case AS + "/token" -> authorizationServer(new Form(body), response);
                case MCP -> mcp(challenge == null ? null : challenge.getRawValue(), body,
                        response);
                default -> response.setStatus(Status.CLIENT_ERROR_NOT_FOUND);
            }
        }

        private void idp(Form form, Response response) {
            if (form.getFirstValue("grant_type").equals("refresh_token")) {
                refreshes.add(form);
                json(response, "{\"access_token\":\"idp-access\",\"token_type\":\"Bearer\","
                        + (answersIdToken ? "\"id_token\":\"" + idToken(IDP, subject,
                                "idp-client", 600) + "\"," : "")
                        + "\"refresh_token\":\"idp-refresh-" + (refreshes.size() + 1) + "\"}");
                return;
            }
            exchanges.add(form);
            if (exchangeError != null) {
                response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST);
                response.setEntity("{\"error\":\"" + exchangeError
                        + "\",\"error_description\":\"s3nsitive\"}", MediaType.APPLICATION_JSON);
                return;
            }
            Map<String, Object> claims = new LinkedHashMap<>();
            claims.put("client_id", "as-client");
            claims.put("scope", String.valueOf(form.getFirstValue("scope")));
            json(response, "{\"issued_token_type\":\"" + issuedType + "\",\"access_token\":\""
                    + jwt("oauth-id-jag+jwt", IDP, subject, form.getFirstValue("audience"), 300,
                            claims) + "\",\"token_type\":\"N_A\",\"expires_in\":300"
                    + (exchangeScope == null ? "" : ",\"scope\":\"" + exchangeScope + "\"") + "}");
        }

        private void authorizationServer(Form form, Response response) {
            trades.add(form);
            if (tradeError != null) {
                response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST);
                response.setEntity("{\"error\":\"" + tradeError + "\"}",
                        MediaType.APPLICATION_JSON);
                return;
            }
            // A refresh token it should not issue (ID-JAG draft §4.4.4) must be left alone
            json(response, "{\"access_token\":\"tok" + trades.size() + ":"
                    + form.getFirstValue("scope") + "\",\"token_type\":\"Bearer\","
                    + "\"expires_in\":3600,\"refresh_token\":\"as-refresh\"}");
        }

        private void mcp(String token, String body, Response response) {
            if (token == null) {
                response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
                response.getHeaders().add(new Header("WWW-Authenticate", "Bearer"));
                return;
            }
            JsonNode rpc = IkanosMappers.json().readTree(body);
            rpcs.add(rpc);
            tokens.add(token);
            if (neededScope != null && !token.contains(neededScope)) {
                response.setStatus(Status.CLIENT_ERROR_FORBIDDEN);
                response.getHeaders().add(new Header("WWW-Authenticate",
                        "Bearer error=\"insufficient_scope\", scope=\"" + neededScope + "\""));
                return;
            }
            String result = switch (rpc.path("method").asString()) {
                case "server/discover" -> "{\"supportedVersions\":[\"2026-07-28\"],"
                        + "\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"crm\","
                        + "\"version\":\"1\"},\"resultType\":\"complete\"}";
                case "tools/call" -> "{\"content\":[{\"type\":\"text\",\"text\":\"{}\"}],"
                        + "\"structuredContent\":{}}";
                default -> "{\"tools\":[{\"name\":\"get-contact\","
                        + "\"inputSchema\":{\"type\":\"object\"}}]}";
            };
            json(response, "{\"jsonrpc\":\"2.0\",\"id\":" + rpc.path("id") + ",\"result\":"
                    + result + "}");
        }

        private static void json(Response response, String body) {
            response.setStatus(Status.SUCCESS_OK);
            response.setEntity(body, MediaType.APPLICATION_JSON);
        }
    }

    private final Servers servers = new Servers();

    private static OAuth2Login login(String refreshToken, String idToken) {
        return new OAuth2Login(IDP, OAuth2Login.Registration.DECLARED, "idp-client", null, null,
                "clientSecretPost", List.of(), null, null, List.of("openid"), refreshToken, null,
                null, List.of("openid"), "user-1", idToken);
    }

    private static final OAuth2Login RENEWING = login("idp-refresh-1", null);

    private static IkanosSpec spec() throws Exception {
        return IkanosMappers.yaml().readValue("""
                ikanos: "%s"
                capability:
                  consumes:
                    - type: mcp
                      namespace: crm
                      endpoint: "%s"
                      authentication:
                        type: oauth2
                        grant: jwtBearer
                        issuer: "%s"
                        clientId: as-client
                        clientSecret: "{{AS_SECRET}}"
                        login: "{{LOGIN}}"
                        identityProvider:
                          issuer: "%s"
                          clientId: idp-client
                          clientSecret: "{{IDP_SECRET}}"
                      discovery: off
                      tools:
                        get-contact: { description: Retrieve one contact }
                  exposes:
                    - type: mcp
                      port: 3000
                      namespace: assistant
                      tools:
                        get-contact: { description: Retrieve one contact, call: crm.get-contact }
                """.formatted(VersionHelper.getSchemaVersion(), MCP, AS, IDP), IkanosSpec.class);
    }

    private static Map<String, Object> bindings(OAuth2Login login) {
        return Map.of("AS_SECRET", "as-secret", "IDP_SECRET", "idp-secret", "LOGIN",
                login.toJson());
    }

    private McpClientAdapter adapter(OAuth2Login login) throws Exception {
        IkanosSpec spec = spec();
        Capability capability = org.mockito.Mockito.mock(Capability.class);
        org.mockito.Mockito.when(capability.getBindings()).thenReturn(bindings(login));
        McpClientAdapter adapter = new McpClientAdapter(capability, (io.ikanos.spec.consumes.mcp.McpClientSpec) spec
                .getCapability().getConsumes().getFirst(), servers);
        adapter.start();
        return adapter;
    }

    private void call(McpClientAdapter adapter) throws Exception {
        adapter.prepare("get-contact", Map.of()).invoke();
    }

    private String refusal(McpClientAdapter adapter) {
        TokenUnavailableException e = assertThrows(TokenUnavailableException.class,
                () -> call(adapter));
        return String.valueOf(e.getCause() == null ? null : e.getCause().getMessage());
    }

    @Test
    void theIdentityShouldBeExchangedThenTradedForTheTokenOfTheServer() throws Exception {
        McpClientAdapter adapter = adapter(RENEWING);
        call(adapter);
        call(adapter);

        Form refresh = servers.refreshes.getFirst();
        assertEquals("idp-refresh-1", refresh.getFirstValue("refresh_token"));
        Form exchange = servers.exchanges.getFirst();
        assertEquals("urn:ietf:params:oauth:grant-type:token-exchange",
                exchange.getFirstValue("grant_type"));
        assertEquals("urn:ietf:params:oauth:token-type:id-jag",
                exchange.getFirstValue("requested_token_type"));
        assertEquals("urn:ietf:params:oauth:token-type:id_token",
                exchange.getFirstValue("subject_token_type"));
        assertEquals("user-1", SignedJWT.parse(exchange.getFirstValue("subject_token"))
                .getJWTClaimsSet().getSubject());
        assertEquals(AS, exchange.getFirstValue("audience"), "The issuer of the server's AS");
        assertEquals(RESOURCE, exchange.getFirstValue("resource"), "As its metadata writes it");
        assertEquals("crm.read", exchange.getFirstValue("scope"));
        assertEquals("idp-client", exchange.getFirstValue("client_id"));
        assertEquals("idp-secret", exchange.getFirstValue("client_secret"));

        Form trade = servers.trades.getFirst();
        assertEquals("urn:ietf:params:oauth:grant-type:jwt-bearer",
                trade.getFirstValue("grant_type"));
        SignedJWT grant = SignedJWT.parse(trade.getFirstValue("assertion"));
        assertEquals("oauth-id-jag+jwt", grant.getHeader().getType().getType());
        assertEquals(List.of(AS), grant.getJWTClaimsSet().getAudience());

        assertEquals(1, servers.trades.size(), "One token, shared by the calls");
        assertTrue(servers.tokens.stream().allMatch("tok1:crm.read"::equals));
        assertTrue(servers.rpcs.getLast().path("params").path("_meta")
                .path(RestletUpstreamTransport.META_CLIENT_CAPABILITIES).path("extensions")
                .has("io.modelcontextprotocol/enterprise-managed-authorization"));
    }

    @Test
    void eachServerShouldGetItsOwnCredentialsOnly() throws Exception {
        call(adapter(RENEWING));
        for (Sent request : servers.sent) {
            String text = request.url() + request.authorization() + request.body();
            if (!request.url().startsWith(IDP)) {
                IDP_ONLY.forEach(secret -> assertFalse(text.contains(secret), text));
            }
            if (!request.url().startsWith(AS)) {
                AS_ONLY.forEach(secret -> assertFalse(text.contains(secret), text));
            }
            if (request.url().equals(MCP)) {
                assertFalse(text.contains("eyJ"), "No assertion reaches the MCP server: " + text);
            }
        }
        // The ID token stays at the identity provider: only its grant is traded
        assertNull(servers.trades.getFirst().getFirst("subject_token"));
    }

    @Test
    void aStepUpShouldAskTheIdentityProviderForTheUnionWithoutAnotherSignIn() throws Exception {
        McpClientAdapter adapter = adapter(RENEWING);
        call(adapter);
        servers.neededScope = "crm.write";
        call(adapter);

        assertEquals("crm.read crm.write", servers.exchanges.get(1).getFirstValue("scope"));
        assertEquals("tok2:crm.read crm.write", servers.tokens.getLast());
        assertEquals(1, servers.refreshes.size(), "The ID token is still good");
    }

    @Test
    void scopesTheIdentityProviderNarrowedShouldNotBeAskedOfTheServer() throws Exception {
        servers.exchangeScope = "crm.lookup";
        call(adapter(RENEWING));
        assertEquals("crm.lookup", servers.trades.getFirst().getFirstValue("scope"));
    }

    @Test
    void aStepUpTheIdentityProviderRefusesShouldLeaveTheTokenInUse() throws Exception {
        McpClientAdapter adapter = adapter(RENEWING);
        call(adapter);
        servers.neededScope = "crm.admin";
        servers.exchangeError = "access_denied";
        for (int i = 0; i < 2; i++) {
            Exception e = assertThrows(Exception.class, () -> call(adapter));
            assertNotNull(InsufficientScopeException.find(e), e.toString());
        }
        assertEquals(2, servers.exchanges.size(), "The refused scopes are asked for once");
        servers.neededScope = null;
        call(adapter);
        assertEquals("tok1:crm.read", servers.tokens.getLast());
    }

    @Test
    void refusalsShouldSayWhoDecidesAndQuoteNothing() throws Exception {
        try (LogCapture logs = new LogCapture()) {
            servers.exchangeError = "access_denied";
            String denied = refusal(adapter(RENEWING));
            assertTrue(denied.contains(IDP) && denied.contains("its administrator decides"),
                    denied);
            servers.exchangeError = "invalid_target";
            assertTrue(refusal(adapter(RENEWING)).contains(AS));
            servers.exchangeError = "insufficient_user_authentication";
            assertTrue(refusal(adapter(RENEWING)).contains("sign in again with ikanos auth login"));
            servers.exchangeError = null;
            servers.tradeError = "invalid_grant";
            String untrusted = refusal(adapter(RENEWING));
            assertTrue(untrusted.contains("must trust that issuer"), untrusted);
            assertFalse(untrusted.contains("sign in again"), untrusted);

            String all = String.join("\n", logs.messages());
            for (String secret : List.of("idp-refresh", "idp-secret", "as-secret", "s3nsitive",
                    "eyJ", "as-refresh")) {
                assertFalse(all.contains(secret), secret + " in " + all);
            }
        }
    }

    @Test
    void anotherTokenThanAnIdJagShouldNotReachTheAuthorizationServer() throws Exception {
        servers.issuedType = "urn:ietf:params:oauth:token-type:access_token";
        String message = refusal(adapter(RENEWING));
        assertTrue(message.contains("without an ID-JAG"), message);
        assertTrue(servers.trades.isEmpty());
    }

    @Test
    void metadataOfAnotherIssuerShouldStopEverything() throws Exception {
        servers.idpIssuer = "https://evil.example.com";
        String message = refusal(adapter(RENEWING));
        assertTrue(message.contains("declares another issuer"), message);
        assertTrue(servers.refreshes.isEmpty() && servers.exchanges.isEmpty()
                && servers.trades.isEmpty());
    }

    @Test
    void anIdTokenOfAnotherUserShouldNotBeExchanged() throws Exception {
        servers.subject = "user-2";
        String message = refusal(adapter(RENEWING));
        assertTrue(message.contains("another user"), message);
        assertFalse(message.contains("user-1") || message.contains("user-2"), message);
        assertTrue(servers.exchanges.isEmpty());
    }

    @Test
    void aRefreshWithoutAnIdTokenShouldKeepTheRotatedRefreshToken() throws Exception {
        servers.answersIdToken = false;
        McpClientAdapter adapter = adapter(RENEWING);
        assertTrue(refusal(adapter).contains("without a new id_token"));
        servers.answersIdToken = true;
        Thread.sleep(1_100);
        call(adapter);
        assertEquals("idp-refresh-2", servers.refreshes.get(1).getFirstValue("refresh_token"));
    }

    @Test
    void aLoginWithoutARefreshTokenShouldServeUntilItsIdTokenExpires() throws Exception {
        call(adapter(login(null, idToken(IDP, "user-1", "idp-client", 600))));
        assertTrue(servers.refreshes.isEmpty());
        assertEquals(1, servers.trades.size());

        String message = refusal(adapter(login(null, idToken(IDP, "user-1", "idp-client", -1))));
        assertTrue(message.contains("expired") && message.contains("sign in again with"), message);
        assertEquals(1, servers.exchanges.size());
    }

    @Test
    void aLoginAtAnotherIdentityProviderShouldFailTheLoad() throws Exception {
        IkanosSpec spec = spec();
        assertEquals(List.of(), ConsumedOAuth2Checks.findBindingErrors(spec, bindings(RENEWING)));
        OAuth2Login elsewhere = new OAuth2Login("https://other.idp.example",
                OAuth2Login.Registration.DECLARED, "idp-client", null, null, "none", List.of(),
                null, null, List.of(), "idp-refresh-1", null, null);
        List<String> errors = ConsumedOAuth2Checks.findBindingErrors(spec, bindings(elsewhere));
        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.getFirst().contains("https://other.idp.example"), errors.toString());

        List<String> missing = new ArrayList<>(ConsumedOAuth2Checks.findMissingLogins(spec,
                Map.of("AS_SECRET", "a", "IDP_SECRET", "b")));
        assertTrue(missing.getFirst().contains("no login at " + IDP), missing.toString());
    }
}
