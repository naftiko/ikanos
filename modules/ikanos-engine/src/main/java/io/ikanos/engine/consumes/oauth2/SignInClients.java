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

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Preference;
import io.ikanos.engine.consumes.http.ConsumedAuthentication;
import io.ikanos.engine.consumes.http.IkanosHttpClientHelper;
import io.ikanos.engine.consumes.oauth2.OAuth2Login.Registration;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Chooses the client a user signs in with, in the order the MCP specification sets
 * (2026-07-28, "Client Registration", #1336), stopping at the first that applies:
 *
 * <ol>
 * <li>the declared {@code clientId}, even when the server supports the others;</li>
 * <li>the address of the Client ID Metadata Document, when the server supports them;</li>
 * <li>Dynamic Client Registration (RFC 7591), when the server has a
 * {@code registration_endpoint} and the adapter does not say {@code registration: none};</li>
 * <li>the client the user enters.</li>
 * </ol>
 *
 * <p>A registered or entered client belongs to the issuer it was obtained at: an earlier login is
 * used again there only, and at another one the client registers, or the user is asked, again. A
 * registered one is also left when it was not registered with every scope now asked for.</p>
 */
public final class SignInClients {

    /** Asks the user for a client the authorization server's operator registered. */
    public interface Prompt {
        /**
         * @param issuer the authorization server the client must be registered at
         * @param redirectUri the redirect address to register
         * @return the client ID, or {@code null} or blank when there is nobody to ask
         */
        String clientId(String issuer, String redirectUri);

        /** @return its secret, or {@code null} or blank for a public client */
        String clientSecret(String issuer);
    }

    private static final List<String> SECRET_METHODS =
            List.of("client_secret_basic", "client_secret_post");

    private final String namespace;
    private final ConsumedOAuth2AuthenticationSpec spec;
    private final Map<String, Object> bindings;
    private final Restlet http;
    private final Clock clock;

    /**
     * @param namespace the consumed adapter's namespace
     * @param spec      its authentication
     * @param bindings  what its fields render from
     * @param http      the client to register with
     */
    public SignInClients(String namespace, ConsumedOAuth2AuthenticationSpec spec,
            Map<String, Object> bindings, Restlet http) {
        this(namespace, spec, bindings, http, Clock.systemUTC());
    }

    SignInClients(String namespace, ConsumedOAuth2AuthenticationSpec spec,
            Map<String, Object> bindings, Restlet http, Clock clock) {
        this.namespace = namespace;
        this.spec = spec;
        this.bindings = bindings;
        this.http = http;
        this.clock = clock;
    }

    /**
     * @param server      where the user signs in
     * @param redirectUri the redirect address the sign-in listens on
     * @param scopes      the scopes it asks for
     * @param clientName  the name a registered client shows the user
     * @param previous    the earlier login whose client may serve again, or {@code null}
     * @param prompt      asks the user, as the last resort
     * @param notes       told what the user should know, never a secret
     * @return the client
     * @throws SignInException when no client can be had, saying why and what to declare
     */
    public SignInClient choose(AuthorizationServer server, String redirectUri,
            List<String> scopes, String clientName, OAuth2Login previous, Prompt prompt,
            Consumer<String> notes) {
        if (spec.getClientId() != null) {
            return declared(server);
        }
        if (spec.getClientMetadataUrl() != null) {
            if (server.metadataDocuments()) {
                String url = render(spec.getClientMetadataUrl(), "client metadata URL");
                if (!ClientMetadataDocument.check(http, url, redirectUri)) {
                    notes.accept("The Client ID Metadata Document at " + url + " could not be read"
                            + " from here, so it was not checked; the authorization server reads"
                            + " it from its own network.");
                }
                return new SignInClient(Registration.METADATA_DOCUMENT, url, null, null,
                        ConsumedOAuth2AuthenticationSpec.NONE);
            }
            notes.accept("Authorization server " + server.issuer() + " does not support Client ID"
                    + " Metadata Documents, so clientMetadataUrl is not used.");
        }
        SignInClient known = again(server, redirectUri, previous);
        if (server.registrationEndpoint() != null && spec.allowsDynamicRegistration()) {
            return known != null && known.registration() == Registration.DYNAMIC
                    && known.scopes().containsAll(scopes) ? known
                    : register(server, redirectUri, scopes, clientName);
        }
        return known != null && known.registration() == Registration.ENTERED ? known
                : ask(server, redirectUri, prompt);
    }

    private SignInClient declared(AuthorizationServer server) {
        String method;
        if (server.discovered()) {
            try {
                method = ClientAuthenticator.chooseMethod(spec, server.issuer(),
                        // What RFC 8414 says a server that lists none accepts
                        server.authMethods().isEmpty() ? List.of("client_secret_basic")
                                : server.authMethods(), server.signingAlgorithms());
            } catch (IllegalArgumentException e) {
                throw new SignInException(e.getMessage());
            }
        } else {
            method = spec.effectiveClientAuthentication();
        }
        return new SignInClient(Registration.DECLARED, render(spec.getClientId(), "client ID"),
                spec.getClientSecret() == null ? null
                        : render(spec.getClientSecret(), "client secret"), null, method);
    }

    /** The client of an earlier login at the same issuer, still usable, or {@code null}. */
    private SignInClient again(AuthorizationServer server, String redirectUri,
            OAuth2Login previous) {
        if (previous == null || !previous.issuer().equals(server.issuer())
                || !redirectUri.equals(previous.redirectUri())
                || (previous.clientSecretExpiresAt() != null
                        && previous.clientSecretExpiresAt() <= clock.instant().getEpochSecond())) {
            return null;
        }
        return new SignInClient(previous.registration(), previous.clientId(),
                previous.clientSecret(), previous.clientSecretExpiresAt(),
                previous.clientAuthentication(), previous.clientScopes());
    }

    private SignInClient register(AuthorizationServer server, String redirectUri,
            List<String> scopes, String clientName) {
        String asked = server.authMethods().isEmpty() || server.authMethods().contains("none")
                ? "none" : SECRET_METHODS.stream().filter(server.authMethods()::contains)
                        .findFirst().orElseThrow(() -> new SignInException("authorization server "
                                + server.issuer() + " accepts only " + server.authMethods()
                                + " as client authentication, which a client that registers"
                                + " itself does not have: declare a clientId"));
        ObjectNode metadata = ClientMetadataDocument.metadata(clientName, redirectUri);
        metadata.put("token_endpoint_auth_method", asked);
        if (!scopes.isEmpty()) {
            metadata.put("scope", String.join(" ", scopes));
        }
        Request request = new Request(Method.POST, server.registrationEndpoint());
        request.setEntity(metadata.toString(), MediaType.APPLICATION_JSON);
        request.getClientInfo().getAcceptedMediaTypes()
                .add(new Preference<>(MediaType.APPLICATION_JSON));
        request.getAttributes().put(IkanosHttpClientHelper.NO_REDIRECTS, Boolean.TRUE);
        Response response = http.handle(request);
        String body = ClientAuthenticator.readBody(response);
        int status = response.getStatus() == null ? 0 : response.getStatus().getCode();
        if (status != 201 && status != 200) {
            throw refused(server, redirectUri, status, body);
        }
        JsonNode answer = ClientAuthenticator.object(body);
        String id = answer == null ? null : answer.path("client_id").asString(null);
        if (id == null || id.isBlank()) {
            throw new SignInException("authorization server " + server.issuer()
                    + " answered the client registration without a client_id");
        }
        // The server may have registered another method than the one asked for (RFC 7591 §3.2.1)
        String method = answer.path("token_endpoint_auth_method").asString(asked);
        String secret = answer.path("client_secret").asString(null);
        boolean needsSecret = SECRET_METHODS.contains(method);
        if (!needsSecret && !"none".equals(method)) {
            throw new SignInException("authorization server " + server.issuer()
                    + " registered the client for an authentication method ikanos auth login does"
                    + " not support: declare a clientId");
        }
        if (needsSecret && (secret == null || secret.isBlank())) {
            throw new SignInException("authorization server " + server.issuer()
                    + " registered the client for " + method + " without a client_secret");
        }
        long expires = answer.path("client_secret_expires_at").asLong(0);
        return new SignInClient(Registration.DYNAMIC, id, needsSecret ? secret : null,
                needsSecret && expires > 0 ? expires : null, specName(method), scopes);
    }

    private static SignInException refused(AuthorizationServer server, String redirectUri,
            int status, String body) {
        String error = OAuth2TokenManager.errorCode(body);
        String answer = status <= 0 ? "could not be reached to register a client"
                : "refused to register a client (HTTP " + status
                        + (error == null ? "" : ", error " + error) + ")";
        String redirect = "invalid_redirect_uri".equals(error)
                ? ": it does not accept the redirect address " + redirectUri + " of a native"
                        + " application. Try another with --redirect-uri, such as "
                        + (redirectUri.contains("127.0.0.1") ? "http://localhost:8971/callback"
                                : "http://127.0.0.1:8971/callback") + ", or"
                : ".";
        return new SignInException("authorization server " + server.issuer() + " " + answer
                + redirect + (redirect.equals(".") ? " Declare" : " declare")
                + " the clientId of a client registered there, with its issuer");
    }

    private SignInClient ask(AuthorizationServer server, String redirectUri, Prompt prompt) {
        String id = prompt.clientId(server.issuer(), redirectUri);
        if (id == null || id.isBlank()) {
            throw new SignInException("no client to sign in with at " + server.issuer() + ": it"
                    + (spec.allowsDynamicRegistration() ? " offers no client registration"
                            : " could not be registered, as the adapter says registration: none")
                    + ". Register a client there with the redirect address " + redirectUri
                    + ", then declare its clientId and issuer, or enter it in a terminal");
        }
        String secret = prompt.clientSecret(server.issuer());
        boolean confidential = secret != null && !secret.isBlank();
        String method = !confidential ? ConsumedOAuth2AuthenticationSpec.NONE
                : !server.authMethods().contains("client_secret_basic")
                        && server.authMethods().contains("client_secret_post")
                                ? ConsumedOAuth2AuthenticationSpec.CLIENT_SECRET_POST
                                : ConsumedOAuth2AuthenticationSpec.CLIENT_SECRET_BASIC;
        return new SignInClient(Registration.ENTERED, id.strip(),
                confidential ? secret : null, null, method);
    }

    private static String specName(String wireName) {
        return switch (wireName) {
            case "client_secret_basic" -> ConsumedOAuth2AuthenticationSpec.CLIENT_SECRET_BASIC;
            case "client_secret_post" -> ConsumedOAuth2AuthenticationSpec.CLIENT_SECRET_POST;
            default -> ConsumedOAuth2AuthenticationSpec.NONE;
        };
    }

    private String render(String template, String what) {
        return ConsumedAuthentication.render(template, bindings, namespace + " oauth2 " + what);
    }
}
