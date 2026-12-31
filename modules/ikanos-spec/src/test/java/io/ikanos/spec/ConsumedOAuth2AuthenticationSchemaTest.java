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
package io.ikanos.spec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SpecificationVersion;
import io.ikanos.spec.consumes.http.BearerAuthenticationSpec;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.consumes.http.OAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.IkanosMetaSchemaFactory;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;

/**
 * The consumed {@code oauth2} authentication (#1217): accepted on {@code ConsumesHttp} and
 * {@code ConsumesMcp}, with the field rules of each client authentication method and grant, and
 * read into {@link ConsumedOAuth2AuthenticationSpec} while the exposed {@code oauth2} keeps
 * {@link OAuth2AuthenticationSpec}.
 */
class ConsumedOAuth2AuthenticationSchemaTest {

    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        InputStream schemaStream = ConsumedOAuth2AuthenticationSchemaTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json");
        JsonNode schemaNode = IkanosMappers.json().readTree(schemaStream);
        schema = IkanosMetaSchemaFactory.getInstance(SpecificationVersion.DRAFT_2020_12)
                .getSchema(schemaNode);
    }

    /** The Dataverse case: client credentials with the secret in the body. */
    private static final String SECRET_POST = """
            type: oauth2
            grant: clientCredentials
            tokenEndpoint: "https://login.microsoftonline.com/{{secrets.TENANT_ID}}/oauth2/v2.0/token"
            clientId: "{{secrets.ENTRA_CLIENT_ID}}"
            clientAuthentication: clientSecretPost
            clientSecret: "{{secrets.ENTRA_CLIENT_SECRET}}"
            scopes: [ "https://contoso.crm.dynamics.com/.default" ]
            """;

    /** The SMART Backend Services case: a signed JWT client assertion. */
    private static final String PRIVATE_KEY_JWT = """
            type: oauth2
            grant: clientCredentials
            tokenEndpoint: "https://ehr.example.org/oauth2/token"
            clientId: "{{secrets.EHR_CLIENT_ID}}"
            clientAuthentication: privateKeyJwt
            privateKey: "{{secrets.EHR_PRIVATE_KEY_PEM}}"
            signingAlgorithm: RS384
            keyId: "ikanos-2026-11"
            scopes: [ "system/Patient.rs", "system/Appointment.rs" ]
            """;

    /** The NetSuite case: a refresh token, the secret in a Basic header. */
    private static final String REFRESH_TOKEN = """
            type: oauth2
            grant: refreshToken
            tokenEndpoint: "https://{{secrets.NS_ACCOUNT}}.suitetalk.api.netsuite.com/services/rest/auth/oauth2/v1/token"
            clientId: "{{secrets.NS_CLIENT_ID}}"
            clientAuthentication: clientSecretBasic
            clientSecret: "{{secrets.NS_CLIENT_SECRET}}"
            refreshToken: "{{secrets.NS_REFRESH_TOKEN}}"
            """;

    /** The Sage Intacct case: an extra token request field. */
    private static final String EXTRA_FIELD = """
            type: oauth2
            grant: clientCredentials
            tokenEndpoint: "https://api.intacct.com/ia/api/v1/oauth2/token"
            clientId: "{{secrets.INTACCT_CLIENT_ID}}"
            clientAuthentication: clientSecretPost
            clientSecret: "{{secrets.INTACCT_CLIENT_SECRET}}"
            tokenRequestParameters:
              username: "{{secrets.INTACCT_WS_USER}}@{{secrets.INTACCT_COMPANY}}"
            """;

    /** The minimal MCP form: the token endpoint, scopes and resource are discovered. */
    private static final String MCP_DISCOVERED = """
            type: oauth2
            grant: clientCredentials
            issuer: "https://idp.example.com"
            clientId: "{{secrets.CRM_MCP_CLIENT_ID}}"
            privateKey: "{{secrets.CRM_MCP_KEY_PEM}}"
            signingAlgorithm: ES256
            """;

    private static String indent(String auth) {
        return auth.lines().map(line -> "      " + line).reduce((a, b) -> a + "\n" + b)
                .orElse("");
    }

    private static String http(String auth) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                  - namespace: crm
                    type: http
                    baseUri: "https://crm.example.com/api"
                    authentication:
                %s
                    resources:
                      accounts:
                        path: "/accounts"
                        operations:
                          list-accounts:
                            method: GET
                  exposes:
                  - type: rest
                    port: 8080
                    namespace: api
                    resources:
                      accounts:
                        path: "/accounts"
                        forward:
                          targetNamespace: crm
                """.formatted(VersionHelper.getSchemaVersion(), indent(auth));
    }

    private static String mcp(String auth) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                  - namespace: crm
                    type: mcp
                    endpoint: "https://mcp.crm.example.com/mcp"
                    authentication:
                %s
                    tools:
                      get-account:
                        description: Retrieve one account
                  exposes:
                  - type: mcp
                    port: 3000
                    namespace: assistant
                    tools:
                      get-account:
                        description: Retrieve one account
                        call: crm.get-account
                """.formatted(VersionHelper.getSchemaVersion(), indent(auth));
    }

    private static List<Error> validate(String yaml) throws Exception {
        return schema.validate(IkanosMappers.yaml().readTree(yaml));
    }

    private static void assertValid(String yaml) throws Exception {
        List<Error> errors = validate(yaml);
        assertTrue(errors.isEmpty(), "Expected no errors, got:\n" + errors);
    }

    private static void assertInvalid(String yaml) throws Exception {
        assertFalse(validate(yaml).isEmpty(), "Expected schema errors for:\n" + yaml);
    }

    @Test
    void schemaShouldAcceptEachPartnerCaseOnAConsumedHttpAdapter() throws Exception {
        for (String auth : List.of(SECRET_POST, PRIVATE_KEY_JWT, REFRESH_TOKEN, EXTRA_FIELD)) {
            assertValid(http(auth));
        }
    }

    @Test
    void schemaShouldAcceptEachPartnerCaseOnAConsumedMcpAdapter() throws Exception {
        for (String auth : List.of(SECRET_POST, PRIVATE_KEY_JWT, REFRESH_TOKEN, EXTRA_FIELD)) {
            assertValid(mcp(auth));
        }
    }

    @Test
    void schemaShouldAcceptAnMcpAdapterThatDiscoversItsTokenEndpoint() throws Exception {
        assertValid(mcp(MCP_DISCOVERED));
        assertValid(mcp(MCP_DISCOVERED + "resource: \"https://mcp.crm.example.com/mcp\"\n"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"s3cr3t", "prefix-{{secrets.ENTRA_CLIENT_SECRET}}",
        "{{secrets.A}}{{secrets.B}}"})
    void schemaShouldRefuseASecretThatIsNotExactlyOneBindsReference(String secret)
            throws Exception {
        assertInvalid(http(SECRET_POST.replace("\"{{secrets.ENTRA_CLIENT_SECRET}}\"",
                "\"" + secret + "\"")));
    }

    @Test
    void schemaShouldAcceptScopeTokensOnAConsumedMcpTool() throws Exception {
        String capability = mcp(MCP_DISCOVERED);
        assertValid(withToolScopes(capability, "[crm.read, 'https://crm.example/write', '~[]!']"));
        for (String scopes : List.of("[]", "[a, a]", "['two scopes']", "['a\"b']", "['a\\b']",
                "crm.read")) {
            assertInvalid(withToolScopes(capability, scopes));
        }
    }

    /** The first tool description is the consumed tool's. */
    private static String withToolScopes(String capability, String scopes) {
        return capability.replaceFirst("(?m)^( *)description: Retrieve one account$",
                "$1description: Retrieve one account\n$1scopes: "
                        + java.util.regex.Matcher.quoteReplacement(scopes));
    }

    /** Enterprise-managed authorization (#1611): another client at another server. */
    private static final String JWT_BEARER = """
            type: oauth2
            grant: jwtBearer
            lazy: true
            issuer: "https://auth.crm.example"
            clientId: "ikanos"
            clientSecret: "{{secrets.CRM_CLIENT_SECRET}}"
            login: "{{secrets.ACME_LOGIN}}"
            identityProvider:
              issuer: "https://acme.idp.example"
              clientId: "ikanos-at-acme"
              clientSecret: "{{secrets.ACME_CLIENT_SECRET}}"
              scopes: [ offline_access ]
            """;

    @Test
    void schemaShouldAcceptAnIdentityProviderAndReadIt() throws Exception {
        assertValid(mcp(JWT_BEARER));
        assertInvalid(mcp(JWT_BEARER.replace("  clientId: \"ikanos-at-acme\"\n", "")));
        assertInvalid(mcp(JWT_BEARER.replace("  scopes:", "  tokenEndpoint: \"https://a.b/t\"\n"
                + "  scopes:")));
        assertInvalid(mcp(JWT_BEARER.replace("{{secrets.ACME_CLIENT_SECRET}}", "s3cr3t")));

        ConsumedOAuth2AuthenticationSpec auth = (ConsumedOAuth2AuthenticationSpec) IkanosMappers
                .yaml().readValue(mcp(JWT_BEARER), io.ikanos.spec.IkanosSpec.class).getCapability()
                .getConsumes().stream()
                .map(io.ikanos.spec.consumes.mcp.McpClientSpec.class::cast).findFirst()
                .orElseThrow().getAuthentication();
        assertTrue(auth.exchangesIdentity() && auth.waitsForChallenge() && !auth.usesLogin());
        ConsumedOAuth2AuthenticationSpec signIn = auth.signInSpec();
        assertEquals("https://acme.idp.example", signIn.getIssuer());
        assertEquals("{{secrets.ACME_CLIENT_SECRET}}", signIn.getClientSecret());
        assertEquals("{{secrets.ACME_LOGIN}}", signIn.getLogin());
        assertEquals(List.of("openid", "offline_access"), signIn.getScopes());
        assertFalse(auth.toString().contains("SECRET"));
    }

    @Test
    void schemaShouldAcceptTheExchangeOfTheCallersTokenWithoutAGrant() throws Exception {
        String exchange = SECRET_POST.replace("grant: clientCredentials\n", "")
                + "propagation: exchange\n";
        assertValid(http(SECRET_POST + "propagation: service\n"));
        assertInvalid(http(SECRET_POST + "propagation: impersonate\n"));
        assertInvalid(http(exchange.replace("propagation: exchange\n", "")));
        assertValid(http(exchange));
        assertInvalid(http(exchange.replace("clientId", "keyId")));
        assertValid(http(exchange + "tokenExchange: { protocol: rfc8693, audience: crm,"
                + " resource: 'https://crm.example.com', requestedTokenType: jwt }\n"));
        assertValid(http(exchange + "tokenExchange: { protocol: entraOnBehalfOf }\n"));
        assertInvalid(http(exchange + "tokenExchange: { protocol: kerberos }\n"));
        assertInvalid(http(exchange + "tokenExchange: { requestedTokenType: refreshToken }\n"));
        assertInvalid(http(exchange + "tokenExchange: { actorToken: '{{secrets.ACTOR}}' }\n"));
    }

    @Test
    void consumedAdapterShouldReadAndWriteTheTokenExchange() throws Exception {
        IkanosSpec spec = IkanosMappers.yaml().readValue(http(SECRET_POST
                .replace("grant: clientCredentials\n", "")
                + "propagation: exchange\ntokenExchange: { audience: crm }\n"), IkanosSpec.class);
        ConsumedOAuth2AuthenticationSpec auth = (ConsumedOAuth2AuthenticationSpec)
                ((HttpClientSpec) spec.getCapability().getConsumes().get(0)).getAuthentication();

        assertTrue(auth.exchangesCallerToken());
        assertEquals("rfc8693", auth.effectiveTokenExchange().effectiveProtocol());
        JsonNode written = IkanosMappers.json().valueToTree(auth);
        assertFalse(written.has("grant"));
        assertEquals("{\"audience\":\"crm\"}", written.get("tokenExchange").toString());
    }

    @Test
    void otherAuthenticationsShouldRefuseToPropagateTheCaller() {
        // Ignored, it would send one credential for every caller
        Exception e = assertThrows(Exception.class, () -> IkanosMappers.lenientYaml().readValue(
                http("type: bearer\ntoken: '{{secrets.TOKEN}}'\npropagation: exchange\n"),
                IkanosSpec.class));
        assertTrue(e.getMessage().contains("propagation"), e.getMessage());
    }

    @Test
    void schemaShouldRefuseAnUnknownGrantMethodOrAlgorithm() throws Exception {
        assertInvalid(http(SECRET_POST.replace("clientCredentials", "client_credentials")));
        assertInvalid(http(SECRET_POST.replace("clientSecretPost", "client_secret_post")));
        assertInvalid(http(PRIVATE_KEY_JWT.replace("RS384", "HS256")));
        assertInvalid(http(SECRET_POST + "unknownField: x\n"));
    }

    @Test
    void consumedHttpAdapterShouldReadOAuth2IntoTheConsumedSpec() throws Exception {
        IkanosSpec spec = IkanosMappers.yaml().readValue(http(PRIVATE_KEY_JWT), IkanosSpec.class);
        HttpClientSpec client = (HttpClientSpec) spec.getCapability().getConsumes().get(0);
        ConsumedOAuth2AuthenticationSpec auth =
                assertInstanceOf(ConsumedOAuth2AuthenticationSpec.class, client.getAuthentication());
        assertEquals("oauth2", auth.getType());
        assertEquals("clientCredentials", auth.getGrant());
        assertEquals("https://ehr.example.org/oauth2/token", auth.getTokenEndpoint());
        assertEquals("{{secrets.EHR_CLIENT_ID}}", auth.getClientId());
        assertEquals("privateKeyJwt", auth.effectiveClientAuthentication());
        assertEquals("{{secrets.EHR_PRIVATE_KEY_PEM}}", auth.getPrivateKey());
        assertEquals("RS384", auth.getSigningAlgorithm());
        assertEquals("ikanos-2026-11", auth.getKeyId());
        assertEquals(List.of("system/Patient.rs", "system/Appointment.rs"), auth.getScopes());
        assertEquals(60, auth.effectiveRefreshBeforeExpiry());
        assertNull(auth.getPropagation());
    }

    @Test
    void consumedMcpAdapterShouldReadOAuth2IntoTheConsumedSpec() throws Exception {
        IkanosSpec spec = IkanosMappers.yaml().readValue(
                mcp(EXTRA_FIELD + "refreshBeforeExpiry: 0\n"), IkanosSpec.class);
        McpClientSpec client = (McpClientSpec) spec.getCapability().getConsumes().get(0);
        ConsumedOAuth2AuthenticationSpec auth =
                assertInstanceOf(ConsumedOAuth2AuthenticationSpec.class, client.getAuthentication());
        assertEquals(Map.of("username", "{{secrets.INTACCT_WS_USER}}@{{secrets.INTACCT_COMPANY}}"),
                auth.getTokenRequestParameters());
        assertEquals(0, auth.effectiveRefreshBeforeExpiry());
    }

    @Test
    void methodShouldDefaultFromTheBoundCredential() {
        ConsumedOAuth2AuthenticationSpec auth = new ConsumedOAuth2AuthenticationSpec();
        assertEquals("clientSecretBasic", auth.effectiveClientAuthentication());
        auth.setPrivateKey("{{secrets.KEY}}");
        assertEquals("privateKeyJwt", auth.effectiveClientAuthentication());
        auth.setClientAuthentication("none");
        assertEquals("none", auth.effectiveClientAuthentication());
    }

    @Test
    void otherConsumedTypesAndTheExposedOAuth2ShouldKeepTheirClasses() throws Exception {
        String yaml = http("type: bearer\ntoken: \"{{secrets.TOKEN}}\"\n").replace("""
                    namespace: api
                """, """
                    namespace: api
                    authentication:
                      type: oauth2
                      authorizationServerUri: "https://idp.example.com"
                      resource: "https://api.example.com"
                """);
        assertValid(yaml);
        IkanosSpec spec = IkanosMappers.yaml().readValue(yaml, IkanosSpec.class);
        HttpClientSpec client = (HttpClientSpec) spec.getCapability().getConsumes().get(0);
        assertInstanceOf(BearerAuthenticationSpec.class, client.getAuthentication());
        assertInstanceOf(OAuth2AuthenticationSpec.class,
                spec.getCapability().getExposes().get(0).getAuthentication());
    }

    @Test
    void consumedOAuth2ShouldSurviveARoundTrip() throws Exception {
        IkanosSpec spec = IkanosMappers.yaml().readValue(http(REFRESH_TOKEN), IkanosSpec.class);
        String written = IkanosMappers.yaml().writeValueAsString(spec);
        JsonNode writtenAuth = IkanosMappers.yaml().readTree(written)
                .path("capability").path("consumes").path(0).path("authentication");
        assertEquals(Set.of("type", "grant", "tokenEndpoint", "clientId", "clientAuthentication",
                "clientSecret", "refreshToken"), Set.copyOf(writtenAuth.propertyNames()),
                "Only the declared fields are written back:\n" + written);
        IkanosSpec reread = IkanosMappers.yaml().readValue(written, IkanosSpec.class);
        ConsumedOAuth2AuthenticationSpec auth = assertInstanceOf(
                ConsumedOAuth2AuthenticationSpec.class,
                ((HttpClientSpec) reread.getCapability().getConsumes().get(0)).getAuthentication());
        assertEquals("refreshToken", auth.getGrant());
        assertEquals("{{secrets.NS_REFRESH_TOKEN}}", auth.getRefreshToken());
        assertEquals("clientSecretBasic", auth.getClientAuthentication());
        assertFalse(written.contains("refreshBeforeExpiry"),
                "An undeclared default must not be written back:\n" + written);
    }

    @Test
    void toStringShouldNameNoSecret() throws Exception {
        IkanosSpec spec = IkanosMappers.yaml().readValue(http(REFRESH_TOKEN), IkanosSpec.class);
        String text = ((HttpClientSpec) spec.getCapability().getConsumes().get(0))
                .getAuthentication().toString();
        assertFalse(text.contains("NS_CLIENT_SECRET"), text);
        assertFalse(text.contains("NS_REFRESH_TOKEN"), text);
        assertTrue(text.contains("refreshToken"), text);
    }

    /** Signed in for by a user, the client and both endpoints declared (#1336). */
    private static final String AUTHORIZATION_CODE = """
            type: oauth2
            grant: authorizationCode
            issuer: "https://idp.example.com"
            authorizationEndpoint: "https://idp.example.com/authorize"
            tokenEndpoint: "https://idp.example.com/token"
            clientId: "crm-client"
            login: "{{secrets.CRM_LOGIN}}"
            authorizationRequestParameters:
              prompt: consent
            """;

    /** The same on an MCP server, which names its authorization server itself. */
    private static final String AUTHORIZATION_CODE_DISCOVERED = """
            type: oauth2
            grant: authorizationCode
            login: "{{secrets.CRM_LOGIN}}"
            clientMetadataUrl: "https://ikanos.example.com/client.json"
            registration: none
            """;

    @Test
    void schemaShouldAcceptAuthorizationCodeWithDeclaredOrDiscoveredEndpoints() throws Exception {
        assertValid(http(AUTHORIZATION_CODE));
        assertValid(mcp(AUTHORIZATION_CODE));
        assertValid(mcp(AUTHORIZATION_CODE_DISCOVERED));
    }

    @Test
    void referenceExamplesShouldValidateAgainstSchema() throws Exception {
        for (String resource : List.of("schemas/examples/capability-oauth2-login.yml",
                "schemas/examples/capability-oauth2-token-exchange.yml",
                "schemas/examples/capability-enterprise-authorization.yml")) {
            try (InputStream in = ConsumedOAuth2AuthenticationSchemaTest.class.getClassLoader()
                    .getResourceAsStream(resource)) {
                assertValid(new String(in.readAllBytes(),
                        java.nio.charset.StandardCharsets.UTF_8));
            }
        }
    }

    @Test
    void schemaShouldRequireAClientIdOnlyWithoutAuthorizationCode() throws Exception {
        String withoutClient = SECRET_POST.replaceAll("(?m)^clientId:.*\\R", "");
        assertInvalid(mcp(withoutClient));
        assertValid(mcp(AUTHORIZATION_CODE_DISCOVERED));
    }

    @Test
    void schemaShouldRefuseALoginThatIsNotExactlyOneBindsReference() throws Exception {
        assertInvalid(http(AUTHORIZATION_CODE.replace("\"{{secrets.CRM_LOGIN}}\"",
                "\"{\\\"refreshToken\\\": 1}\"")));
        assertInvalid(http(AUTHORIZATION_CODE.replace("{{secrets.CRM_LOGIN}}",
                "x{{secrets.CRM_LOGIN}}")));
    }

    @Test
    void schemaShouldRefuseAnUnknownRegistration() throws Exception {
        assertInvalid(mcp(AUTHORIZATION_CODE_DISCOVERED.replace("registration: none",
                "registration: sometimes")));
    }

    @Test
    void authorizationCodeShouldReadIntoTheConsumedSpecAsAPublicClient() throws Exception {
        IkanosSpec spec = IkanosMappers.yaml().readValue(mcp(AUTHORIZATION_CODE_DISCOVERED),
                IkanosSpec.class);
        McpClientSpec client = (McpClientSpec) spec.getCapability().getConsumes().get(0);
        ConsumedOAuth2AuthenticationSpec auth = assertInstanceOf(
                ConsumedOAuth2AuthenticationSpec.class, client.getAuthentication());
        assertTrue(auth.usesLogin());
        assertEquals("{{secrets.CRM_LOGIN}}", auth.getLogin());
        assertEquals("https://ikanos.example.com/client.json", auth.getClientMetadataUrl());
        assertFalse(auth.allowsDynamicRegistration());
        assertNull(auth.getClientId());
        assertEquals("none", auth.effectiveClientAuthentication());
        String written = IkanosMappers.yaml().writeValueAsString(auth);
        assertFalse(written.contains("clientId"), "Nothing undeclared is written:\n" + written);
    }

    @Test
    void dynamicRegistrationShouldBeAllowedUnlessRefused() {
        assertTrue(new ConsumedOAuth2AuthenticationSpec().allowsDynamicRegistration());
    }
}
