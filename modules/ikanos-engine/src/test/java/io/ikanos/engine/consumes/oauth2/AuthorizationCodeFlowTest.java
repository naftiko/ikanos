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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.restlet.data.Form;
import io.ikanos.engine.consumes.oauth2.OAuth2Login.Registration;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;

/** One sign-in with the authorization code grant (#1336): the request, the checks, the exchange. */
class AuthorizationCodeFlowTest {

    private static final String ISSUER = "https://idp.example.com";
    private static final String TOKENS = ISSUER + "/token";
    private static final String REDIRECT = "http://127.0.0.1:8971/callback";
    private static final Instant NOW = Instant.parse("2026-12-29T00:00:00Z");

    private final ConsumedOAuth2AuthenticationSpec spec = new ConsumedOAuth2AuthenticationSpec();
    private final ScriptedHttp http = new ScriptedHttp();

    private static AuthorizationServer server(boolean sendsIssuer, List<String> challenges,
            List<String> scopes) {
        return new AuthorizationServer(ISSUER, ISSUER + "/authorize", TOKENS, null, scopes,
                List.of(), List.of(), challenges, false, sendsIssuer, true);
    }

    private AuthorizationCodeFlow flow(boolean sendsIssuer) {
        spec.setGrant("authorizationCode");
        SignInTarget target = new SignInTarget(server(sendsIssuer, List.of("S256"), List.of()),
                "https://mcp.example.com/mcp", List.of());
        return new AuthorizationCodeFlow("crm", spec, Map.of(), target,
                new SignInClient(Registration.DYNAMIC, "client-1", "s3cr3t", null,
                        "clientSecretBasic"),
                REDIRECT, List.of("crm.read"), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static Map<String, List<String>> query(AuthorizationCodeFlow flow) {
        return AuthorizationCodeFlow.parameters(
                URI.create(flow.authorizationUrl()).getRawQuery());
    }

    private static Map<String, List<String>> answer(AuthorizationCodeFlow flow, String... pairs) {
        Map<String, List<String>> answer = new HashMap<>();
        answer.put("state", query(flow).get("state"));
        for (int i = 0; i < pairs.length; i += 2) {
            answer.put(pairs[i], List.of(pairs[i + 1]));
        }
        return answer;
    }

    @Test
    void authorizationUrlShouldAskForACodeWithPkceStateAndResource() {
        spec.setAuthorizationRequestParameters(Map.of("prompt", "consent"));
        Map<String, List<String>> query = query(flow(true));
        assertEquals(List.of("code"), query.get("response_type"));
        assertEquals(List.of("client-1"), query.get("client_id"));
        assertEquals(List.of(REDIRECT), query.get("redirect_uri"));
        assertEquals(List.of("crm.read"), query.get("scope"));
        assertEquals(List.of("S256"), query.get("code_challenge_method"));
        assertEquals(List.of("https://mcp.example.com/mcp"), query.get("resource"));
        assertEquals(List.of("consent"), query.get("prompt"));
        assertEquals(43, query.get("code_challenge").getFirst().length());
        assertTrue(query.get("state").getFirst().length() >= 43);
    }

    @Test
    void authorizationUrlShouldBeAsciiWhateverTheServerPublishes() {
        AuthorizationServer server = AuthorizationServer.declared(ISSUER,
                ISSUER + "/a\u202eb?x=1", TOKENS);
        String url = new AuthorizationCodeFlow("crm", spec, Map.of(),
                new SignInTarget(server, null, List.of()), new SignInClient(Registration.DECLARED,
                        "c", null, null, "none"), REDIRECT, List.of()).authorizationUrl();
        assertTrue(url.startsWith(ISSUER + "/a%E2%80%AEb?x=1&response_type=code"), url);
    }

    @Test
    void eachFlowShouldHaveItsOwnStateAndChallenge() {
        Map<String, List<String>> one = query(flow(true));
        Map<String, List<String>> other = query(flow(true));
        assertNotEquals(one.get("state"), other.get("state"));
        assertNotEquals(one.get("code_challenge"), other.get("code_challenge"));
    }

    @Test
    void challengeShouldBeTheOneOfTheRfcExample() {
        // RFC 7636 Appendix B
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
                AuthorizationCodeFlow.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"));
    }

    @Test
    void codeShouldBeTakenWhenTheIssuerIsTheRecordedOneOrMayBeLeftOut() {
        AuthorizationCodeFlow advertised = flow(true);
        assertEquals("c", advertised.code(answer(advertised, "code", "c", "iss", ISSUER)));
        AuthorizationCodeFlow silent = flow(false);
        assertEquals("c", silent.code(answer(silent, "code", "c")));
        assertEquals("c", silent.code(answer(silent, "code", "c", "iss", ISSUER)));
    }

    @Test
    void codeShouldBeRefusedWhenAnAdvertisedIssuerIsMissing() {
        AuthorizationCodeFlow flow = flow(true);
        Map<String, List<String>> answer = answer(flow, "code", "c");
        SignInException refused = assertThrows(SignInException.class, () -> flow.code(answer));
        assertTrue(refused.getMessage().contains("has no iss"), refused.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://evil.example.com", "https://idp.example.com/",
        "https://IDP.example.com", "https://idp.example.com:443", ""})
    void codeShouldBeRefusedWhenTheIssuerIsNotTheSameString(String issuer) {
        for (boolean advertised : new boolean[] {true, false}) {
            AuthorizationCodeFlow flow = flow(advertised);
            Map<String, List<String>> answer = answer(flow, "code", "c", "iss", issuer);
            assertThrows(SignInException.class, () -> flow.code(answer));
        }
    }

    @Test
    void errorOfAnotherIssuerShouldNeverBeShown() {
        AuthorizationCodeFlow flow = flow(true);
        Map<String, List<String>> answer = answer(flow, "error", "phish",
                "error_description", "go to evil", "iss", "https://evil.example.com");
        String message = assertThrows(SignInException.class, () -> flow.code(answer)).getMessage();
        assertFalse(message.contains("phish") || message.contains("evil"), message);
    }

    @Test
    void errorOfTheRecordedIssuerShouldBeShownWithoutControlCharacters() {
        AuthorizationCodeFlow flow = flow(true);
        Map<String, List<String>> answer = answer(flow, "error", "access_denied",
                "error_description", "no\u001b[31m", "iss", ISSUER);
        String message = assertThrows(SignInException.class, () -> flow.code(answer)).getMessage();
        assertTrue(message.contains("access_denied (no?[31m)"), message);
    }

    @Test
    void answerShouldBeRefusedWhenItsStateDiffersOrIsRepeated() {
        AuthorizationCodeFlow flow = flow(false);
        String state = query(flow).get("state").getFirst();
        assertTrue(flow.answers(Map.of("state", List.of(state))));
        assertFalse(flow.answers(Map.of()));
        assertFalse(flow.answers(Map.of("state", List.of("other"))));
        assertFalse(flow.answers(Map.of("state", List.of(state, state))));
        assertThrows(SignInException.class,
                () -> flow.complete(http, Map.of("code", List.of("c"), "state", List.of("x"))));
        assertTrue(http.sent.isEmpty(), "No token request for another sign-in's answer");
    }

    @Test
    void completeShouldExchangeTheCodeAndKeepTheRefreshTokenOnly() {
        http.answer(TOKENS, 200, "{\"access_token\":\"at\",\"token_type\":\"bearer\","
                + "\"expires_in\":60,\"refresh_token\":\"r3fresh\",\"scope\":\"crm.read extra\"}");
        AuthorizationCodeFlow flow = flow(true);
        OAuth2Login login = flow.complete(http, answer(flow, "code", "c", "iss", ISSUER));

        assertEquals("r3fresh", login.refreshToken());
        assertNull(login.accessToken());
        assertEquals(List.of("crm.read", "extra"), login.scopes());
        assertEquals(ISSUER, login.issuer());
        assertEquals("s3cr3t", login.clientSecret());
        assertEquals(login, OAuth2Login.parse(login.toJson()));
        String shown = login + " " + flow;
        assertFalse(shown.contains("r3fresh") || shown.contains("s3cr3t"), shown);

        ScriptedHttp.Sent request = http.sent.getFirst();
        Form form = new Form(request.body());
        assertEquals("authorization_code", form.getFirstValue("grant_type"));
        assertEquals(REDIRECT, form.getFirstValue("redirect_uri"));
        assertEquals("https://mcp.example.com/mcp", form.getFirstValue("resource"));
        assertEquals(query(flow).get("code_challenge").getFirst(),
                AuthorizationCodeFlow.challenge(form.getFirstValue("code_verifier")));
        assertNull(form.getFirstValue("client_secret"), "Basic authentication carries it");
    }

    @Test
    void completeShouldKeepTheAccessTokenWhenTheServerIssuesNoRefreshToken() {
        http.answer(TOKENS, 200,
                "{\"access_token\":\"at\",\"token_type\":\"Bearer\",\"expires_in\":60}");
        AuthorizationCodeFlow flow = flow(false);
        OAuth2Login login = flow.complete(http, answer(flow, "code", "c"));
        assertFalse(login.renews());
        assertEquals("at", login.accessToken());
        assertEquals(NOW.getEpochSecond() + 60, login.accessTokenExpiresAt());
        assertEquals(List.of("crm.read"), login.scopes(), "The requested ones, as none is said");
    }

    @Test
    void completeShouldFailWithoutQuotingTheAnswerWhenTheExchangeIsRefused() {
        http.answer(TOKENS, 400, "{\"error\":\"invalid_grant\",\"error_description\":\"c0de\"}");
        AuthorizationCodeFlow flow = flow(false);
        Map<String, List<String>> answer = answer(flow, "code", "c0de");
        String message = assertThrows(SignInException.class,
                () -> flow.complete(http, answer)).getMessage();
        assertTrue(message.contains("invalid_grant"), message);
        assertFalse(message.contains("c0de"), message);
    }

    @Test
    void flowShouldRefuseAServerThatDoesNotListS256() {
        for (List<String> challenges : List.of(List.<String>of(), List.of("plain"))) {
            AuthorizationServer server = server(true, challenges, List.of());
            assertThrows(SignInException.class, () -> AuthorizationCodeFlow.requirePkce(
                    new SignInTarget(server, null, List.of())));
            // An OpenID provider often leaves the list out
            AuthorizationCodeFlow.requirePkce(SignInTarget.identity(server));
        }
        AuthorizationCodeFlow.requirePkce(new SignInTarget(
                AuthorizationServer.declared(ISSUER, "a", "t"), null, List.of()));
    }

    @Test
    void scopesShouldPreferTheDeclaredOnesAndAddOfflineAccessOnlyWhenListed() {
        AuthorizationServer plain = server(true, List.of("S256"), List.of("x"));
        AuthorizationServer offline = server(true, List.of("S256"), List.of("offline_access"));
        assertEquals(List.of("a"), AuthorizationCodeFlow.scopes(spec,
                new SignInTarget(plain, null, List.of("a")), List.of()));
        assertEquals(List.of("a", "offline_access"), AuthorizationCodeFlow.scopes(spec,
                new SignInTarget(offline, null, List.of("a")), List.of()));
        assertEquals(List.of(), AuthorizationCodeFlow.scopes(spec,
                new SignInTarget(offline, null, List.of()), List.of()));
        spec.setScopes(List.of("declared"));
        assertEquals(List.of("declared"), AuthorizationCodeFlow.scopes(spec,
                new SignInTarget(plain, null, List.of("a")), List.of()));
    }

    @Test
    void scopesShouldAddTheOnesOfTheToolsOnce() {
        assertEquals(List.of("a", "b"), AuthorizationCodeFlow.scopes(spec, new SignInTarget(
                server(true, List.of("S256"), List.of()), null, List.of("a")), List.of("a", "b")));
    }
}
