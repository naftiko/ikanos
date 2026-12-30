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
package io.ikanos.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.ikanos.engine.consumes.oauth2.OAuth2Login;
import io.ikanos.engine.consumes.oauth2.SignInClients;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import picocli.CommandLine;
import tools.jackson.databind.JsonNode;

/** {@code ikanos auth login} against a fake authorization server (#1336). */
class AuthLoginCommandIntegrationTest {

    private static final SignInClients.Prompt NOBODY = new SignInClients.Prompt() {
        @Override
        public String clientId(String issuer, String redirectUri) {
            return null;
        }

        @Override
        public String clientSecret(String issuer) {
            return null;
        }
    };

    @TempDir
    Path directory;

    private final PrintStream originalOut = System.out;
    private final PrintStream originalErr = System.err;
    private final InputStream originalIn = System.in;
    private final ByteArrayOutputStream output = new ByteArrayOutputStream();
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final List<Integer> pages = new CopyOnWriteArrayList<>();
    private Level originalLevel;
    private FakeAuthorizationServer idp;

    @BeforeEach
    void start() throws Exception {
        idp = new FakeAuthorizationServer();
        PrintStream capture = new PrintStream(output, true, StandardCharsets.UTF_8);
        System.setOut(capture);
        System.setErr(capture);
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        originalLevel = root.getLevel();
        root.setLevel(Level.DEBUG);
        logs.start();
        root.addAppender(logs);
    }

    @AfterEach
    void stop() {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        root.detachAppender(logs);
        root.setLevel(originalLevel);
        System.setOut(originalOut);
        System.setErr(originalErr);
        System.setIn(originalIn);
        idp.close();
    }

    private String text() {
        return output.toString(StandardCharsets.UTF_8);
    }

    /** Neither the terminal nor the logs may show a secret of the fake server. */
    private void assertNoSecretShown() {
        String all = text() + logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        for (String secret : List.of("acc3ss", "r3fresh", "c0de", "0ther-secret")) {
            assertFalse(all.contains(secret), "Shown: " + secret + "\n" + all);
        }
    }

    private Path secrets() {
        return directory.resolve("secrets.yaml");
    }

    private OAuth2Login login(String key) throws Exception {
        return OAuth2Login.parse(IkanosMappers.yaml().readTree(Files.readString(secrets()))
                .path(key).asString(null));
    }

    private static String adapter(String namespace, FakeAuthorizationServer server, String fields) {
        return """
                  - type: mcp
                    namespace: %s
                    description: The consumed server.
                    endpoint: "%s/mcp"
                    authentication:
                      type: oauth2
                      grant: authorizationCode
                      login: "{{%s_LOGIN}}"
                %s
                    tools:
                      get-item: { description: Retrieve one item }
                """.formatted(namespace, server.origin, namespace.toUpperCase(),
                        fields.indent(6).stripTrailing()).indent(2);
    }

    private Path capabilityAt(String location, String... adapters) throws IOException {
        Path file = directory.resolve("ikanos.yaml");
        Files.writeString(file, """
                ikanos: "%s"
                info: { title: CRM, description: Signs a user in. }
                capability:
                  binds:
                    - namespace: secrets
                      description: The credentials.
                %s
                      keys: { CRM_LOGIN: crm-login, WIKI_LOGIN: wiki-login }
                  consumes:
                %s
                  exposes:
                    - type: mcp
                      namespace: assistant
                      port: 3001
                      tools:
                        get-item: { description: Retrieve one item, call: crm.get-item }
                """.formatted(VersionHelper.getSchemaVersion(),
                        location == null ? "" : "      location: \"" + location + "\"",
                        String.join("", adapters)));
        return file;
    }

    private Path capability(String... adapters) throws IOException {
        return capabilityAt(secrets().toUri().toString(), adapters);
    }

    /** Opens the address as a browser does, following the redirects. */
    private boolean browse(String url) {
        Thread.ofVirtual().start(() -> {
            try (HttpClient http = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NORMAL).build()) {
                pages.add(http.send(HttpRequest.newBuilder(URI.create(url)).build(),
                        HttpResponse.BodyHandlers.discarding()).statusCode());
            } catch (Exception e) {
                pages.add(-1);
            }
        });
        return true;
    }

    private int run(AuthLoginCommand.Browser browser, Path file, String... options) {
        List<String> arguments = new ArrayList<>(List.of(file.toString()));
        arguments.addAll(Arrays.asList(options));
        if (!arguments.contains("--redirect-uri")) {
            arguments.addAll(List.of("--redirect-uri", "http://127.0.0.1:0/callback"));
        }
        if (!arguments.contains("--timeout")) {
            arguments.addAll(List.of("--timeout", "20"));
        }
        return new CommandLine(new AuthLoginCommand(browser, NOBODY))
                .execute(arguments.toArray(String[]::new));
    }

    private int run(Path file, String... options) {
        return run(this::browse, file, options);
    }

    @Test
    void loginShouldRegisterSignInAndKeepTheRefreshTokenInTheBindsFile() throws Exception {
        Files.writeString(secrets(), "# mine\nother: 0ther-secret # kept\n");
        Path file = capability(adapter("crm", idp, "allowLoopbackHttpDiscovery: true"));
        String declared = Files.readString(file);

        assertEquals(0, run(file), text());

        String stored = Files.readString(secrets());
        assertTrue(stored.startsWith("# mine\nother: 0ther-secret # kept\n"), stored);
        OAuth2Login login = login("crm-login");
        assertEquals(idp.origin, login.issuer());
        assertEquals("registered-1", login.clientId());
        assertEquals("r3fresh-1", login.refreshToken());
        assertEquals(declared, Files.readString(file), "The capability must not change");

        JsonNode registered = IkanosMappers.json().readTree(idp.registrations.getFirst());
        assertEquals("native", registered.path("application_type").asString());
        assertEquals("Ikanos: CRM", registered.path("client_name").asString());
        Map<String, List<String>> asked = idp.authorizations.getFirst();
        assertEquals(List.of("S256"), asked.get("code_challenge_method"));
        assertEquals(List.of(idp.origin + "/mcp"), asked.get("resource"));
        assertEquals(List.of("crm.read"), asked.get("scope"));
        assertEquals(asked.get("resource"), idp.tokenRequests.getFirst().get("resource"));
        assertTrue(text().contains(idp.origin + "/authorize?"), "The address is always shown");
        assertTrue(text().contains("durability"), "Rotation needs a durable store:\n" + text());
        assertNoSecretShown();
    }

    @Test
    void secondLoginShouldUseTheRegisteredClientAgainAndNewClientShouldNot() throws Exception {
        Path file = capability(adapter("crm", idp, "allowLoopbackHttpDiscovery: true"));
        String fixed = "http://127.0.0.1:" + freePort() + "/callback";
        assertEquals(0, run(file, "--redirect-uri", fixed), text());
        assertEquals(0, run(file, "--redirect-uri", fixed), text());
        assertEquals("registered-1", login("crm-login").clientId());
        assertEquals("r3fresh-2", login("crm-login").refreshToken());
        assertEquals(0, run(file, "--redirect-uri", fixed, "--new-client"), text());
        assertEquals("registered-2", login("crm-login").clientId());
    }

    private static int freePort() throws IOException {
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @Test
    void loginShouldAskForTheScopesOfTheToolsAndTheOnesTheEngineNames() throws Exception {
        Path file = capability(adapter("crm", idp, "allowLoopbackHttpDiscovery: true"));
        Files.writeString(file, Files.readString(file).replace(
                "get-item: { description: Retrieve one item }",
                "get-item: { description: Retrieve one item, scopes: [crm.items] }"));
        assertEquals(0, run(file), text());
        assertEquals(List.of("crm.read crm.items"), idp.authorizations.get(0).get("scope"));

        assertEquals(0, run(file, "--scope=crm.write", "--scope=--evil"), text());
        assertEquals(List.of("crm.read crm.items crm.write --evil"),
                idp.authorizations.get(1).get("scope"));
        assertEquals(List.of("crm.read", "crm.items", "crm.write", "--evil"),
                login("crm-login").requestedScopes());

        assertEquals(0, run(file, "--scope", "crm.admin"), text());
        assertEquals(List.of("crm.read crm.items crm.write --evil crm.admin"),
                idp.authorizations.get(2).get("scope"), "The earlier ones are not lost");
        assertEquals(1, run(file, "--scope", "two scopes"));
        // A scope named as an option is refused, never taken for that option
        assertEquals(2, run(file, "--scope=--new-client"));
        assertEquals(3, idp.authorizations.size());
    }

    /** An adapter whose MCP server must not be asked anything by the sign-in. */
    private Path enterprise() throws IOException {
        return capability(adapter("crm", idp, """
                issuer: https://auth.crm.example
                clientId: as-client
                clientAuthentication: none
                identityProvider: { issuer: "%s", clientId: idp-client, scopes: [profile] }
                """.formatted(idp.origin)).replace("grant: authorizationCode", "grant: jwtBearer")
                .replace(idp.origin + "/mcp", "https://mcp.crm.example/mcp")
                .replace("get-item: { description: Retrieve one item }",
                        "get-item: { description: Retrieve one item, scopes: [crm.items] }"));
    }

    @Test
    void enterpriseLoginShouldSignInAtTheIdentityProviderAndKeepWhoDid() throws Exception {
        assertEquals(0, run(enterprise()), text());
        Map<String, List<String>> asked = idp.authorizations.getFirst();
        assertEquals(List.of("idp-client"), asked.get("client_id"));
        assertEquals(List.of("openid profile"), asked.get("scope"),
                "The scopes of the tools are the MCP server's, not for the identity provider");
        assertFalse(asked.containsKey("resource"));
        OAuth2Login login = login("crm-login");
        assertEquals(idp.origin, login.issuer());
        assertEquals("user-1", login.subject());
        assertEquals("r3fresh-1", login.refreshToken());
        assertEquals(null, login.idToken(), "Not kept when it can be renewed");
        assertFalse(text().contains("user-1") || text().contains("eyJ"), text());
        assertNoSecretShown();

        idp.issuesRefreshTokens = false;
        assertEquals(0, run(enterprise()), text());
        assertTrue(login("crm-login").idToken().startsWith("eyJ"));
        assertEquals(null, login("crm-login").accessToken(), "Never needed");
        assertFalse(text().contains("eyJ"), text());
    }

    @Test
    void enterpriseLoginShouldRefuseAnIdTokenThatIsNotOfThisSignIn() throws Exception {
        idp.idTokenIssuer = "https://evil.example.com";
        assertEquals(1, run(enterprise()));
        assertTrue(text().contains("names another issuer"), text());
        idp.idTokenIssuer = idp.origin;
        idp.idTokenNonce = "of-another";
        assertEquals(1, run(enterprise()));
        assertTrue(text().contains("not of this sign-in"), text());
        assertFalse(Files.exists(secrets()));
    }

    @Test
    void loginShouldRefuseAnAnswerWithoutTheAdvertisedIssuer() throws Exception {
        idp.answeredIssuer = null;
        assertRefused("has no iss");
    }

    @Test
    void loginShouldRefuseAnAnswerOfAnotherIssuer() throws Exception {
        idp.answeredIssuer = "https://evil.example.com";
        assertRefused("names another issuer");
        assertFalse(text().contains("evil"), text());
    }

    @Test
    void loginShouldRefuseAServerWithoutPkceBeforeRegisteringAClient() throws Exception {
        idp.challengeMethods = "[\"plain\"]";
        assertRefused("PKCE");
        assertTrue(idp.registrations.isEmpty());
    }

    @Test
    void loginShouldSayWhatToDoWhenTheRedirectAddressIsRefused() throws Exception {
        idp.registrationError = "invalid_redirect_uri";
        assertRefused("--redirect-uri");
    }

    @Test
    void loginShouldSayWhichClientToDeclareWhenNoneCanBeRegistered() throws Exception {
        idp.registers = false;
        assertRefused("clientId");
    }

    private void assertRefused(String reason) throws IOException {
        Path file = capability(adapter("crm", idp, "allowLoopbackHttpDiscovery: true"));
        assertEquals(1, run(file), text());
        assertTrue(text().contains(reason), text());
        assertTrue(idp.tokenRequests.isEmpty(), "No code may be exchanged");
        assertFalse(Files.exists(secrets()), "Nothing may be stored");
        assertNoSecretShown();
    }

    @Test
    void answerWithAnotherStateShouldBeIgnoredWhileTheLoginWaits() throws Exception {
        idp.answeredState = "wrong";
        Path file = capability(adapter("crm", idp, "allowLoopbackHttpDiscovery: true"));
        int exit = run(file, "--timeout", "3");
        assertEquals(1, exit, text());
        assertTrue(text().contains("nobody signed in within 3 seconds"), text());
        assertEquals(List.of(400), pages);
        assertTrue(idp.tokenRequests.isEmpty());
    }

    @Test
    void staticClientShouldFailWhenTheServerNamesAnotherIssuer() throws Exception {
        idp.listedIssuer = "http://127.0.0.1:1";
        Path file = capability(adapter("crm", idp, """
                allowLoopbackHttpDiscovery: true
                clientId: mine
                issuer: "%s"
                """.formatted(idp.origin)));
        assertEquals(1, run(file), text());
        assertTrue(idp.authorizations.isEmpty(), text());
        assertTrue(text().contains(idp.origin), text());
    }

    @Test
    void dynamicClientShouldRegisterAgainAtTheNewIssuer() throws Exception {
        Path file = capability(adapter("crm", idp, "allowLoopbackHttpDiscovery: true"));
        String fixed = "http://127.0.0.1:" + freePort() + "/callback";
        assertEquals(0, run(file, "--redirect-uri", fixed), text());
        try (FakeAuthorizationServer next = new FakeAuthorizationServer()) {
            idp.listedIssuer = next.origin;
            assertEquals(0, run(file, "--redirect-uri", fixed), text());
            assertEquals(1, next.registrations.size());
            assertEquals(next.origin, login("crm-login").issuer());
            assertEquals("r3fresh-1", login("crm-login").refreshToken());
        }
    }

    @Test
    void severalAdaptersShouldKeepTheirOwnLogin() throws Exception {
        try (FakeAuthorizationServer other = new FakeAuthorizationServer()) {
            Path file = capability(adapter("crm", idp, "allowLoopbackHttpDiscovery: true"),
                    adapter("wiki", other, "allowLoopbackHttpDiscovery: true"));
            assertEquals(1, run(file));
            assertTrue(text().contains("--namespace (crm, wiki)"), text());
            assertEquals(0, run(file, "--namespace", "crm"), text());
            String crm = login("crm-login").toJson();
            assertEquals(0, run(file, "--namespace", "wiki"), text());
            assertEquals(crm, login("crm-login").toJson());
            assertEquals(other.origin, login("wiki-login").issuer());
            assertNotEquals(login("crm-login").issuer(), login("wiki-login").issuer());
        }
    }

    @Test
    void twoCapabilitiesShouldKeepTheirLoginsInOneFileUnderTheirKeys() throws Exception {
        assertEquals(0, run(capability(adapter("crm", idp, "allowLoopbackHttpDiscovery: true"))),
                text());
        assertEquals(0, run(capability(adapter("wiki", idp, "allowLoopbackHttpDiscovery: true"))),
                text());
        assertEquals("registered-1", login("crm-login").clientId());
        assertEquals("registered-2", login("wiki-login").clientId());
    }

    @Test
    void loginShouldTakeThePastedAddressWhenTheBrowserIsElsewhere() throws Exception {
        Path file = capability(adapter("crm", idp, "allowLoopbackHttpDiscovery: true"));
        // The terminal of a machine whose browser runs elsewhere: the address is read from what
        // the command prints, and what the browser ended on is typed in
        System.setIn(new InputStream() {
            private InputStream typed;

            @Override
            public int read() throws IOException {
                if (typed == null) {
                    typed = new ByteArrayInputStream((location() + "\n")
                            .getBytes(StandardCharsets.UTF_8));
                }
                return typed.read();
            }

            private String location() throws IOException {
                String url = text().lines().filter(line -> line.startsWith("http")).findFirst()
                        .orElseThrow();
                try (HttpClient http = HttpClient.newHttpClient()) {
                    return http.send(HttpRequest.newBuilder(URI.create(url)).build(),
                            HttpResponse.BodyHandlers.discarding()).headers()
                            .firstValue("Location").orElseThrow();
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
            }
        });
        assertEquals(0, run(url -> {
            throw new AssertionError("--no-browser opened one");
        }, file, "--no-browser"), text());
        assertEquals("r3fresh-1", login("crm-login").refreshToken());
    }

    @Test
    void loginShouldNeedAnOutputFileWhenTheBindIsNotAFile() throws Exception {
        Path file = capabilityAt(null,
                adapter("crm", idp, "allowLoopbackHttpDiscovery: true"));
        assertEquals(1, run(file), text());
        assertTrue(text().contains("--output") && text().contains("crm-login"), text());
        assertTrue(idp.registrations.isEmpty(), "Refused before anything is asked");

        Path kept = directory.resolve("login.json");
        assertEquals(0, run(file, "--output", kept.toString()), text());
        String value = IkanosMappers.json().readTree(Files.readString(kept)).path("crm-login")
                .asString();
        assertEquals("r3fresh-1", OAuth2Login.parse(value).refreshToken());
        assertTrue(text().contains("the environment variable crm-login"), text());
        assertNoSecretShown();
    }

    @Test
    void unreadableBindsFileShouldStopTheLoginWithoutBeingQuoted() throws Exception {
        Files.writeString(secrets(), "crm-login: [0ther-secret\n");
        assertEquals(1, run(capability(adapter("crm", idp, "allowLoopbackHttpDiscovery: true"))));
        assertTrue(text().contains("not valid YAML"), text());
        assertTrue(idp.registrations.isEmpty());
        assertNoSecretShown();
    }

    @Test
    void loginShouldSayWhenItEndsWithoutARefreshToken() throws Exception {
        idp.issuesRefreshTokens = false;
        assertEquals(0, run(capability(adapter("crm", idp, "allowLoopbackHttpDiscovery: true"))),
                text());
        assertTrue(text().contains("no refresh token"), text());
        assertNoSecretShown();
    }

    @Test
    void metadataDocumentShouldBePrintedForItsAddress() throws Exception {
        String url = "https://ikanos.example.com/client.json";
        assertEquals(0, run(capability(adapter("crm", idp, "clientMetadataUrl: \"" + url + "\"")),
                "--print-client-metadata", "--redirect-uri", "http://localhost:8971/callback"));
        JsonNode document = IkanosMappers.json().readTree(text());
        assertEquals(url, document.path("client_id").asString());
        assertEquals("http://localhost:8971/callback",
                document.path("redirect_uris").path(0).asString());
        assertTrue(idp.authorizations.isEmpty());
    }

    @Test
    void safeShouldKeepAServerFromRewritingTheTerminal() {
        assertEquals("a?[2Jb? c d e", AuthLoginCommand.safe("a\u001b[2Jb\u202e\nc\r\n  d\re"));
    }
}
