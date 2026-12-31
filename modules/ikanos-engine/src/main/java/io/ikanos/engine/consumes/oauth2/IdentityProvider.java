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

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;
import org.restlet.Request;
import org.restlet.data.Form;
import io.ikanos.engine.consumes.http.ConsumedAuthentication;
import io.ikanos.engine.consumes.oauth2.OAuth2TokenManager.TokenRequestFailure;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import tools.jackson.databind.JsonNode;

/**
 * The enterprise identity provider of {@code grant: jwtBearer} (#1611): it gives the Identity
 * Assertion JWT Authorization Grant (ID-JAG) that {@link OAuth2TokenManager} trades at the MCP
 * authorization server, in exchange for the ID token of the user {@code ikanos auth login} signed
 * in (RFC 8693, draft-ietf-oauth-identity-assertion-authz-grant §4.3, and the MCP extension
 * {@code io.modelcontextprotocol/enterprise-managed-authorization}).
 *
 * <p>An ID token is what every such provider takes (a refresh token as the subject is only
 * optional), and it is short-lived: the refresh token of the sign-in gets another one here, and
 * the token manager keeps the one the provider rotates to, as it does for the other grants. The ID
 * token stays in memory. The grant is not kept at all: a new one is requested for each access
 * token.</p>
 *
 * <p>Only this server gets the refresh token, the ID token and the credentials of
 * {@code identityProvider}; it never gets those of the MCP authorization server. Not thread safe:
 * used under the lock of the token manager.</p>
 */
final class IdentityProvider {

    static final String GRANT_TOKEN_EXCHANGE = "urn:ietf:params:oauth:grant-type:token-exchange";
    static final String TYPE_ID_JAG = "urn:ietf:params:oauth:token-type:id-jag";
    static final String TYPE_ID_TOKEN = "urn:ietf:params:oauth:token-type:id_token";

    /** An ID token that ends sooner is replaced first, when it can be. */
    private static final Duration MARGIN = Duration.ofSeconds(60);

    /** The errors that say the ID token is no good any more. */
    private static final Set<String> SUBJECT_REFUSED = Set.of("invalid_request", "invalid_grant",
            "insufficient_user_authentication");

    /** Sends one token request of the manager and reads its answer. */
    interface Sender {
        /**
         * @param refusal what a non-2xx answer means
         * @param read    what a 2xx answer gives; runs before anything else fails
         */
        <T> T send(String endpoint, Supplier<Request> request, Refusal refusal, Answer<T> read)
                throws TokenRequestFailure;
    }

    /** The failure of a non-2xx answer. */
    interface Refusal {
        TokenRequestFailure of(int status, String body);
    }

    /** Reads the body of a 2xx answer. */
    interface Answer<T> {
        T of(String body) throws TokenRequestFailure;
    }

    /**
     * The grant to trade at the MCP authorization server.
     *
     * @param assertion the ID-JAG
     * @param scopes    the scopes it was issued for
     */
    record Grant(String assertion, List<String> scopes) {

        @Override
        public String toString() {
            return "Grant[scopes=" + scopes + "]";
        }
    }

    private final String namespace;
    private final ConsumedOAuth2AuthenticationSpec signIn;
    private final Map<String, Object> bindings;
    private final TokenEndpointDiscovery discovery;
    private final ClientAuthenticator authenticator;
    private final Sender sender;
    private TokenEndpointDiscovery.Discovered discovered;
    /** How the client authenticates: as declared, or as the provider's metadata allows. */
    private String method;
    private IdToken idToken;

    /**
     * @param signIn    the sign-in at the provider, {@code ConsumedOAuth2AuthenticationSpec.signInSpec()}
     * @param discovery reads the provider's metadata, or {@code null} when its endpoints are declared
     */
    IdentityProvider(String namespace, ConsumedOAuth2AuthenticationSpec signIn,
            Map<String, Object> bindings, TokenEndpointDiscovery discovery, Sender sender) {
        this.namespace = namespace;
        this.signIn = signIn;
        this.bindings = bindings;
        this.discovery = discovery;
        this.authenticator = new ClientAuthenticator(namespace + " identity provider", signIn,
                bindings);
        this.sender = sender;
        this.method = signIn.effectiveClientAuthentication();
    }

    /**
     * Requests a grant for the MCP authorization server {@code audience}.
     *
     * @param login        what the sign-in left
     * @param refreshToken its refresh token, or the one it was rotated to since; {@code null} when
     *                     the provider issued none
     * @param rotated      told the refresh token of an answer, if any, before anything can fail
     * @param audience     the issuer of the MCP authorization server
     * @param resource     the MCP server's resource identifier
     * @param scopes       the scopes to ask for, of the MCP server; may be empty
     */
    Grant grant(OAuth2Login login, String refreshToken, Consumer<String> rotated, String audience,
            String resource, List<String> scopes, Instant now) throws TokenRequestFailure {
        String endpoint = endpoint(login);
        IdToken subject = idToken(endpoint, login, refreshToken, rotated, now);
        Form form = new Form();
        form.add("grant_type", GRANT_TOKEN_EXCHANGE);
        form.add("requested_token_type", TYPE_ID_JAG);
        form.add("audience", audience);
        if (resource != null) {
            form.add("resource", resource);
        }
        if (!scopes.isEmpty()) {
            form.add("scope", String.join(" ", scopes));
        }
        form.add("subject_token", subject.value());
        form.add("subject_token_type", TYPE_ID_TOKEN);
        return sender.send(endpoint, () -> request(endpoint, form, now),
                (status, body) -> refused(status, body, audience),
                body -> grant(body, scopes));
    }

    private Grant grant(String body, List<String> asked) throws TokenRequestFailure {
        JsonNode answer = ClientAuthenticator.object(body);
        String grant = answer == null ? null : answer.path("access_token").asString(null);
        // The type is what tells the grant from an access token of the provider, which must not
        // reach another server
        if (grant == null || grant.isBlank()
                || !TYPE_ID_JAG.equals(answer.path("issued_token_type").asString(null))) {
            throw new TokenRequestFailure(Level.SEVERE, at() + " answered the token exchange"
                    + " without an ID-JAG: it does not support enterprise-managed authorization,"
                    + " or this client may not use it");
        }
        // Absent when it is the scope asked for (RFC 8693 §2.2.1)
        String granted = answer.path("scope").asString(null);
        return new Grant(grant, granted == null ? asked : BearerChallenge.scopes(granted,
                OAuth2TokenManager.MAX_LEARNT_SCOPES));
    }

    /** The ID token to exchange: the current one, or a new one for the refresh token. */
    private IdToken idToken(String endpoint, OAuth2Login login, String refreshToken,
            Consumer<String> rotated, Instant now) throws TokenRequestFailure {
        if (idToken != null && now.plus(MARGIN).isBefore(idToken.expiresAt())) {
            return idToken;
        }
        String clientId = login.clientId();
        if (refreshToken == null) {
            try {
                // Good to its last second: only the user can get another
                idToken = IdToken.read(login.idToken(), login.issuer(), clientId, null, now);
                return idToken;
            } catch (IllegalArgumentException e) {
                throw new TokenRequestFailure(Level.SEVERE, at() + ": " + e.getMessage()
                        + ", and it issued no refresh token: sign in again with "
                        + OAuth2Login.command(namespace));
            }
        }
        idToken = null;
        Form form = new Form();
        form.add("grant_type", "refresh_token");
        form.add("refresh_token", refreshToken);
        idToken = sender.send(endpoint, () -> request(endpoint, form, now),
                this::refreshRefused, body -> {
                    JsonNode answer = ClientAuthenticator.object(body);
                    if (answer != null) {
                        rotated.accept(answer.path("refresh_token").asString(null));
                    }
                    String value = answer == null ? null
                            : answer.path("id_token").asString(null);
                    if (value == null) {
                        throw new TokenRequestFailure(Level.SEVERE, at() + " refreshed the login"
                                + " without a new id_token, which the exchange needs");
                    }
                    return renewed(value, login, now);
                });
        return idToken;
    }

    private IdToken renewed(String value, OAuth2Login login, Instant now)
            throws TokenRequestFailure {
        IdToken read;
        try {
            read = IdToken.read(value, login.issuer(), login.clientId(), null, now);
        } catch (IllegalArgumentException e) {
            throw new TokenRequestFailure(Level.SEVERE, at() + ": " + e.getMessage());
        }
        if (login.subject() != null && !login.subject().equals(read.subject())) {
            // OpenID Connect Core §12.2
            throw new TokenRequestFailure(Level.SEVERE, at() + " refreshed the login with the ID"
                    + " token of another user: it is not used");
        }
        return read;
    }

    /** The provider's token endpoint, declared or found once in its metadata. */
    private String endpoint(OAuth2Login login) throws TokenRequestFailure {
        String declared = signIn.getTokenEndpoint();
        if (declared != null) {
            return render(declared, "token endpoint");
        }
        if (discovered == null) {
            if (discovery == null) {
                throw new TokenRequestFailure(Level.SEVERE, at() + " has no token endpoint");
            }
            TokenEndpointDiscovery.Discovered found;
            try {
                found = discovery.discover();
            } catch (TokenEndpointDiscovery.DiscoveryException e) {
                throw new TokenRequestFailure(Level.SEVERE, "identity provider discovery failed: "
                        + ServerText.line(e.getMessage()));
            }
            if (!login.issuer().equals(found.issuer())) {
                throw new TokenRequestFailure(Level.SEVERE, "the login belongs to "
                        + login.issuer() + ", not to identity provider " + found.issuer()
                        + ": sign in again with " + OAuth2Login.command(namespace));
            }
            try {
                method = ClientAuthenticator.chooseMethod(signIn, found.issuer(),
                        found.authMethods(), found.signingAlgorithms());
            } catch (IllegalArgumentException e) {
                throw new TokenRequestFailure(Level.SEVERE, e.getMessage());
            }
            discovered = found;
        }
        return discovered.tokenEndpoint();
    }

    private Request request(String endpoint, Form form, Instant now) {
        return authenticator.tokenRequest(endpoint, form, method,
                render(signIn.getClientId(), "client ID"),
                signIn.getClientSecret() == null ? null
                        : render(signIn.getClientSecret(), "client secret"), now);
    }

    private TokenRequestFailure refreshRefused(int status, String body) {
        TokenRequestFailure failure = OAuth2TokenManager.failure(status, body, at());
        String error = OAuth2TokenManager.errorCode(body);
        return "invalid_grant".equals(error) ? failure.because("the login there no longer holds"
                + " (revoked, expired, or its refresh token was rotated in an earlier run): sign in"
                + " again with " + OAuth2Login.command(namespace), false)
                : failure.whateverTheScopes();
    }

    /** What a refused exchange means, in the terms of the ID-JAG draft §4.3.4.3. */
    private TokenRequestFailure refused(int status, String body, String audience) {
        TokenRequestFailure failure = OAuth2TokenManager.failure(status, body, at());
        String error = OAuth2TokenManager.errorCode(body);
        if (error == null || status < 400 || status >= 500) {
            return failure;
        }
        if (SUBJECT_REFUSED.contains(error)) {
            // The next request starts from a new ID token, when there is a refresh token
            idToken = null;
            return failure.because("it does not take the identity of the login: if this goes on,"
                    + " sign in again with " + OAuth2Login.command(namespace), false);
        }
        return switch (error) {
            case "access_denied" -> failure.because("its policy does not let this user or client"
                    + " reach " + audience + " with these scopes: its administrator decides", true);
            case "invalid_target" -> failure.because("it does not know authorization server "
                    + audience + ", or the MCP server is not one of its resources", false);
            default -> failure;
        };
    }

    private String at() {
        return "identity provider " + (discovered != null ? discovered.issuer()
                : render(signIn.getIssuer(), "issuer"));
    }

    private String render(String template, String what) {
        return ConsumedAuthentication.render(template, bindings,
                namespace + " oauth2 identity provider " + what);
    }
}
