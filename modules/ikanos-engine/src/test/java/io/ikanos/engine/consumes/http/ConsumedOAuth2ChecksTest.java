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
package io.ikanos.engine.consumes.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import io.ikanos.validation.ConsumedTemplateValidator;
import io.ikanos.engine.consumes.oauth2.TestKeys;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.ContractClientSpec;
import io.ikanos.spec.consumes.graphql.GraphqlClientSpec;
import io.ikanos.spec.consumes.grpc.GrpcClientSpec;
import io.ikanos.spec.consumes.http.ConsumedIdentityProviderSpec;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.http.ConsumedTokenExchangeSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.consumes.http.OAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientToolSpec;
import io.ikanos.spec.consumes.smithy.SmithyClientSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * Load-time checks of a consumed {@code oauth2} authentication (#260).
 */
class ConsumedOAuth2ChecksTest {

    private static ConsumedOAuth2AuthenticationSpec valid() {
        ConsumedOAuth2AuthenticationSpec spec = new ConsumedOAuth2AuthenticationSpec();
        spec.setGrant("clientCredentials");
        spec.setTokenEndpoint("https://idp.example.com/token");
        spec.setClientId("{{CLIENT_ID}}");
        spec.setClientSecret("{{CLIENT_SECRET}}");
        return spec;
    }

    private static final HttpClientSpec HTTP =
            new HttpClientSpec("crm", "https://crm.example.com", null);

    private static McpClientSpec mcp() {
        return new McpClientSpec("billing", "https://billing.example.com/mcp");
    }

    @Test
    void unsupportedShouldAcceptClientSecretsOnHttpAndMcp() {
        assertNull(ConsumedOAuth2Checks.unsupported(HTTP, valid()));
        ConsumedOAuth2AuthenticationSpec post = valid();
        post.setClientAuthentication("clientSecretPost");
        assertNull(ConsumedOAuth2Checks.unsupported(mcp(), post));
    }

    private static List<ContractClientSpec> contractClients() {
        GrpcClientSpec grpc = new GrpcClientSpec();
        grpc.setNamespace("orders");
        GraphqlClientSpec graphql = new GraphqlClientSpec();
        graphql.setNamespace("tracker");
        SmithyClientSpec smithy = new SmithyClientSpec();
        smithy.setNamespace("weather");
        return List.of(grpc, graphql, smithy);
    }

    @Test
    void unsupportedShouldAcceptOAuth2OnGrpcGraphqlAndSmithy() {
        for (ContractClientSpec client : contractClients()) {
            assertNull(ConsumedOAuth2Checks.unsupported(client, valid()), client.getType());
        }
    }

    @Test
    void unsupportedShouldHoldAContractAdapterToTheRulesOfAnHttpOne() {
        ConsumedOAuth2AuthenticationSpec discovered = valid();
        discovered.setTokenEndpoint(null);
        discovered.setIssuer("https://idp.example.com");
        ConsumedOAuth2AuthenticationSpec resource = valid();
        resource.setResource("https://orders.example.com");

        for (ContractClientSpec client : contractClients()) {
            assertTrue(ConsumedOAuth2Checks.unsupported(client, discovered)
                    .contains("tokenEndpoint"), client.getType() + " discovers nothing");
            assertTrue(ConsumedOAuth2Checks.unsupported(client, resource).contains("resource"),
                    client.getType());
        }
    }

    @Test
    void findBindingErrorsShouldCheckTheOAuth2OfAContractAdapter() throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue("""
                ikanos: "%s"
                capability:
                  consumes:
                    - namespace: orders
                      type: grpc
                      endpoint: "http://localhost:50051"
                      descriptorSet: ./orders.binpb
                      service: test.orders.OrderService
                      authentication:
                        type: oauth2
                        grant: clientCredentials
                        tokenEndpoint: "http://idp.example.com/token"
                        clientId: "{{auth.claims.sub}}"
                        clientSecret: "{{CLIENT_SECRET}}"
                      procedures: {}
                  exposes: []
                """.formatted(VersionHelper.getSchemaVersion()), IkanosSpec.class);

        List<String> errors = ConsumedOAuth2Checks.findBindingErrors(spec,
                Map.of("CLIENT_SECRET", "s"));

        assertEquals(2, errors.size(), errors.toString());
        assertTrue(errors.stream().anyMatch(error -> error.contains("client ID")),
                errors.toString());
        assertTrue(errors.stream().anyMatch(error -> error.contains("https://")),
                errors.toString());
    }

    @Test
    void unsupportedShouldLetAnMcpAdapterDiscoverItsTokenEndpointButNotAnHttpOne() {
        ConsumedOAuth2AuthenticationSpec discovered = valid();
        discovered.setTokenEndpoint(null);
        discovered.setIssuer("https://idp.example.com");

        assertNull(ConsumedOAuth2Checks.unsupported(mcp(), discovered));
        assertTrue(ConsumedOAuth2Checks.unsupported(HTTP, discovered).contains("tokenEndpoint"));
    }

    @Test
    void unsupportedShouldRequireAnIssuerWhenAnMcpAdapterDiscoversItsTokenEndpoint() {
        ConsumedOAuth2AuthenticationSpec noIssuer = valid();
        noIssuer.setTokenEndpoint(null);

        String refusal = ConsumedOAuth2Checks.unsupported(mcp(), noIssuer);

        assertTrue(refusal != null && refusal.contains("issuer"), refusal);
    }

    @Test
    void unsupportedShouldRequireATokenEndpointAndASecretOnHttp() {
        ConsumedOAuth2AuthenticationSpec noEndpoint = valid();
        noEndpoint.setTokenEndpoint(null);
        assertTrue(ConsumedOAuth2Checks.unsupported(HTTP, noEndpoint).contains("tokenEndpoint"));

        ConsumedOAuth2AuthenticationSpec noSecret = valid();
        noSecret.setClientAuthentication("clientSecretBasic");
        noSecret.setClientSecret(null);
        assertTrue(ConsumedOAuth2Checks.unsupported(HTTP, noSecret).contains("clientSecret"));
    }

    @Test
    void unsupportedShouldRefuseReservedParametersAndResourceOnHttp() {
        ConsumedOAuth2AuthenticationSpec reserved = valid();
        reserved.setTokenRequestParameters(Map.of("client_secret", "x"));
        assertTrue(ConsumedOAuth2Checks.unsupported(HTTP, reserved).contains("client_secret"));

        ConsumedOAuth2AuthenticationSpec mcpResource = valid();
        mcpResource.setTokenRequestParameters(Map.of("resource", "https://x"));
        assertNull(ConsumedOAuth2Checks.unsupported(HTTP, mcpResource));
        assertTrue(ConsumedOAuth2Checks.unsupported(mcp(), mcpResource).contains("resource"));

        ConsumedOAuth2AuthenticationSpec httpResource = valid();
        httpResource.setResource("https://crm.example.com");
        assertTrue(ConsumedOAuth2Checks.unsupported(HTTP, httpResource).contains("resource"));
    }

    @Test
    void unsupportedShouldRefuseAnUnknownPropagation() {
        ConsumedOAuth2AuthenticationSpec spec = valid();
        spec.setPropagation("impersonate");
        assertTrue(ConsumedOAuth2Checks.unsupported(HTTP, spec).contains("impersonate"));
        spec.setPropagation("service");
        assertNull(ConsumedOAuth2Checks.unsupported(HTTP, spec));
    }

    private static ConsumedOAuth2AuthenticationSpec exchange(String protocol) {
        ConsumedOAuth2AuthenticationSpec spec = valid();
        spec.setGrant(null);
        spec.setPropagation("exchange");
        ConsumedTokenExchangeSpec exchange = new ConsumedTokenExchangeSpec();
        exchange.setProtocol(protocol);
        spec.setTokenExchange(exchange);
        return spec;
    }

    private static McpClientSpec modernMcp() {
        McpClientSpec mcp = mcp();
        mcp.setProtocolVersion("modern");
        mcp.setDiscovery("off");
        return mcp;
    }

    @Test
    void unsupportedShouldAcceptTheExchangeOnEveryAdapterThatTakesOAuth2() {
        ConsumedOAuth2AuthenticationSpec entra = exchange("entraOnBehalfOf");
        entra.setScopes(List.of("api://crm/.default"));
        List<ClientSpec> clients = new ArrayList<>(contractClients());
        clients.add(HTTP);
        clients.add(modernMcp());
        for (ClientSpec client : clients) {
            assertNull(ConsumedOAuth2Checks.unsupported(client, exchange(null)), client.getType());
            assertNull(ConsumedOAuth2Checks.unsupported(client, entra), client.getType());
        }
    }

    private static void assertRefused(ClientSpec client, ConsumedOAuth2AuthenticationSpec spec,
            Consumer<ConsumedOAuth2AuthenticationSpec> change, String word) {
        change.accept(spec);
        String problem = ConsumedOAuth2Checks.unsupported(client, spec);
        assertTrue(problem != null && problem.contains(word), word + ": " + problem);
    }

    @Test
    void unsupportedShouldRefuseWhatDoesNotGoWithTheExchange() {
        assertRefused(HTTP, exchange(null), s -> s.setGrant("clientCredentials"), "no grant");
        assertRefused(HTTP, exchange(null), s -> s.setPropagation(null), "tokenExchange");
        assertRefused(HTTP, exchange(null), s -> s.setClientId(null), "clientId");
        assertRefused(HTTP, exchange(null), s -> s.setRefreshToken("{{R}}"), "refreshToken");
        assertRefused(HTTP, exchange(null), s -> s.setLogin("{{L}}"), "login");
        assertRefused(HTTP, exchange(null), s -> s.setIdentityProvider(
                new ConsumedIdentityProviderSpec()), "identityProvider");
        assertRefused(HTTP, exchange(null), s -> {
            s.setClientSecret(null);
            s.setClientAuthentication("none");
        }, "clientAuthentication none");
        for (String name : List.of("subject_token", "audience", "resource", "assertion",
                "requested_token_use", "actor_token")) {
            assertRefused(HTTP, exchange(null), s -> s.setTokenRequestParameters(
                    Map.of(name, "x")), name);
        }
        assertRefused(HTTP, exchange("kerberos"), s -> { }, "kerberos");
        assertRefused(HTTP, exchange(null), s -> s.getTokenExchange()
                .setRequestedTokenType("refreshToken"), "refreshToken");
    }

    @Test
    void unsupportedShouldRefuseWhatDoesNotGoWithTheEntraFlow() {
        assertRefused(HTTP, exchange("entraOnBehalfOf"), s -> { }, "needs scopes");
        List<Consumer<ConsumedTokenExchangeSpec>> fields = List.of(e -> e.setAudience("crm"),
                e -> e.setResource("https://crm.example.com"),
                e -> e.setRequestedTokenType("jwt"));
        for (Consumer<ConsumedTokenExchangeSpec> field : fields) {
            assertRefused(HTTP, exchange("entraOnBehalfOf"), s -> {
                s.setScopes(List.of("api://crm/.default"));
                field.accept(s.getTokenExchange());
            }, "takes no audience");
        }
    }

    @Test
    void unsupportedShouldRefuseTheExchangeOnAnMcpAdapterWithSharedState() {
        McpClientSpec auto = modernMcp();
        auto.setProtocolVersion(null);
        assertRefused(auto, exchange(null), s -> { }, "protocolVersion: modern");
        McpClientSpec verify = modernMcp();
        verify.setDiscovery(null);
        assertRefused(verify, exchange(null), s -> { }, "discovery: off");
        assertRefused(modernMcp(), exchange(null), s -> s.getTokenExchange()
                .setResource("https://billing.example.com/mcp"), "resource");
    }

    @Test
    void unsupportedShouldRefuseTheExposedFormOnAConsumedAdapter() {
        OAuth2AuthenticationSpec exposed = new OAuth2AuthenticationSpec();
        exposed.setAuthorizationServerUri("https://idp.example.com");
        assertTrue(ConsumedOAuth2Checks.unsupported(HTTP, exposed).contains("exposed form"));
    }

    private static IkanosSpec spec(String authentication) throws Exception {
        return IkanosMappers.lenientYaml().readValue("""
                ikanos: "%s"
                capability:
                  consumes:
                    - namespace: crm
                      type: http
                      baseUri: "https://crm.example.com"
                      authentication:
                %s
                      resources:
                        items:
                          path: "/items"
                          operations:
                            list:
                              method: GET
                  exposes: []
                """.formatted(VersionHelper.getSchemaVersion(), authentication.indent(8)),
                IkanosSpec.class);
    }

    private static IkanosSpec mcpSpec(String issuer) throws Exception {
        return IkanosMappers.lenientYaml().readValue("""
                ikanos: "%s"
                capability:
                  consumes:
                    - namespace: billing
                      type: mcp
                      endpoint: "https://billing.example.com/mcp"
                      authentication:
                        type: oauth2
                        grant: clientCredentials
                        issuer: "%s"
                        clientId: "billing"
                        clientSecret: "{{CLIENT_SECRET}}"
                  exposes: []
                """.formatted(VersionHelper.getSchemaVersion(), issuer), IkanosSpec.class);
    }

    @Test
    void findBindingErrorsShouldRefuseAVariableNoBindingGives() throws Exception {
        IkanosSpec spec = spec("""
                type: oauth2
                grant: clientCredentials
                tokenEndpoint: "https://idp.example.com/token"
                clientId: "{{auth.claims.sub}}"
                clientSecret: "{{CLIENT_SECRET}}"
                """);

        List<String> errors = ConsumedOAuth2Checks.findBindingErrors(spec,
                Map.of("CLIENT_SECRET", "s"));

        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("client ID") && errors.get(0).contains("bindings only"),
                errors.get(0));
    }

    @Test
    void findBindingErrorsShouldRefuseATokenEndpointThatResolvesToRemoteHttp() throws Exception {
        IkanosSpec spec = spec("""
                type: oauth2
                grant: clientCredentials
                tokenEndpoint: "{{TOKEN_URL}}"
                clientId: "crm"
                clientSecret: "{{CLIENT_SECRET}}"
                """);

        List<String> remote = ConsumedOAuth2Checks.findBindingErrors(spec,
                Map.of("TOKEN_URL", "http://idp.example.com/token", "CLIENT_SECRET", "s"));
        List<String> loopback = ConsumedOAuth2Checks.findBindingErrors(spec,
                Map.of("TOKEN_URL", "http://localhost:8180/token", "CLIENT_SECRET", "s"));
        List<String> userinfo = ConsumedOAuth2Checks.findBindingErrors(spec,
                Map.of("TOKEN_URL", "http://localhost:x@evil.com/token", "CLIENT_SECRET", "s"));

        assertEquals(1, remote.size(), remote.toString());
        assertTrue(remote.get(0).contains("https://"));
        assertTrue(loopback.isEmpty(), loopback.toString());
        assertEquals(1, userinfo.size(), userinfo.toString());
    }

    @Test
    void findBindingErrorsShouldRefuseAnIssuerThatResolvesToPlainHttp() throws Exception {
        IkanosSpec spec = mcpSpec("{{ISSUER}}");

        List<String> remote = ConsumedOAuth2Checks.findBindingErrors(spec,
                Map.of("ISSUER", "http://idp.example.com", "CLIENT_SECRET", "s"));
        List<String> loopback = ConsumedOAuth2Checks.findBindingErrors(spec,
                Map.of("ISSUER", "http://localhost:8180/realms/r", "CLIENT_SECRET", "s"));
        List<String> secure = ConsumedOAuth2Checks.findBindingErrors(spec,
                Map.of("ISSUER", "https://idp.example.com", "CLIENT_SECRET", "s"));

        assertEquals(1, remote.size(), remote.toString());
        assertTrue(remote.get(0).contains("issuer must resolve to an https://"), remote.get(0));
        assertEquals(1, loopback.size(), loopback.toString());
        assertTrue(secure.isEmpty(), secure.toString());
    }

    // ─── allowLoopbackHttpDiscovery (#1337) ───────────────────────────────────────────────────

    private static IkanosSpec loopbackSpec(String endpoint, String issuer) throws Exception {
        return IkanosMappers.lenientYaml().readValue("""
                ikanos: "%s"
                capability:
                  consumes:
                    - namespace: harness
                      type: mcp
                      endpoint: "%s"
                      authentication:
                        type: oauth2
                        grant: clientCredentials
                        issuer: "%s"
                        allowLoopbackHttpDiscovery: true
                        clientId: "harness"
                        clientSecret: "{{CLIENT_SECRET}}"
                  exposes: []
                """.formatted(VersionHelper.getSchemaVersion(), endpoint, issuer),
                IkanosSpec.class);
    }

    private static final Map<String, Object> SECRET = Map.of("CLIENT_SECRET", "s");

    @Test
    void unsupportedShouldRefuseAllowLoopbackHttpDiscoveryOnAnHttpAdapter() {
        ConsumedOAuth2AuthenticationSpec flagged = valid();
        flagged.setAllowLoopbackHttpDiscovery(true);

        String refusal = ConsumedOAuth2Checks.unsupported(HTTP, flagged);

        assertTrue(refusal != null && refusal.contains("allowLoopbackHttpDiscovery"), refusal);
    }

    @Test
    void unsupportedShouldRefuseAllowLoopbackHttpDiscoveryWithADeclaredTokenEndpoint() {
        ConsumedOAuth2AuthenticationSpec flagged = valid();
        flagged.setAllowLoopbackHttpDiscovery(true);

        String refusal = ConsumedOAuth2Checks.unsupported(mcp(), flagged);

        assertTrue(refusal != null && refusal.contains("leave out tokenEndpoint"), refusal);
    }

    @Test
    void unsupportedShouldAcceptAllowLoopbackHttpDiscoveryOnAnMcpAdapterThatDiscovers() {
        ConsumedOAuth2AuthenticationSpec flagged = valid();
        flagged.setTokenEndpoint(null);
        flagged.setIssuer("http://localhost:9001");
        flagged.setAllowLoopbackHttpDiscovery(true);

        assertNull(ConsumedOAuth2Checks.unsupported(
                new McpClientSpec("harness", "http://localhost:9000/mcp"), flagged));
    }

    @Test
    void findBindingErrorsShouldRefuseAllowLoopbackHttpDiscoveryOnARemoteEndpoint()
            throws Exception {
        List<String> errors = ConsumedOAuth2Checks.findBindingErrors(
                loopbackSpec("https://mcp.example.com/mcp", "https://idp.example.com"), SECRET);

        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("only for an endpoint on the loopback interface"),
                errors.get(0));
    }

    @Test
    void findBindingErrorsShouldRefuseAllowLoopbackHttpDiscoveryOnABoundRemoteEndpoint()
            throws Exception {
        IkanosSpec spec = loopbackSpec("{{MCP_URL}}", "http://localhost:9001");

        List<String> remote = ConsumedOAuth2Checks.findBindingErrors(spec,
                Map.of("MCP_URL", "http://localhost.evil.com/mcp", "CLIENT_SECRET", "s"));
        List<String> userinfo = ConsumedOAuth2Checks.findBindingErrors(spec,
                Map.of("MCP_URL", "http://localhost:pw@evil.com/mcp", "CLIENT_SECRET", "s"));

        assertEquals(1, remote.size(), remote.toString());
        assertEquals(1, userinfo.size(), userinfo.toString());
    }

    @Test
    void findBindingErrorsShouldAcceptLoopbackHttpIssuerWithTheFlagOnALoopbackEndpoint()
            throws Exception {
        for (String host : List.of("localhost", "127.0.0.1", "127.1.2.3", "[::1]")) {
            List<String> errors = ConsumedOAuth2Checks.findBindingErrors(
                    loopbackSpec("http://" + host + ":9000/mcp", "http://" + host + ":9001"),
                    SECRET);
            assertTrue(errors.isEmpty(), host + ": " + errors);
        }
    }

    @Test
    void findBindingErrorsShouldRefuseAPlainHttpRemoteIssuerEvenWithTheFlag() throws Exception {
        List<String> errors = ConsumedOAuth2Checks.findBindingErrors(
                loopbackSpec("http://localhost:9000/mcp", "http://idp.example.com"), SECRET);

        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("http:// on the loopback interface"), errors.get(0));
    }

    @Test
    void findBindingErrorsShouldStillAcceptAnHttpsIssuerWithTheFlag() throws Exception {
        List<String> errors = ConsumedOAuth2Checks.findBindingErrors(
                loopbackSpec("http://localhost:9000/mcp", "https://idp.example.com"), SECRET);

        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void findBindingErrorsShouldNameTheFlagWhenALoopbackHttpIssuerLacksIt() throws Exception {
        List<String> errors = ConsumedOAuth2Checks.findBindingErrors(
                mcpSpec("http://localhost:9001"), SECRET);

        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("allowLoopbackHttpDiscovery"), errors.get(0));
    }

    @Test
    void findBindingErrorsShouldIgnoreOtherCredentialTypes() throws Exception {
        IkanosSpec spec = spec("""
                type: bearer
                token: "{{MISSING}}"
                """);
        assertTrue(ConsumedOAuth2Checks.findBindingErrors(spec, Map.of()).isEmpty());
        assertFalse(ConsumedTemplateValidator.findUnboundCredentials(spec, Map.of()).isEmpty(),
                "A bearer token keeps its warning");
    }

    @Test
    void unboundOAuth2CredentialShouldBeAnErrorRatherThanAWarning() throws Exception {
        IkanosSpec spec = spec("""
                type: oauth2
                grant: clientCredentials
                tokenEndpoint: "https://idp.example.com/token"
                clientId: "crm"
                clientSecret: "{{MISSING}}"
                """);
        assertTrue(ConsumedTemplateValidator.findUnboundCredentials(spec, Map.of()).isEmpty());
        assertEquals(1, ConsumedOAuth2Checks.findBindingErrors(spec, Map.of()).size());
    }

    private static ConsumedOAuth2AuthenticationSpec privateKeyJwt() {
        ConsumedOAuth2AuthenticationSpec spec = valid();
        spec.setClientSecret(null);
        spec.setClientAuthentication("privateKeyJwt");
        spec.setPrivateKey("{{KEY}}");
        spec.setSigningAlgorithm("RS384");
        return spec;
    }

    @Test
    void unsupportedShouldAcceptPrivateKeyJwtWithAKeyAndAnAlgorithm() {
        assertNull(ConsumedOAuth2Checks.unsupported(HTTP, privateKeyJwt()));
        assertNull(ConsumedOAuth2Checks.unsupported(mcp(), privateKeyJwt()));
    }

    @Test
    void unsupportedShouldRequireTheKeyAndAlgorithmOfPrivateKeyJwt() {
        ConsumedOAuth2AuthenticationSpec noKey = privateKeyJwt();
        noKey.setPrivateKey(null);
        assertTrue(ConsumedOAuth2Checks.unsupported(HTTP, noKey).contains("privateKey"));

        ConsumedOAuth2AuthenticationSpec noAlgorithm = privateKeyJwt();
        noAlgorithm.setSigningAlgorithm("HS256");
        assertTrue(ConsumedOAuth2Checks.unsupported(HTTP, noAlgorithm)
                .contains("signingAlgorithm"));
    }

    private static final String JWT_AUTH = """
            type: oauth2
            grant: clientCredentials
            tokenEndpoint: "https://idp.example.com/token"
            clientId: "crm"
            clientAuthentication: privateKeyJwt
            privateKey: "{{KEY}}"
            signingAlgorithm: RS256
            """;

    @Test
    void findBindingErrorsShouldRefuseAnAssertionAudienceOrKeyIdThatNoBindingGives()
            throws Exception {
        String pem = TestKeys.pem(TestKeys.rsa(2048).getPrivate());

        String extra = "assertionAudience: \"{{ISSUER}}\"\nkeyId: \"{{KID}}\"\n";

        List<String> errors = ConsumedOAuth2Checks.findBindingErrors(spec(JWT_AUTH + extra),
                Map.of("KEY", pem));

        assertEquals(2, errors.size(), errors.toString());
        String all = String.join(" | ", errors);
        assertTrue(all.contains("assertion audience uses ISSUER"), all);
        assertTrue(all.contains("key ID uses KID"), all);
        assertTrue(ConsumedOAuth2Checks.findBindingErrors(spec(JWT_AUTH + extra),
                Map.of("KEY", pem, "ISSUER", "https://idp.example.com", "KID", "k1")).isEmpty());
    }

    @Test
    void findBindingErrorsShouldAcceptAMatchingPkcs8Key() throws Exception {
        String pem = TestKeys.pem(TestKeys.rsa(2048).getPrivate());

        assertTrue(ConsumedOAuth2Checks.findBindingErrors(spec(JWT_AUTH), Map.of("KEY", pem))
                .isEmpty());
    }

    @Test
    void findBindingErrorsShouldRefuseAPkcs1KeyWithTheCommandThatConvertsIt() throws Exception {
        String pkcs1 = TestKeys.pem("RSA PRIVATE KEY",
                TestKeys.rsa(2048).getPrivate().getEncoded());

        List<String> errors = ConsumedOAuth2Checks.findBindingErrors(spec(JWT_AUTH),
                Map.of("KEY", pkcs1));

        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("crm authentication private key")
                && errors.get(0).contains("openssl pkcs8"), errors.get(0));
    }

    @Test
    void findBindingErrorsShouldRefuseAKeyThatDoesNotMatchTheAlgorithm() throws Exception {
        String ec = TestKeys.pem(TestKeys.ec("secp256r1").getPrivate());

        List<String> errors = ConsumedOAuth2Checks.findBindingErrors(spec(JWT_AUTH),
                Map.of("KEY", ec));

        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("RS256"), errors.get(0));
    }

    private static ConsumedOAuth2AuthenticationSpec refresh(String method) {
        ConsumedOAuth2AuthenticationSpec spec = valid();
        spec.setGrant("refreshToken");
        spec.setRefreshToken("{{REFRESH}}");
        spec.setClientAuthentication(method);
        if ("none".equals(method)) {
            spec.setClientSecret(null);
        }
        return spec;
    }

    @Test
    void unsupportedShouldAcceptTheRefreshTokenGrant() {
        assertNull(ConsumedOAuth2Checks.unsupported(HTTP, refresh("clientSecretBasic")));
        assertNull(ConsumedOAuth2Checks.unsupported(HTTP, refresh("none")));
    }

    @Test
    void unsupportedShouldTieTheRefreshTokenToItsGrant() {
        ConsumedOAuth2AuthenticationSpec noToken = refresh("clientSecretBasic");
        noToken.setRefreshToken(null);
        assertTrue(ConsumedOAuth2Checks.unsupported(HTTP, noToken).contains("needs a refreshToken"));

        ConsumedOAuth2AuthenticationSpec extra = valid();
        extra.setRefreshToken("{{REFRESH}}");
        assertTrue(ConsumedOAuth2Checks.unsupported(HTTP, extra).contains("only for the"));
    }

    @Test
    void unsupportedShouldRefuseNoneOutsideTheRefreshTokenGrantOrWithACredential() {
        ConsumedOAuth2AuthenticationSpec clientCredentials = valid();
        clientCredentials.setClientSecret(null);
        clientCredentials.setClientAuthentication("none");
        assertTrue(ConsumedOAuth2Checks.unsupported(HTTP, clientCredentials)
                .contains("only for the refreshToken, authorizationCode and jwtBearer grants"));

        ConsumedOAuth2AuthenticationSpec withSecret = refresh("none");
        withSecret.setClientSecret("{{SECRET}}");
        assertTrue(ConsumedOAuth2Checks.unsupported(HTTP, withSecret).contains("sends no"));
    }

    @Test
    void unsupportedShouldRefuseARefreshTokenThatIsNotExactlyOneBindsReference() {
        ConsumedOAuth2AuthenticationSpec literal = refresh("clientSecretBasic");
        literal.setRefreshToken("rt-literal");
        assertTrue(ConsumedOAuth2Checks.unsupported(HTTP, literal)
                .contains("exactly one binds reference"));
        assertFalse(ConsumedOAuth2Checks.unsupported(HTTP, literal).contains("rt-literal"));

        ConsumedOAuth2AuthenticationSpec wrapped = refresh("clientSecretBasic");
        wrapped.setRefreshToken("Bearer {{REFRESH}}");
        assertTrue(ConsumedOAuth2Checks.unsupported(HTTP, wrapped) != null);
    }

    private static ConsumedOAuth2AuthenticationSpec login() {
        ConsumedOAuth2AuthenticationSpec spec = new ConsumedOAuth2AuthenticationSpec();
        spec.setGrant("authorizationCode");
        spec.setLogin("{{LOGIN}}");
        return spec;
    }

    private static ConsumedOAuth2AuthenticationSpec declaredLogin() {
        ConsumedOAuth2AuthenticationSpec spec = login();
        spec.setIssuer("https://idp.example.com");
        spec.setAuthorizationEndpoint("https://idp.example.com/authorize");
        spec.setTokenEndpoint("https://idp.example.com/token");
        spec.setClientId("crm-client");
        return spec;
    }

    @Test
    void unsupportedShouldAcceptAuthorizationCodeDeclaredEverywhereAndDiscoveredOnMcp() {
        assertNull(ConsumedOAuth2Checks.unsupported(HTTP, declaredLogin()));
        assertNull(ConsumedOAuth2Checks.unsupported(mcp(), declaredLogin()));
        assertNull(ConsumedOAuth2Checks.unsupported(mcp(), login()));
        for (ContractClientSpec client : contractClients()) {
            assertNull(ConsumedOAuth2Checks.unsupported(client, declaredLogin()),
                    client.getType());
        }
        assertTrue(ConsumedOAuth2Checks.unsupported(HTTP, login())
                .contains("authorizationEndpoint"));
    }

    @Test
    void unsupportedShouldRefuseEachMisuseOfAuthorizationCode() {
        assertLoginProblem("exactly one binds reference", spec -> spec.setLogin("written here"));
        assertLoginProblem("needs a clientId", spec -> spec.setClientId(null));
        assertLoginProblem("needs an issuer", spec -> spec.setIssuer(null));
        assertLoginProblem("discovers its", spec -> spec.setRegistration("none"));
        assertLoginProblem("'state'",
                spec -> spec.setAuthorizationRequestParameters(Map.of("state", "x")));
        assertLoginProblem("'code_verifier'",
                spec -> spec.setTokenRequestParameters(Map.of("code_verifier", "x")));
        assertLoginProblem("only for the refreshToken grant",
                spec -> spec.setRefreshToken("{{RT}}"));
        ConsumedOAuth2AuthenticationSpec other = valid();
        other.setLogin("{{LOGIN}}");
        assertTrue(ConsumedOAuth2Checks.unsupported(HTTP, other).contains("login is only for"));
        ConsumedOAuth2AuthenticationSpec orphan = login();
        orphan.setClientSecret("{{S}}");
        assertTrue(ConsumedOAuth2Checks.unsupported(mcp(), orphan).contains("declared clientId"));
    }

    private static void assertLoginProblem(String expected,
            java.util.function.Consumer<ConsumedOAuth2AuthenticationSpec> change) {
        ConsumedOAuth2AuthenticationSpec spec = declaredLogin();
        change.accept(spec);
        String problem = ConsumedOAuth2Checks.unsupported(HTTP, spec);
        assertTrue(problem != null && problem.contains(expected), expected + ": " + problem);
    }

    @Test
    void findSignInErrorsShouldNotAskForTheLoginItIsAboutToObtain() {
        McpClientSpec client = mcp();
        ConsumedOAuth2AuthenticationSpec spec = login();
        spec.setClientMetadataUrl("https://ikanos.example.com/client.json");
        client.setAuthentication(spec);
        assertEquals(List.of(), ConsumedOAuth2Checks.findSignInErrors(client, Map.of()));
        assertEquals(List.of(), ConsumedOAuth2Checks.findSignInErrors(client,
                Map.of("LOGIN", "of an earlier version")));
        spec.setClientMetadataUrl("https://ikanos.example.com");
        assertEquals(1, ConsumedOAuth2Checks.findSignInErrors(client, Map.of()).size());
    }

    @Test
    void findSignInErrorsShouldNotNameTheDiscoveryFlagForADeclaredIssuer() {
        McpClientSpec client = mcp();
        ConsumedOAuth2AuthenticationSpec spec = declaredLogin();
        client.setAuthentication(spec);
        spec.setIssuer("http://localhost:9000");
        assertEquals(List.of(), ConsumedOAuth2Checks.findSignInErrors(client, Map.of()));
        spec.setIssuer("http://idp.example.com");
        List<String> errors = ConsumedOAuth2Checks.findSignInErrors(client, Map.of());
        assertEquals(1, errors.size(), errors.toString());
        assertFalse(errors.getFirst().contains("allowLoopbackHttpDiscovery"), errors.toString());
    }

    @Test
    void invalidClientMetadataUrlShouldRefuseWhatCannotBeAClientId() {
        assertNull(ConsumedOAuth2Checks.invalidClientMetadataUrl("https://a.example.com/c.json"));
        for (String url : List.of("http://a.example.com/c.json", "https://a.example.com",
                "https://a.example.com/x/../c.json", "https://u:p@a.example.com/c.json",
                "https://a.example.com/c.json#x", "not a url")) {
            assertTrue(ConsumedOAuth2Checks.invalidClientMetadataUrl(url) != null, url);
        }
    }

    private static ConsumedOAuth2AuthenticationSpec jwtBearer() {
        ConsumedOAuth2AuthenticationSpec spec = valid();
        spec.setGrant("jwtBearer");
        spec.setTokenEndpoint(null);
        spec.setIssuer("https://auth.crm.example.com");
        spec.setLogin("{{LOGIN}}");
        ConsumedIdentityProviderSpec provider = new ConsumedIdentityProviderSpec();
        provider.setIssuer("https://acme.idp.example.com");
        provider.setClientId("acme");
        spec.setIdentityProvider(provider);
        return spec;
    }

    private static void assertIdentityProblem(String expected,
            java.util.function.Consumer<ConsumedOAuth2AuthenticationSpec> change) {
        ConsumedOAuth2AuthenticationSpec spec = jwtBearer();
        change.accept(spec);
        String problem = ConsumedOAuth2Checks.unsupported(mcp(), spec);
        assertTrue(problem != null && problem.contains(expected), expected + ": " + problem);
    }

    @Test
    void jwtBearerShouldNeedAnotherServerAndItsLoginOnAnMcpAdapter() {
        assertNull(ConsumedOAuth2Checks.unsupported(mcp(), jwtBearer()));
        assertTrue(ConsumedOAuth2Checks.unsupported(HTTP, jwtBearer()).contains("type mcp"));
        assertIdentityProblem("needs an issuer", spec -> spec.setIssuer(null));
        assertIdentityProblem("needs an identityProvider", spec -> spec.setIdentityProvider(null));
        assertIdentityProblem("needs a login", spec -> spec.setLogin("eyJ"));
        assertIdentityProblem("use the authorizationCode grant",
                spec -> spec.getIdentityProvider().setIssuer(spec.getIssuer()));
        assertIdentityProblem("identityProvider: clientAuthentication clientSecretPost needs",
                spec -> spec.getIdentityProvider().setClientAuthentication("clientSecretPost"));
        assertIdentityProblem("cannot set 'assertion'",
                spec -> spec.setTokenRequestParameters(Map.of("assertion", "x")));
        assertIdentityProblem("only for the jwtBearer grant", spec -> {
            spec.setGrant("clientCredentials");
            spec.setLogin(null);
        });
    }

    @Test
    void bindingErrorsShouldCoverTheIdentityProvider() {
        McpClientSpec client = mcp();
        ConsumedOAuth2AuthenticationSpec spec = jwtBearer();
        client.setAuthentication(spec);
        Map<String, Object> bindings = Map.of("CLIENT_ID", "c", "CLIENT_SECRET", "s");
        assertEquals(List.of(), ConsumedOAuth2Checks.findSignInErrors(client, bindings));
        // The operator's own server, so a loopback one is fine; plain HTTP elsewhere is not
        spec.getIdentityProvider().setIssuer("http://localhost:9000");
        assertEquals(List.of(), ConsumedOAuth2Checks.findSignInErrors(client, bindings));
        spec.getIdentityProvider().setIssuer("http://acme.idp.example.com");
        spec.getIdentityProvider().setClientSecret("{{NOWHERE}}");
        assertEquals(2, ConsumedOAuth2Checks.findSignInErrors(client, bindings).size());
    }

    @Test
    void lazyShouldBeForTheAdaptersWhoseApiAnswers401() {
        ConsumedOAuth2AuthenticationSpec spec = valid();
        spec.setLazy(true);
        assertNull(ConsumedOAuth2Checks.unsupported(HTTP, spec));
        assertNull(ConsumedOAuth2Checks.unsupported(mcp(), spec));
        for (ContractClientSpec client : contractClients()) {
            String problem = ConsumedOAuth2Checks.unsupported(client, spec);
            assertEquals(client instanceof SmithyClientSpec, problem == null, client.getType());
        }
    }

    @Test
    void toolScopesShouldNeedAnOAuth2GrantThatCanAskForThem() {
        McpClientSpec client = mcp();
        McpClientToolSpec tool = new McpClientToolSpec();
        tool.setScopes(List.of("crm.write"));
        client.getTools().put("update", tool);
        assertTrue(ConsumedOAuth2Checks.unsupportedToolScopes(client).contains("oauth2"));

        ConsumedOAuth2AuthenticationSpec spec = valid();
        client.setAuthentication(spec);
        assertNull(ConsumedOAuth2Checks.unsupportedToolScopes(client));
        tool.setScopes(List.of("two scopes"));
        assertTrue(ConsumedOAuth2Checks.unsupportedToolScopes(client).contains("scope tokens"));

        tool.setScopes(List.of("crm.write"));
        spec.setGrant("refreshToken");
        assertTrue(ConsumedOAuth2Checks.unsupportedToolScopes(client).contains("'update'"));
        assertNull(ConsumedOAuth2Checks.unsupportedToolScopes(HTTP));
    }
}
