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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import io.ikanos.engine.consumes.oauth2.OAuth2Login.Registration;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;

/** The client of a sign-in, in the order of the MCP specification (#1336). */
class SignInClientsTest {

    private static final String ISSUER = "https://idp.example.com";
    private static final String REGISTER = ISSUER + "/register";
    private static final String DOCUMENT = "https://ikanos.example.com/client.json";
    private static final String REDIRECT = "http://127.0.0.1:8971/callback";
    private static final Instant NOW = Instant.parse("2026-12-29T00:00:00Z");

    private final ConsumedOAuth2AuthenticationSpec spec = new ConsumedOAuth2AuthenticationSpec();
    private final ScriptedHttp http = new ScriptedHttp();
    private final List<String> notes = new ArrayList<>();
    private String entered;
    private String enteredSecret;

    private final SignInClients.Prompt prompt = new SignInClients.Prompt() {
        @Override
        public String clientId(String issuer, String redirectUri) {
            return entered;
        }

        @Override
        public String clientSecret(String issuer) {
            return enteredSecret;
        }
    };

    @BeforeEach
    void authorizationCode() {
        spec.setGrant("authorizationCode");
        http.answer(REGISTER, 201, "{\"client_id\":\"dynamic-1\"}");
        http.answer(DOCUMENT, 200, ClientMetadataDocument.generate(DOCUMENT, "Ikanos", REDIRECT));
    }

    private static AuthorizationServer server(String issuer, String registration,
            boolean documents, List<String> methods) {
        return new AuthorizationServer(issuer, issuer + "/authorize", issuer + "/token",
                registration, List.of(), methods, List.of(), List.of("S256"), documents, true,
                true);
    }

    private SignInClient choose(AuthorizationServer server, OAuth2Login previous) {
        return new SignInClients("crm", spec, Map.of(), http, Clock.fixed(NOW, ZoneOffset.UTC))
                .choose(server, REDIRECT, List.of("crm.read"), "Ikanos: CRM", previous, prompt,
                        notes::add);
    }

    private static OAuth2Login login(String issuer, Registration registration, Long expires) {
        return new OAuth2Login(issuer, registration, "earlier", "secret", expires,
                "clientSecretBasic", List.of("crm.read"), REDIRECT, null, List.of(), "rt", null, null);
    }

    private String refusal(AuthorizationServer server) {
        return assertThrows(SignInException.class, () -> choose(server, null)).getMessage();
    }

    @Test
    void declaredClientShouldComeFirst() {
        spec.setClientId("declared");
        spec.setClientMetadataUrl(DOCUMENT);
        SignInClient client = choose(server(ISSUER, REGISTER, true, List.of("none")), null);
        assertEquals(Registration.DECLARED, client.registration());
        assertEquals("declared", client.id());
        assertTrue(http.sent.isEmpty());
    }

    @Test
    void metadataDocumentShouldComeBeforeRegistrationWhenSupported() {
        spec.setClientMetadataUrl(DOCUMENT);
        SignInClient client = choose(server(ISSUER, REGISTER, true, List.of("none")), null);
        assertEquals(Registration.METADATA_DOCUMENT, client.registration());
        assertEquals(DOCUMENT, client.id());
        assertEquals("none", client.authentication());
    }

    @Test
    void registrationShouldServeWhenTheServerDoesNotSupportTheDocument() {
        spec.setClientMetadataUrl(DOCUMENT);
        SignInClient client = choose(server(ISSUER, REGISTER, false, List.of("none")), null);
        assertEquals(Registration.DYNAMIC, client.registration());
        assertTrue(notes.getFirst().contains("does not support"), notes.toString());
        JsonNode asked = IkanosMappers.json().readTree(http.sent.getLast().body());
        assertEquals("native", asked.path("application_type").asString());
        assertEquals("none", asked.path("token_endpoint_auth_method").asString());
        assertEquals("crm.read", asked.path("scope").asString());
        assertEquals(REDIRECT, asked.path("redirect_uris").path(0).asString());
    }

    @Test
    void userShouldBeAskedLastAndWhenRegistrationIsRefusedByTheAdapter() {
        entered = " typed ";
        enteredSecret = "typed-secret";
        spec.setRegistration("none");
        SignInClient client = choose(server(ISSUER, REGISTER, false,
                List.of("client_secret_post")), null);
        assertEquals(Registration.ENTERED, client.registration());
        assertEquals("typed", client.id());
        assertEquals("clientSecretPost", client.authentication());
        assertFalse(client.toString().contains("typed-secret"));
        assertTrue(http.sent.isEmpty(), "registration: none must register nothing");
    }

    @Test
    void choiceShouldFailWithTheRedirectAddressWhenNobodyAnswers() {
        String message = refusal(server(ISSUER, null, false, List.of()));
        assertTrue(message.contains(REDIRECT) && message.contains("clientId"), message);
    }

    @Test
    void registeredClientShouldServeAgainAtItsIssuerOnly() {
        AuthorizationServer same = server(ISSUER, REGISTER, false, List.of("none"));
        assertEquals("earlier", choose(same, login(ISSUER, Registration.DYNAMIC, null)).id());
        assertTrue(http.sent.isEmpty());

        String other = "https://new-idp.example.com";
        http.answer(other + "/register", 201, "{\"client_id\":\"dynamic-2\"}");
        SignInClient again = choose(server(other, other + "/register", false, List.of("none")),
                login(ISSUER, Registration.DYNAMIC, null));
        assertEquals("dynamic-2", again.id());
        assertNull(again.secret());
        assertFalse(http.sent.getLast().body().contains("earlier"));
    }

    @Test
    void registeredClientShouldRegisterAgainForAScopeItWasNotRegisteredWith() {
        SignInClient client = new SignInClients("crm", spec, Map.of(), http).choose(
                server(ISSUER, REGISTER, false, List.of("none")), REDIRECT,
                List.of("crm.read", "crm.write"), "Ikanos", login(ISSUER, Registration.DYNAMIC,
                        null), prompt, notes::add);
        assertEquals("dynamic-1", client.id());
        assertEquals(List.of("crm.read", "crm.write"), client.scopes());
    }

    @Test
    void registeredClientShouldRegisterAgainWhenItsSecretExpired() {
        AuthorizationServer same = server(ISSUER, REGISTER, false, List.of("none"));
        assertEquals("dynamic-1", choose(same, login(ISSUER, Registration.DYNAMIC,
                NOW.getEpochSecond())).id());
    }

    @Test
    void enteredClientShouldNotServeAtAnotherIssuer() {
        AuthorizationServer other = server("https://new-idp.example.com", null, false, List.of());
        entered = "typed-again";
        assertEquals("typed-again",
                choose(other, login(ISSUER, Registration.ENTERED, null)).id());
    }

    @Test
    void registrationShouldKeepTheMethodAndSecretTheServerRegistered() {
        http.answer(REGISTER, 201, "{\"client_id\":\"c\",\"client_secret\":\"s\","
                + "\"client_secret_expires_at\":1900000000,"
                + "\"token_endpoint_auth_method\":\"client_secret_post\"}");
        SignInClient client = choose(server(ISSUER, REGISTER, false,
                List.of("client_secret_post")), null);
        assertEquals("clientSecretPost", client.authentication());
        assertEquals("s", client.secret());
        assertEquals(1900000000L, client.secretExpiresAt());
    }

    @Test
    void refusedRedirectAddressShouldSayWhatToTry() {
        http.answer(REGISTER, 400, "{\"error\":\"invalid_redirect_uri\"}");
        String message = refusal(server(ISSUER, REGISTER, false, List.of("none")));
        assertTrue(message.contains(REDIRECT) && message.contains("--redirect-uri")
                && message.contains("http://localhost:8971/callback"), message);
    }

    @Test
    void refusedRegistrationShouldSayToDeclareAClient() {
        http.answer(REGISTER, 403, "{\"error\":\"access_denied\"}");
        String message = refusal(server(ISSUER, REGISTER, false, List.of("none")));
        assertTrue(message.contains("HTTP 403, error access_denied")
                && message.contains("clientId"), message);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "[]", "{\"client_id\":\"https://other.example.com/c.json\"}",
        "{\"client_id\":\"" + DOCUMENT + "\"}",
        "{\"client_id\":\"" + DOCUMENT + "\",\"client_name\":\"x\","
                + "\"redirect_uris\":[\"https://app.example.com/callback\"]}"})
    void documentThatDoesNotMatchShouldStopTheSignIn(String document) {
        http.answer(DOCUMENT, 200, document);
        spec.setClientMetadataUrl(DOCUMENT);
        String message = refusal(server(ISSUER, REGISTER, true, List.of("none")));
        assertTrue(message.contains(DOCUMENT) && message.contains("--print-client-metadata"),
                message);
    }

    @Test
    void documentThatCannotBeReadFromHereShouldOnlyBeNoted() {
        http.answer(DOCUMENT, 503, "");
        spec.setClientMetadataUrl(DOCUMENT);
        assertEquals(DOCUMENT, choose(server(ISSUER, null, true, List.of("none")), null).id());
        assertTrue(notes.getFirst().contains("could not be read"), notes.toString());
    }

    @Test
    void loopbackRedirectShouldMatchWhateverItsPortButNotItsHostOrPath() {
        assertTrue(ClientMetadataDocument.sameRedirect("http://127.0.0.1:1/cb",
                "http://127.0.0.1:2/cb"));
        assertFalse(ClientMetadataDocument.sameRedirect("http://127.0.0.1:1/cb",
                "http://localhost:1/cb"));
        assertFalse(ClientMetadataDocument.sameRedirect("http://127.0.0.1:1/cb",
                "http://127.0.0.1:1/other"));
        assertFalse(ClientMetadataDocument.sameRedirect("not a uri", REDIRECT));
    }
}
