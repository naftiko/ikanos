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

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.Form;
import io.ikanos.engine.consumes.http.ConsumedAuthentication;
import io.ikanos.engine.consumes.oauth2.OAuth2Login.Registration;
import io.ikanos.engine.util.Secrets;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import tools.jackson.databind.JsonNode;

/**
 * One sign-in of a user, with the authorization code grant and PKCE (#1336): the address to send
 * the user to, the checks of the answer, and the exchange of the code. One instance per attempt:
 * it holds the {@code state}, the PKCE verifier and the issuer of that attempt. It opens nothing
 * and listens to nothing: {@code ikanos auth login} does, never a running engine.
 *
 * <p>The answer is checked in this order, and nothing of it is used before: its {@code state} is
 * ours; its {@code iss} is the issuer recorded before the user was sent there, compared as a plain
 * string (RFC 9207), and is there when the server's metadata says it sends one; then its
 * {@code error} or {@code code}.</p>
 */
public final class AuthorizationCodeFlow {

    private static final SecureRandom RANDOM = new SecureRandom();

    /** Longest text of the server shown to the user. */
    private static final int MAX_DESCRIPTION = 200;

    private final String namespace;
    private final ConsumedOAuth2AuthenticationSpec spec;
    private final Map<String, Object> bindings;
    private final SignInTarget target;
    private final SignInClient client;
    private final String redirectUri;
    private final List<String> scopes;
    private final Clock clock;
    private final String state = random();
    private final String verifier = random();
    private final String nonce = random();

    /**
     * @param namespace   the consumed adapter's namespace
     * @param spec        its authentication
     * @param bindings    what its fields render from
     * @param target      where the user signs in, and for what
     * @param client      the client, from {@link SignInClients}
     * @param redirectUri the address the answer comes to
     * @param scopes      the scopes to ask for, from {@link #scopes}; empty to send none
     * @throws SignInException when the server's metadata does not offer PKCE with S256, which MCP
     *                         clients must then refuse
     */
    public AuthorizationCodeFlow(String namespace, ConsumedOAuth2AuthenticationSpec spec,
            Map<String, Object> bindings, SignInTarget target, SignInClient client,
            String redirectUri, List<String> scopes) {
        this(namespace, spec, bindings, target, client, redirectUri, scopes, Clock.systemUTC());
    }

    AuthorizationCodeFlow(String namespace, ConsumedOAuth2AuthenticationSpec spec,
            Map<String, Object> bindings, SignInTarget target, SignInClient client,
            String redirectUri, List<String> scopes, Clock clock) {
        requirePkce(target);
        this.namespace = namespace;
        this.spec = spec;
        this.bindings = bindings;
        this.target = target;
        this.client = client;
        this.redirectUri = redirectUri;
        this.scopes = List.copyOf(scopes);
        this.clock = clock;
    }

    /**
     * Refuses a server whose metadata does not list PKCE with S256, as MCP clients must. Not an
     * identity provider, which that rule is not for: OpenID Connect metadata often leaves the list
     * out. PKCE is sent to it all the same, and its ID token must carry our {@code nonce}.
     *
     * @throws SignInException naming the server
     */
    public static void requirePkce(SignInTarget target) {
        AuthorizationServer server = target.server();
        if (!target.identity() && server.discovered() && !server.codeChallengeMethods().contains("S256")) {
            throw new SignInException("authorization server " + server.issuer() + " does not say"
                    + " it supports PKCE with S256 (code_challenge_methods_supported), without"
                    + " which a stolen code could be used: not signing in");
        }
    }

    /**
     * The scopes to ask for: the declared ones, else the ones the server asks for; with
     * {@code offline_access} when the authorization server lists it, since some issue a refresh
     * token only then. None at all when nothing says which.
     *
     * @param more scopes to ask for beside those, such as the ones a tool declares (#1611)
     */
    public static List<String> scopes(ConsumedOAuth2AuthenticationSpec spec,
            SignInTarget target, Collection<String> more) {
        List<String> scopes = new ArrayList<>(spec.getScopes() != null && !spec.getScopes()
                .isEmpty() ? spec.getScopes() : target.scopes());
        more.stream().filter(scope -> !scopes.contains(scope)).forEach(scopes::add);
        if (!scopes.isEmpty() && !scopes.contains("offline_access")
                && target.server().scopesSupported().contains("offline_access")) {
            scopes.add("offline_access");
        }
        return scopes;
    }

    /** @return the address to open in the user's browser; it holds no secret */
    public String authorizationUrl() {
        Map<String, String> query = new LinkedHashMap<>();
        if (spec.getAuthorizationRequestParameters() != null) {
            spec.getAuthorizationRequestParameters().forEach((name, value) -> query.put(name,
                    ConsumedAuthentication.render(value, bindings, namespace
                            + " oauth2 authorization request parameter '" + name + "'")));
        }
        query.put("response_type", "code");
        query.put("client_id", client.id());
        query.put("redirect_uri", redirectUri);
        if (!scopes.isEmpty()) {
            query.put("scope", String.join(" ", scopes));
        }
        query.put("state", state);
        query.put("code_challenge", challenge(verifier));
        query.put("code_challenge_method", "S256");
        if (target.resource() != null) {
            query.put("resource", target.resource());
        }
        if (target.identity()) {
            query.put("nonce", nonce);
        }
        // ASCII only, as the user reads it before opening it
        String endpoint = URI.create(target.server().authorizationEndpoint()).toASCIIString();
        StringBuilder url = new StringBuilder(endpoint);
        char separator = endpoint.indexOf('?') < 0 ? '?' : '&';
        for (Map.Entry<String, String> parameter : query.entrySet()) {
            url.append(separator).append(encode(parameter.getKey())).append('=')
                    .append(encode(parameter.getValue()));
            separator = '&';
        }
        return url.toString();
    }

    /**
     * Whether an answer is to this sign-in: its one {@code state} is ours. Another is to be
     * ignored, whatever it says, as anyone can send one to the redirect address.
     *
     * @param answer the parameters of the redirect, each with its values
     */
    public boolean answers(Map<String, List<String>> answer) {
        List<String> states = answer.getOrDefault("state", List.of());
        return states.size() == 1 && Secrets.matches(state, states.getFirst());
    }

    /**
     * The code of an answer.
     *
     * @throws SignInException when it does not come from the recorded issuer, or is an error
     */
    String code(Map<String, List<String>> answer) {
        if (!answers(answer)) {
            throw new SignInException("the answer is not to this sign-in: its state differs");
        }
        String issuer = target.server().issuer();
        List<String> sent = answer.getOrDefault("iss", List.of());
        if (sent.isEmpty() && target.server().sendsIssuer()) {
            throw new SignInException("the answer has no iss, which authorization server " + issuer
                    + " says it always sends: it may come from another server, and is not used");
        }
        if (!sent.isEmpty() && (sent.size() > 1 || !issuer.equals(sent.getFirst()))) {
            // Not quoted, nor the error it may carry: another server wrote them (RFC 9207)
            throw new SignInException("the answer names another issuer than " + issuer + ", where"
                    + " the user was sent: it is not used");
        }
        List<String> errors = answer.getOrDefault("error", List.of());
        if (!errors.isEmpty()) {
            List<String> descriptions = answer.getOrDefault("error_description", List.of());
            throw new SignInException("authorization server " + issuer + " did not sign the user in"
                    + ": " + ServerText.printable(errors.getFirst(), MAX_DESCRIPTION)
                    + (descriptions.isEmpty() ? "" : " ("
                            + ServerText.printable(descriptions.getFirst(), MAX_DESCRIPTION)
                            + ")"));
        }
        List<String> codes = answer.getOrDefault("code", List.of());
        if (codes.size() != 1 || codes.getFirst().isBlank()) {
            throw new SignInException("the answer of authorization server " + issuer
                    + " has no code");
        }
        return codes.getFirst();
    }

    /**
     * Checks the answer and exchanges its code.
     *
     * @param http   the client to reach the token endpoint with
     * @param answer the parameters of the redirect, each with its values
     * @return what to store
     * @throws SignInException when the answer or the exchange fails, never naming a value of it
     */
    public OAuth2Login complete(Restlet http, Map<String, List<String>> answer) {
        String code = code(answer);
        Form form = new Form();
        form.add("grant_type", "authorization_code");
        form.add("code", code);
        form.add("redirect_uri", redirectUri);
        form.add("code_verifier", verifier);
        if (target.resource() != null) {
            form.add("resource", target.resource());
        }
        if (spec.getTokenRequestParameters() != null) {
            spec.getTokenRequestParameters().forEach((name, value) -> form.add(name,
                    ConsumedAuthentication.render(value, bindings, namespace
                            + " oauth2 token request parameter '" + name + "'")));
        }
        String issuer = target.server().issuer();
        Instant now = clock.instant();
        Response response = http.handle(new ClientAuthenticator(namespace, spec, bindings)
                .tokenRequest(target.server().tokenEndpoint(), form, client.authentication(),
                        client.id(), client.secret(), now));
        String body = ClientAuthenticator.readBody(response);
        int status = response.getStatus() == null ? 0 : response.getStatus().getCode();
        if (status != 200) {
            String error = OAuth2TokenManager.errorCode(body);
            throw new SignInException(status <= 0
                    ? "the token endpoint of authorization server " + issuer
                            + " could not be reached"
                    : "the token endpoint of authorization server " + issuer
                            + " refused the sign-in (HTTP " + status
                            + (error == null ? "" : ", error " + error) + ")");
        }
        JsonNode tokens = ClientAuthenticator.object(body);
        String accessToken = tokens == null ? null : text(tokens, "access_token");
        if (accessToken == null
                || !"bearer".equalsIgnoreCase(tokens.path("token_type").asString(""))) {
            throw new SignInException("the token endpoint of authorization server " + issuer
                    + " answered without a Bearer access token");
        }
        String refreshToken = text(tokens, "refresh_token");
        Long expiresIn = OAuth2TokenManager.expiresIn(tokens.get("expires_in"));
        IdToken idToken = target.identity() ? idToken(tokens, now) : null;
        String granted = text(tokens, "scope");
        return new OAuth2Login(issuer, client.registration(), client.id(),
                // A declared secret stays in its own bind
                client.registration() == Registration.DECLARED ? null : client.secret(),
                client.secretExpiresAt(), client.authentication(), client.scopes(), redirectUri,
                target.resource(),
                granted == null ? scopes : Arrays.asList(granted.strip().split("\\s+")),
                refreshToken,
                // Kept only when it cannot be renewed: one secret less at rest
                refreshToken == null && idToken == null ? accessToken : null,
                refreshToken != null ? null
                        : idToken != null ? (Long) idToken.expiresAt().getEpochSecond()
                                : expiresIn != null ? (Long) (now.getEpochSecond() + expiresIn)
                                        : null,
                scopes, idToken == null ? null : idToken.subject(),
                refreshToken == null && idToken != null ? idToken.value() : null);
    }

    /** The ID token of the answer, which is what a sign-in at an identity provider is for. */
    private IdToken idToken(JsonNode tokens, Instant now) {
        String issuer = target.server().issuer();
        String value = text(tokens, "id_token");
        if (value == null) {
            throw new SignInException("identity provider " + issuer + " answered without an"
                    + " id_token: the client must be allowed the scope openid there");
        }
        try {
            return IdToken.read(value, issuer, client.id(), nonce, now);
        } catch (IllegalArgumentException e) {
            throw new SignInException("identity provider " + issuer + ": " + e.getMessage());
        }
    }

    /** The parameters of a redirect's query, decoded, each with its values in order. */
    public static Map<String, List<String>> parameters(String rawQuery) {
        Map<String, List<String>> parameters = new LinkedHashMap<>();
        if (rawQuery != null) {
            new Form(rawQuery).forEach(parameter -> parameters
                    .computeIfAbsent(parameter.getName(), name -> new ArrayList<>())
                    .add(parameter.getValue() == null ? "" : parameter.getValue()));
        }
        return parameters;
    }

    private static String text(JsonNode node, String name) {
        String value = node.path(name).asString(null);
        return value == null || value.isBlank() ? null : value;
    }

    /** The PKCE S256 challenge of {@code verifier} (RFC 7636 §4.2). */
    static String challenge(String verifier) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest
                    .getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 256 random bits: 43 characters, which a PKCE verifier may be (RFC 7636 §4.1). */
    private static String random() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** Names the adapter only: the rest is secret, or is what the answer is checked against. */
    @Override
    public String toString() {
        return "AuthorizationCodeFlow[" + namespace + "]";
    }
}
