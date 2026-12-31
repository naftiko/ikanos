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

import java.util.List;
import java.util.Map;
import io.ikanos.engine.consumes.http.ConsumedAuthentication;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * What {@code ikanos auth login} obtained for one consumed adapter (#1336), kept as one JSON text
 * under the {@code binds} key its {@code login} names. The issuer, the client and the token are
 * one value on purpose: a credential is never read without the authorization server it belongs to.
 *
 * @param issuer                the authorization server the user signed in at
 * @param registration          how the client was chosen, see {@link Registration}
 * @param clientId              the client the user signed in with
 * @param clientSecret          the secret the registration or the user gave, or {@code null}; never
 *                              that of a declared client, which stays in its own bind
 * @param clientSecretExpiresAt when that secret expires, in epoch seconds, or {@code null}
 * @param clientAuthentication  how the client authenticates, a {@code clientAuthentication} value
 * @param clientScopes          the scopes the client was registered with, see {@link SignInClient}
 * @param redirectUri           the redirect address the client was registered with
 * @param resource              the RFC 8707 resource the token is for, or {@code null}
 * @param scopes                the scopes granted, or requested when the server did not say
 * @param refreshToken          the refresh token, or {@code null} when the server issued none
 * @param accessToken           the access token, only when there is no refresh token
 * @param accessTokenExpiresAt  when that access token expires, in epoch seconds, or {@code null}
 *                              (or the ID token, for {@code grant: jwtBearer})
 * @param requestedScopes       the scopes the sign-in asked for, whatever was granted (#1611)
 * @param subject               who signed in at an identity provider ({@code grant: jwtBearer}),
 *                              its {@code sub}, or {@code null}
 * @param idToken               the ID token of that sign-in, only when there is no refresh token
 */
public record OAuth2Login(String issuer, Registration registration, String clientId,
        String clientSecret, Long clientSecretExpiresAt, String clientAuthentication,
        List<String> clientScopes, String redirectUri, String resource, List<String> scopes, String refreshToken,
        String accessToken, Long accessTokenExpiresAt, List<String> requestedScopes,
        String subject, String idToken) {

    /** How the client of a login was chosen, in the order the MCP specification sets. */
    public enum Registration {
        /** The declared {@code clientId}. */
        DECLARED,
        /** The address of a Client ID Metadata Document. */
        METADATA_DOCUMENT,
        /** Registered at sign-in, with Dynamic Client Registration (RFC 7591). */
        DYNAMIC,
        /** Typed in by the user at sign-in. */
        ENTERED
    }

    public OAuth2Login {
        scopes = scopes == null ? List.of() : List.copyOf(scopes);
        clientScopes = clientScopes == null ? List.of() : List.copyOf(clientScopes);
        requestedScopes = requestedScopes == null ? List.of() : List.copyOf(requestedScopes);
        if (isBlank(issuer) || registration == null || isBlank(clientId)
                || isBlank(clientAuthentication)
                || (isBlank(refreshToken) && isBlank(accessToken) && isBlank(idToken))) {
            throw new IllegalArgumentException("not a login ikanos auth login wrote");
        }
    }

    /** A login whose sign-in asked for the scopes it was granted. */
    public OAuth2Login(String issuer, Registration registration, String clientId,
            String clientSecret, Long clientSecretExpiresAt, String clientAuthentication,
            List<String> clientScopes, String redirectUri, String resource, List<String> scopes,
            String refreshToken, String accessToken, Long accessTokenExpiresAt) {
        this(issuer, registration, clientId, clientSecret, clientSecretExpiresAt,
                clientAuthentication, clientScopes, redirectUri, resource, scopes, refreshToken,
                accessToken, accessTokenExpiresAt, scopes, null, null);
    }

    /**
     * Reads what {@link #toJson()} wrote.
     *
     * @throws IllegalArgumentException when {@code json} is not one; the message never quotes it
     */
    public static OAuth2Login parse(String json) {
        JsonNode node;
        try {
            node = json == null ? null : IkanosMappers.json().readTree(json);
        } catch (JacksonException e) {
            // Without the cause, whose message may quote the text
            node = null;
        }
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("not a login ikanos auth login wrote");
        }
        Registration registration = null;
        for (Registration known : Registration.values()) {
            if (known.name().equals(text(node, "registration"))) {
                registration = known;
            }
        }
        return new OAuth2Login(text(node, "issuer"), registration, text(node, "clientId"),
                text(node, "clientSecret"), number(node, "clientSecretExpiresAt"),
                text(node, "clientAuthentication"), texts(node, "clientScopes"),
                text(node, "redirectUri"), text(node, "resource"), texts(node, "scopes"), text(node, "refreshToken"),
                text(node, "accessToken"), number(node, "accessTokenExpiresAt"),
                texts(node, "requestedScopes"), text(node, "subject"), text(node, "idToken"));
    }

    /** @return the text to store, which holds the secrets: never print or log it */
    public String toJson() {
        ObjectNode node = IkanosMappers.json().createObjectNode();
        put(node, "issuer", issuer);
        put(node, "registration", registration.name());
        put(node, "clientId", clientId);
        put(node, "clientSecret", clientSecret);
        if (clientSecretExpiresAt != null) {
            node.put("clientSecretExpiresAt", clientSecretExpiresAt);
        }
        put(node, "clientAuthentication", clientAuthentication);
        if (!clientScopes.isEmpty()) {
            clientScopes.forEach(node.putArray("clientScopes")::add);
        }
        put(node, "redirectUri", redirectUri);
        put(node, "resource", resource);
        scopes.forEach(node.putArray("scopes")::add);
        put(node, "refreshToken", refreshToken);
        put(node, "accessToken", accessToken);
        if (accessTokenExpiresAt != null) {
            node.put("accessTokenExpiresAt", accessTokenExpiresAt);
        }
        requestedScopes.forEach(node.putArray("requestedScopes")::add);
        put(node, "subject", subject);
        put(node, "idToken", idToken);
        return node.toString();
    }

    /** @return whether the engine can renew the access token on its own */
    public boolean renews() {
        return refreshToken != null;
    }

    /** What stands for the user until it expires when the server issued no refresh token. */
    String unrenewed() {
        return idToken != null ? idToken : accessToken;
    }

    /** @return the command that signs a user in for the consumed adapter {@code namespace} */
    public static String command(String namespace) {
        return "ikanos auth login <capability file> --namespace " + namespace;
    }

    /**
     * The command that signs a user in again with more scopes. They come from the API and the
     * command is meant to be pasted, so it holds only those made of characters no shell gives a
     * meaning to and that no program takes for an option, each quoted all the same: single quotes are literal in a POSIX shell and in
     * PowerShell. The message lists every scope beside the command.
     */
    static String command(String namespace, List<String> scopes) {
        StringBuilder command = new StringBuilder(command(namespace));
        scopes.stream().filter(OAuth2Login::isSafeToPaste).forEach(scope ->
                command.append(" '--scope=").append(scope).append('\''));
        return command.toString();
    }

    /** Whether {@link #command(String, List)} names {@code scope}. */
    static boolean isSafeToPaste(String scope) {
        return scope.matches("[A-Za-z0-9][A-Za-z0-9._:/+~*@=-]{0,127}");
    }

    /** The message of an adapter nobody signed in for, naming the issuer when it is declared. */
    public static String missing(String namespace, String issuer) {
        return "consumes '" + namespace + "' has no login"
                + (isBlank(issuer) ? "" : " at " + issuer) + ": sign in with " + command(namespace);
    }

    /**
     * What keeps the engine from using the login bound to {@code spec}, or {@code null}: it is not
     * one, or it was obtained at another authorization server or with another client than the ones
     * now declared, whose credentials must not be mixed.
     *
     * @return a message naming the command to run, never a secret; or {@code null}
     */
    public static String unusable(String namespace, ConsumedOAuth2AuthenticationSpec spec,
            Map<String, Object> bindings) {
        OAuth2Login login;
        try {
            login = parse(render(namespace, spec.getLogin(), bindings));
        } catch (IllegalArgumentException e) {
            return "consumes '" + namespace + "': the value of its login is not one ikanos auth"
                    + " login wrote: sign in again with " + command(namespace);
        }
        String issuer;
        String clientId;
        try {
            issuer = spec.getIssuer() == null ? null
                    : render(namespace, spec.getIssuer(), bindings);
            clientId = spec.getClientId() == null ? null
                    : render(namespace, spec.getClientId(), bindings);
        } catch (IllegalArgumentException e) {
            // An unbound field: reported on its own
            return null;
        }
        if (issuer != null && !issuer.equals(login.issuer())) {
            return "consumes '" + namespace + "': its login was obtained at " + login.issuer()
                    + ", not at the declared issuer " + issuer + ", and credentials belong to one"
                    + " authorization server: sign in again with " + command(namespace);
        }
        if (clientId != null ? !clientId.equals(login.clientId())
                || login.registration() != Registration.DECLARED
                : login.registration() == Registration.DECLARED) {
            return "consumes '" + namespace + "': its login at " + login.issuer() + " was obtained"
                    + " with another client than the declared one: sign in again with "
                    + command(namespace);
        }
        return null;
    }

    private static String render(String namespace, String template, Map<String, Object> bindings) {
        return ConsumedAuthentication.render(template, bindings == null ? Map.of() : bindings,
                namespace + " oauth2 login");
    }

    private static String text(JsonNode node, String name) {
        String value = node.path(name).asString(null);
        return isBlank(value) ? null : value;
    }

    private static List<String> texts(JsonNode node, String name) {
        return node.path(name).isArray()
                ? node.path(name).valueStream().map(text -> text.asString("")).toList()
                : List.of();
    }

    private static Long number(JsonNode node, String name) {
        return node.path(name).isIntegralNumber() ? (Long) node.path(name).asLong() : null;
    }

    private static void put(ObjectNode node, String name, String value) {
        if (value != null) {
            node.put(name, value);
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** Names the issuer and how the client was chosen, never a secret or a token. */
    @Override
    public String toString() {
        return "OAuth2Login[issuer=" + issuer + ", registration=" + registration + "]";
    }
}
