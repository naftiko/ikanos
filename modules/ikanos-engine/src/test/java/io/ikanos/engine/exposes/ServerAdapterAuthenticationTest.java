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
package io.ikanos.engine.exposes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.restlet.Restlet;
import org.restlet.routing.Router;
import org.restlet.security.ChallengeAuthenticator;
import org.restlet.security.SecretVerifier;
import org.restlet.security.Verifier;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.McpOAuth2Restlet;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.VersionHelper;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Unit tests for the shared authentication chain wiring in {@link ServerAdapter#buildServerChain}.
 *
 * <p>Uses MCP adapter YAML for generic auth tests (the logic is in ServerAdapter, not
 * adapter-specific). The MCP-specific OAuth 2.1 test verifies the {@code createOAuth2Restlet}
 * override produces {@link McpOAuth2Restlet}.</p>
 */
class ServerAdapterAuthenticationTest {

    private String schemaVersion;

    @BeforeEach
    void setUp() {
        schemaVersion = VersionHelper.getSchemaVersion();
    }

    @Test
    void buildServerChainShouldReturnRouterWhenNoAuthentication() throws Exception {
        ServerAdapter adapter = adapterFromYaml(MCP_YAML.formatted(schemaVersion, ""));

        Router router = new Router();
        Restlet chain = adapter.buildServerChain(router);

        assertSame(router, chain, "Without authentication, chain should be the router itself");
    }

    @Test
    void buildServerChainShouldReturnServerAuthenticationRestletForBearer() throws Exception {
        String authBlock = """
                      authentication:
                        type: "bearer"
                        token: "secret-token"
                """;
        ServerAdapter adapter = adapterFromYaml(MCP_YAML.formatted(schemaVersion, authBlock));

        Router router = new Router();
        Restlet chain = adapter.buildServerChain(router);

        assertInstanceOf(ServerAuthenticationRestlet.class, chain,
                "Bearer auth should produce ServerAuthenticationRestlet");
    }

    @Test
    void buildServerChainShouldReturnServerAuthenticationRestletForApiKey() throws Exception {
        String authBlock = """
                      authentication:
                        type: "apikey"
                        key: "X-API-Key"
                        value: "abc123"
                        placement: "header"
                """;
        ServerAdapter adapter = adapterFromYaml(MCP_YAML.formatted(schemaVersion, authBlock));

        Router router = new Router();
        Restlet chain = adapter.buildServerChain(router);

        assertInstanceOf(ServerAuthenticationRestlet.class, chain,
                "API key auth should produce ServerAuthenticationRestlet");
    }

    @Test
    void buildServerChainShouldReturnChallengeAuthenticatorForBasic() throws Exception {
        String authBlock = """
                      authentication:
                        type: "basic"
                        username: "admin"
                        password: "pass"
                """;
        ServerAdapter adapter = adapterFromYaml(MCP_YAML.formatted(schemaVersion, authBlock));

        Router router = new Router();
        Restlet chain = adapter.buildServerChain(router);

        assertInstanceOf(ChallengeAuthenticator.class, chain,
                "Basic auth should produce ChallengeAuthenticator");
    }

    @Test
    void buildServerChainShouldReturnChallengeAuthenticatorForDigest() throws Exception {
        String authBlock = """
                      authentication:
                        type: "digest"
                        username: "admin"
                        password: "pass"
                """;
        ServerAdapter adapter = adapterFromYaml(MCP_YAML.formatted(schemaVersion, authBlock));

        Router router = new Router();
        Restlet chain = adapter.buildServerChain(router);

        assertInstanceOf(ChallengeAuthenticator.class, chain,
                "Digest auth should produce ChallengeAuthenticator");
    }

    @Test
    void basicChallengeAuthenticatorWithNoPasswordShouldAcceptEmptyPassword() throws Exception {
        String authBlock = """
                      authentication:
                        type: "basic"
                        username: "admin"
                """;
        ServerAdapter adapter = adapterFromYaml(MCP_YAML.formatted(schemaVersion, authBlock));

        ChallengeAuthenticator chain = (ChallengeAuthenticator) adapter.buildServerChain(new Router());
        SecretVerifier verifier = (SecretVerifier) chain.getVerifier();

        assertEquals(Verifier.RESULT_VALID, verifier.verify("admin", new char[0]),
                "Omitted password should be satisfied by an empty password on the incoming request");
        assertEquals(Verifier.RESULT_INVALID, verifier.verify("admin", "wrong".toCharArray()),
                "Omitted password should still reject an arbitrary non-empty password");
    }

    @Test
    void digestChallengeAuthenticatorWithNoPasswordShouldAcceptEmptyPassword() throws Exception {
        String authBlock = """
                      authentication:
                        type: "digest"
                        username: "admin"
                """;
        ServerAdapter adapter = adapterFromYaml(MCP_YAML.formatted(schemaVersion, authBlock));

        ChallengeAuthenticator chain = (ChallengeAuthenticator) adapter.buildServerChain(new Router());
        SecretVerifier verifier = (SecretVerifier) chain.getVerifier();

        assertEquals(Verifier.RESULT_VALID, verifier.verify("admin", new char[0]),
                "Omitted password should be satisfied by an empty password on the incoming request");
        assertEquals(Verifier.RESULT_INVALID, verifier.verify("admin", "wrong".toCharArray()),
                "Omitted password should still reject an arbitrary non-empty password");
    }

    @Test
    void buildServerChainShouldReturnOAuth2RestletForOAuth2() throws Exception {
        String authBlock = """
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "https://auth.example.com"
                        resource: "https://api.example.com"
                        scopes:
                          - "read"
                """;
        ServerAdapter adapter = adapterFromYaml(MCP_YAML.formatted(schemaVersion, authBlock));

        Router router = new Router();
        Restlet chain = adapter.buildServerChain(router);

        assertInstanceOf(OAuth2AuthenticationRestlet.class, chain,
                "OAuth2 auth should produce an OAuth2AuthenticationRestlet subtype");
    }

    @Test
    void mcpAdapterShouldReturnMcpOAuth2RestletForOAuth2() throws Exception {
        String authBlock = """
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "https://auth.example.com"
                        resource: "https://mcp.example.com/mcp"
                """;
        ServerAdapter adapter = adapterFromYaml(MCP_YAML.formatted(schemaVersion, authBlock));

        Router router = new Router();
        Restlet chain = adapter.buildServerChain(router);

        assertInstanceOf(McpOAuth2Restlet.class, chain,
                "MCP adapter OAuth2 should produce McpOAuth2Restlet");
    }

    @Test
    void restAdapterShouldReturnGenericOAuth2RestletForOAuth2() throws Exception {
        String authBlock = """
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "https://auth.example.com"
                        resource: "https://api.example.com"
                        scopes:
                          - "read"
                """;
        ServerAdapter adapter = adapterFromYaml(REST_YAML.formatted(schemaVersion, authBlock));

        Router router = new Router();
        Restlet chain = adapter.buildServerChain(router);

        assertEquals(OAuth2AuthenticationRestlet.class, chain.getClass(),
                "REST adapter OAuth2 should produce the generic OAuth2AuthenticationRestlet");
    }

    @Test
    void oauth2IntrospectionWithoutBlockShouldBeRefusedAtStartup() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> {
            ServerAdapter adapter = adapterWithSecrets("api-key: \"s3cr3t\"\n", """
                          authentication:
                            type: "oauth2"
                            authorizationServerUri: "https://auth.example.com"
                            resource: "https://api.example.com"
                            tokenValidation: "introspection"
                    """);
            adapter.buildServerChain(new Router());
        });

        assertTrue(e.getMessage().contains("'introspection' block"), e.getMessage());
    }

    @Test
    void oauth2IntrospectionWithBlankEndpointShouldBeRefusedAtStartup() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> {
            ServerAdapter adapter = adapterWithSecrets("api-key: \"s3cr3t\"\n", """
                          authentication:
                            type: "oauth2"
                            authorizationServerUri: "https://auth.example.com"
                            resource: "https://api.example.com"
                            tokenValidation: "introspection"
                            introspection:
                              clientId: "ikanos-rs"
                              clientSecret: "{{API_KEY}}"
                              endpoint: " "
                    """);
            adapter.buildServerChain(new Router());
        });

        assertTrue(e.getMessage().contains("introspection endpoint"), e.getMessage());
    }

    @Test
    void oauth2IntrospectionWithPlainHttpEndpointShouldBeRefusedAtStartup() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> {
            ServerAdapter adapter = adapterWithSecrets("api-key: \"s3cr3t\"\n", """
                          authentication:
                            type: "oauth2"
                            authorizationServerUri: "https://auth.example.com"
                            resource: "https://api.example.com"
                            tokenValidation: "introspection"
                            introspection:
                              clientId: "ikanos-rs"
                              clientSecret: "{{API_KEY}}"
                              endpoint: "http://idp.example.org/introspect"
                    """);
            adapter.buildServerChain(new Router());
        });

        assertTrue(e.getMessage().contains("clear text"), e.getMessage());
        assertFalse(e.getMessage().contains("s3cr3t"), e.getMessage());
    }

    @Test
    void oauth2IntrospectionWithEndpointOnPlainHttpAuthorizationServerShouldStart()
            throws Exception {
        ServerAdapter adapter = adapterWithSecrets("api-key: \"s3cr3t\"\n", """
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "http://idp.internal:8080/realms/demo"
                        resource: "https://api.example.com"
                        tokenValidation: "introspection"
                        introspection:
                          clientId: "ikanos-rs"
                          clientSecret: "{{API_KEY}}"
                          endpoint: "http://idp.internal:8080/realms/demo/introspect"
                """);

        assertEquals(OAuth2AuthenticationRestlet.class,
                adapter.buildServerChain(new Router()).getClass());
    }

    @Test
    void adapterStopShouldReleaseTheOAuth2ClientsAndRestartShouldRebuildThem() throws Exception {
        ServerAdapter adapter = adapterWithSecrets("api-key: \"s3cr3t\"\n", """
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "https://auth.example.com"
                        resource: "https://api.example.com"
                        tokenValidation: "introspection"
                        introspection:
                          clientId: "ikanos-rs"
                          clientSecret: "{{API_KEY}}"
                """);
        OAuth2AuthenticationRestlet restlet =
                assertInstanceOf(OAuth2AuthenticationRestlet.class, adapter.getOAuth2Restlet());

        adapter.start();
        try {
            org.restlet.Client before = restlet.getHttpClient();
            adapter.stop();
            assertTrue(restlet.isStopped());
            assertTrue(before.isStopped());

            adapter.start();
            assertTrue(restlet.isStarted());
            assertTrue(restlet.getHttpClient().isStarted());
        } finally {
            adapter.stop();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"P106751991168D,too long", "-PT1M,negative",
            "one minute,not an ISO 8601 duration"})
    void oauth2IntrospectionWithAnUnusableCacheTtlShouldBeRefusedAtStartup(String cacheTtl,
            String reason) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> {
            ServerAdapter adapter = adapterWithSecrets("api-key: \"s3cr3t\"\n", """
                          authentication:
                            type: "oauth2"
                            authorizationServerUri: "https://auth.example.com"
                            resource: "https://api.example.com"
                            tokenValidation: "introspection"
                            introspection:
                              clientId: "ikanos-rs"
                              clientSecret: "{{API_KEY}}"
                              cacheTtl: "%s"
                    """.formatted(cacheTtl));
            adapter.buildServerChain(new Router());
        });

        assertTrue(e.getMessage().contains("cacheTtl"), e.getMessage());
        assertTrue(e.getMessage().contains(reason), e.getMessage());
    }

    @Test
    void oauth2IntrospectionWithBoundCredentialsShouldStart() throws Exception {
        ServerAdapter adapter = adapterWithSecrets("api-key: \"s3cr3t\"\n", """
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "https://auth.example.com"
                        resource: "https://api.example.com"
                        tokenValidation: "introspection"
                        introspection:
                          clientId: "ikanos-rs"
                          clientSecret: "{{API_KEY}}"
                """);

        assertEquals(OAuth2AuthenticationRestlet.class,
                adapter.buildServerChain(new Router()).getClass());
    }

    @Test
    void serverSpecShouldDeserializeAuthentication() throws Exception {
        String authBlock = """
                      authentication:
                        type: "bearer"
                        token: "my-token"
                """;
        ServerAdapter adapter = adapterFromYaml(MCP_YAML.formatted(schemaVersion, authBlock));

        assertNotNull(adapter.getSpec().getAuthentication(),
                "Authentication spec should be deserialized");
        assertNotNull(adapter.getSpec().getAuthentication().getType(),
                "Auth type should be set");
    }

    // #856: a capability must not start when an exposed apikey or bearer credential resolves to
    // blank, since it would accept an empty credential. The error names the variable.

    @TempDir
    Path secrets;

    @ParameterizedTest(name = "placement: {0}")
    @ValueSource(strings = {"header", "query"})
    void capabilityShouldRefuseToStartWhenApiKeyIsBoundToEmptyValue(String placement)
            throws Exception {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> adapterWithSecrets("api-key: \"\"\n", """
                              authentication:
                                type: "apikey"
                                key: "X-Api-Key"
                                value: "{{API_KEY}}"
                                placement: "%s"
                        """.formatted(placement)));

        assertTrue(e.getMessage().contains("API_KEY"), e.getMessage());
        assertTrue(e.getMessage().contains("apikey"), e.getMessage());
    }

    @ParameterizedTest(name = "placement: {0}")
    @ValueSource(strings = {"header", "query"})
    void capabilityShouldRefuseToStartWhenApiKeyVariableIsMisspelled(String placement)
            throws Exception {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> adapterWithSecrets("api-key: \"s3cr3t\"\n", """
                              authentication:
                                type: "apikey"
                                key: "X-Api-Key"
                                value: "{{API_KY}}"
                                placement: "%s"
                        """.formatted(placement)));

        assertTrue(e.getMessage().contains("API_KY"), e.getMessage());
        assertFalse(e.getMessage().contains("s3cr3t"), "The error must not show a secret");
    }

    @Test
    void capabilityShouldRefuseToStartWhenBearerTokenIsBoundToEmptyValue() throws Exception {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> adapterWithSecrets("api-key: \"\"\n", """
                              authentication:
                                type: "bearer"
                                token: "{{API_KEY}}"
                        """));

        assertTrue(e.getMessage().contains("API_KEY"), e.getMessage());
        assertTrue(e.getMessage().contains("bearer"), e.getMessage());
    }

    // A literal prefix plus an unbound or empty variable renders "sk-": not blank, but a value an
    // attacker can guess when the prefix is public. The capability refuses to start too.

    @ParameterizedTest(name = "placement: {0}")
    @ValueSource(strings = {"header", "query"})
    void capabilityShouldRefuseToStartWhenApiKeyIsPrefixPlusMisspelledVariable(String placement)
            throws Exception {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> adapterWithSecrets("api-key: \"s3cr3t\"\n", """
                              authentication:
                                type: "apikey"
                                key: "X-Api-Key"
                                value: "sk-{{API_KY}}"
                                placement: "%s"
                        """.formatted(placement)));

        assertTrue(e.getMessage().contains("API_KY"), e.getMessage());
        assertTrue(e.getMessage().contains("apikey value"), e.getMessage());
        assertFalse(e.getMessage().contains("s3cr3t"), "The error must not show a secret");
    }

    @ParameterizedTest(name = "placement: {0}")
    @ValueSource(strings = {"header", "query"})
    void capabilityShouldRefuseToStartWhenApiKeyIsPrefixPlusEmptyBinding(String placement)
            throws Exception {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> adapterWithSecrets("api-key: \"\"\n", """
                              authentication:
                                type: "apikey"
                                key: "X-Api-Key"
                                value: "sk-{{API_KEY}}"
                                placement: "%s"
                        """.formatted(placement)));

        assertTrue(e.getMessage().contains("API_KEY"), e.getMessage());
        assertTrue(e.getMessage().contains("apikey value"), e.getMessage());
    }

    @Test
    void capabilityShouldRefuseToStartWhenBearerTokenIsPrefixPlusMisspelledVariable()
            throws Exception {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> adapterWithSecrets("api-key: \"s3cr3t\"\n", """
                              authentication:
                                type: "bearer"
                                token: "sk-{{API_KY}}"
                        """));

        assertTrue(e.getMessage().contains("API_KY"), e.getMessage());
        assertTrue(e.getMessage().contains("bearer"), e.getMessage());
        assertFalse(e.getMessage().contains("s3cr3t"), "The error must not show a secret");
    }

    @Test
    void capabilityShouldRefuseToStartWhenBearerTokenIsPrefixPlusEmptyBinding() throws Exception {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> adapterWithSecrets("api-key: \"\"\n", """
                              authentication:
                                type: "bearer"
                                token: "sk-{{API_KEY}}"
                        """));

        assertTrue(e.getMessage().contains("API_KEY"), e.getMessage());
        assertTrue(e.getMessage().contains("bearer"), e.getMessage());
    }

    @Test
    void capabilityShouldStartWhenPrefixedApiKeyIsBoundToValue() throws Exception {
        ServerAdapter adapter = adapterWithSecrets("api-key: \"s3cr3t\"\n", """
                      authentication:
                        type: "apikey"
                        key: "X-Api-Key"
                        value: "sk-{{API_KEY}}"
                """);

        assertInstanceOf(ServerAuthenticationRestlet.class, adapter.buildServerChain(new Router()));
    }

    @Test
    void capabilityShouldStartWhenApiKeyIsBoundToValue() throws Exception {
        ServerAdapter adapter = adapterWithSecrets("api-key: \"s3cr3t\"\n", """
                      authentication:
                        type: "apikey"
                        key: "X-Api-Key"
                        value: "{{API_KEY}}"
                """);

        assertInstanceOf(ServerAuthenticationRestlet.class, adapter.buildServerChain(new Router()));
    }

    // #844: what the basic and digest verifier accepts, pinned before its template rendering and
    // constant-time comparison move to the helper the bearer and apikey restlet uses.

    @ParameterizedTest(name = "type: {0}")
    @ValueSource(strings = {"basic", "digest"})
    void challengeVerifierShouldResolveCredentialsFromBindings(String type) throws Exception {
        SecretVerifier verifier = verifier(adapterWithSecrets("api-key: \"s3cr3t\"\n", """
                      authentication:
                        type: "%s"
                        username: "{{API_KEY}}-user"
                        password: "sk-{{API_KEY}}"
                """.formatted(type)));

        assertEquals(Verifier.RESULT_VALID, verifier.verify("s3cr3t-user", "sk-s3cr3t".toCharArray()));
        assertEquals(Verifier.RESULT_INVALID,
                verifier.verify("{{API_KEY}}-user", "sk-{{API_KEY}}".toCharArray()),
                "the template text is not the credential");
    }

    @ParameterizedTest(name = "type: {0}")
    @ValueSource(strings = {"basic", "digest"})
    void challengeVerifierShouldRejectACredentialThatOnlyPartlyMatches(String type)
            throws Exception {
        SecretVerifier verifier = verifier(type, "admin", "pa55word");

        assertEquals(Verifier.RESULT_VALID, verifier.verify("admin", "pa55word".toCharArray()));
        for (String password : new String[] {"pa55wor", "pa55word!", "PA55WORD", ""}) {
            assertEquals(Verifier.RESULT_INVALID, verifier.verify("admin", password.toCharArray()),
                    "password '" + password + "'");
        }
        for (String username : new String[] {"admi", "admin2", "ADMIN", ""}) {
            assertEquals(Verifier.RESULT_INVALID,
                    verifier.verify(username, "pa55word".toCharArray()),
                    "username '" + username + "'");
        }
    }

    @ParameterizedTest(name = "type: {0}")
    @ValueSource(strings = {"basic", "digest"})
    void challengeVerifierShouldRejectAMissingUsernameOrPassword(String type) throws Exception {
        SecretVerifier verifier = verifier(type, "admin", "pa55word");

        assertEquals(Verifier.RESULT_INVALID, verifier.verify(null, "pa55word".toCharArray()));
        assertEquals(Verifier.RESULT_INVALID, verifier.verify("admin", null));
    }

    @ParameterizedTest(name = "type: {0}")
    @ValueSource(strings = {"basic", "digest"})
    void challengeVerifierShouldCompareNonAsciiCredentialsExactly(String type) throws Exception {
        SecretVerifier verifier = verifier(type, "jos\u00e9", "p\u00e4ssw\u00f6rd-\u5bc6\u7801");

        assertEquals(Verifier.RESULT_VALID,
                verifier.verify("jos\u00e9", "p\u00e4ssw\u00f6rd-\u5bc6\u7801".toCharArray()));
        assertEquals(Verifier.RESULT_INVALID,
                verifier.verify("jose", "p\u00e4ssw\u00f6rd-\u5bc6\u7801".toCharArray()));
        assertEquals(Verifier.RESULT_INVALID,
                verifier.verify("jos\u00e9", "p\u00e4ssw\u00f6rd-\u5bc6".toCharArray()));
    }

    // #1064 review: a credential that names a bind namespace, not one of its keys, would render
    // every value that namespace holds. The capability refuses to start instead.

    @Test
    void capabilityShouldRefuseToStartWhenBearerTokenNamesAWholeNamespace() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> adapterWithSecrets("api-key: \"s3cr3t\"\n", """
                              authentication:
                                type: "bearer"
                                token: "sk-{{test-secrets}}"
                        """));

        assertTrue(e.getMessage().startsWith("The bearer token of the rest adapter"),
                e.getMessage());
        assertTrue(e.getMessage().contains("{{test-secrets.KEY}}"), e.getMessage());
        assertFalse(e.getMessage().contains("s3cr3t"), "The error must not show a secret");
    }

    @ParameterizedTest(name = "type: {0}")
    @ValueSource(strings = {"basic", "digest"})
    void capabilityShouldRefuseToStartWhenPasswordNamesAWholeNamespace(String type) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> adapterWithSecrets("api-key: \"s3cr3t\"\n", challenge(type, "admin",
                        "{{test-secrets}}")));

        assertTrue(e.getMessage().startsWith("The " + type + " password of the rest adapter"),
                e.getMessage());
        assertTrue(e.getMessage().contains("test-secrets"), e.getMessage());
        assertFalse(e.getMessage().contains("s3cr3t"), "The error must not show a secret");
    }

    @Test
    void capabilityShouldStartWhenBearerTokenNamesANamespacedKey() throws Exception {
        assertNotNull(adapterWithSecrets("api-key: \"s3cr3t\"\n", """
                              authentication:
                                type: "bearer"
                                token: "{{test-secrets.API_KEY}}"
                        """));
    }

    // #973 review: basic and digest get the load-time check bearer and apikey have (#856). The
    // capability refuses to start rather than accept an empty or guessable credential.

    @ParameterizedTest(name = "type: {0}")
    @ValueSource(strings = {"basic", "digest"})
    void capabilityShouldRefuseToStartWhenPasswordIsPrefixPlusMisspelledVariable(String type) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> adapterWithSecrets("api-key: \"s3cr3t\"\n", challenge(type, "admin",
                        "sk-{{API_KY}}")));

        assertTrue(e.getMessage().startsWith("The " + type + " password of the rest adapter"),
                e.getMessage());
        assertTrue(e.getMessage().contains("has an empty part"), e.getMessage());
        assertTrue(e.getMessage().contains("API_KY"), e.getMessage());
        assertFalse(e.getMessage().contains("s3cr3t"), "The error must not show a secret");
    }

    @ParameterizedTest(name = "type: {0}")
    @ValueSource(strings = {"basic", "digest"})
    void capabilityShouldRefuseToStartWhenPasswordIsPrefixPlusEmptyBinding(String type) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> adapterWithSecrets("api-key: \"\"\n", challenge(type, "admin",
                        "sk-{{API_KEY}}")));

        assertTrue(e.getMessage().startsWith("The " + type + " password of the rest adapter"),
                e.getMessage());
        assertTrue(e.getMessage().contains("API_KEY"), e.getMessage());
    }

    @ParameterizedTest(name = "type: {0}")
    @ValueSource(strings = {"basic", "digest"})
    void capabilityShouldRefuseToStartWhenUsernameAndPasswordAreUnbound(String type) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> adapterWithSecrets("api-key: \"s3cr3t\"\n", challenge(type, "{{USER}}",
                        "{{PASS}}")));

        assertTrue(e.getMessage().startsWith("The " + type + " username of the rest adapter"),
                e.getMessage());
        assertTrue(e.getMessage().contains(" is empty"), e.getMessage());
        assertTrue(e.getMessage().contains("USER"), e.getMessage());
    }

    @ParameterizedTest(name = "type: {0}")
    @ValueSource(strings = {"basic", "digest"})
    void capabilityShouldRefuseToStartWhenOnlyThePasswordIsUnbound(String type) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> adapterWithSecrets("api-key: \"s3cr3t\"\n", challenge(type,
                        "{{API_KEY}}", "{{PASS}}")));

        assertTrue(e.getMessage().startsWith("The " + type + " password of the rest adapter"),
                e.getMessage());
        assertTrue(e.getMessage().contains(" is empty"), e.getMessage());
        assertTrue(e.getMessage().contains("PASS"), e.getMessage());
        assertFalse(e.getMessage().contains("s3cr3t"), "The error must not show a secret");
    }

    /** Without binds, the template text would be the credential: it is refused too. */
    @ParameterizedTest(name = "type: {0}")
    @ValueSource(strings = {"basic", "digest"})
    void capabilityShouldRefuseToStartWhenCredentialsAreTemplatesWithoutBinds(String type) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> adapterFromYaml(REST_YAML.formatted(schemaVersion,
                        challenge(type, "{{USER}}", "{{PASS}}"))));

        assertTrue(e.getMessage().contains("USER"), e.getMessage());
    }

    @ParameterizedTest(name = "type: {0}")
    @ValueSource(strings = {"basic", "digest"})
    void capabilityShouldRefuseToStartWhenUsernameIsBoundToEmptyValue(String type) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> adapterWithSecrets("api-key: \"\"\n", challenge(type, "{{API_KEY}}",
                        "pa55word")));

        assertTrue(e.getMessage().startsWith("The " + type + " username of the rest adapter"),
                e.getMessage());
        assertTrue(e.getMessage().contains(" is empty"), e.getMessage());
        assertTrue(e.getMessage().contains("API_KEY"), e.getMessage());
    }

    @ParameterizedTest(name = "type: {0}")
    @ValueSource(strings = {"basic", "digest"})
    void capabilityShouldRefuseToStartWithABlankUsername(String type) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> adapterFromYaml(REST_YAML.formatted(schemaVersion,
                        challenge(type, " ", "pa55word"))));

        assertTrue(e.getMessage().startsWith("The " + type + " username of the rest adapter"),
                e.getMessage());
        assertTrue(e.getMessage().contains(" is empty"), e.getMessage());
    }

    /** A declared empty password is refused; only an omitted one means an empty password. */
    @ParameterizedTest(name = "type: {0}")
    @ValueSource(strings = {"basic", "digest"})
    void capabilityShouldRefuseToStartWithADeclaredEmptyPassword(String type) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> adapterFromYaml(REST_YAML.formatted(schemaVersion,
                        challenge(type, "admin", ""))));

        assertTrue(e.getMessage().startsWith("The " + type + " password of the rest adapter"),
                e.getMessage());
        assertTrue(e.getMessage().contains(" is empty"), e.getMessage());
    }

    @ParameterizedTest(name = "type: {0}")
    @ValueSource(strings = {"basic", "digest"})
    void capabilityShouldStartWhenCredentialsAreBound(String type) throws Exception {
        SecretVerifier verifier = verifier(adapterWithSecrets("api-key: \"s3cr3t\"\n",
                challenge(type, "admin", "sk-{{API_KEY}}")));

        assertEquals(Verifier.RESULT_VALID, verifier.verify("admin", "sk-s3cr3t".toCharArray()));
        assertEquals(Verifier.RESULT_INVALID, verifier.verify("admin", "sk-".toCharArray()));
    }

    private static String challenge(String type, String username, String password) {
        return """
                      authentication:
                        type: "%s"
                        username: "%s"
                        password: "%s"
                """.formatted(type, username, password);
    }

    private SecretVerifier verifier(String type, String username, String password)
            throws Exception {
        return verifier(adapterFromYaml(REST_YAML.formatted(schemaVersion, """
                      authentication:
                        type: "%s"
                        username: "%s"
                        password: "%s"
                """.formatted(type, username, password))));
    }

    private static SecretVerifier verifier(ServerAdapter adapter) {
        ChallengeAuthenticator chain =
                (ChallengeAuthenticator) adapter.buildServerChain(new Router());
        return (SecretVerifier) chain.getVerifier();
    }

    /** A REST adapter whose API_KEY binding comes from a secrets file with the given content. */
    private ServerAdapter adapterWithSecrets(String secretsYaml, String authBlock) throws Exception {
        Path file = Files.writeString(secrets.resolve("secrets.yaml"), secretsYaml);
        String yaml = REST_YAML.formatted(schemaVersion, authBlock).replaceFirst("capability:", """
                capability:
                  binds:
                    - namespace: "test-secrets"
                      location: "%s"
                      keys:
                        API_KEY: "api-key\"""".formatted(file.toUri()));
        return adapterFromYaml(yaml);
    }

    /** MCP adapter YAML template. First %s = schema version, second %s = authentication block. */
    private static final String MCP_YAML = """
            ikanos: "%s"
            capability:
              exposes:
                - type: "mcp"
                  address: "localhost"
                  port: 0
                  namespace: "test-mcp"
            %s      tools:
                    - name: "my-tool"
                      description: "A test tool"
                      outputParameters:
                        - type: "string"
                          value: "ok"
              consumes: []
            """;

    /** REST adapter YAML template. First %s = schema version, second %s = authentication block. */
    private static final String REST_YAML = """
            ikanos: "%s"
            capability:
              exposes:
                - type: "rest"
                  address: "localhost"
                  port: 0
                  namespace: "test-rest"
            %s      resources:
                    - path: "/hello"
                      description: "hello"
                      operations:
                        - method: "GET"
                          outputParameters:
                            - type: "string"
                              value: "ok"
              consumes: []
            """;

    private static ServerAdapter adapterFromYaml(String yaml) throws Exception {
        ObjectMapper mapper = IkanosMappers.lenientYaml();
        IkanosSpec spec = mapper.readValue(yaml, IkanosSpec.class);
        Capability capability = new Capability(spec);
        return (ServerAdapter) capability.getServerAdapters().get(0);
    }
}
