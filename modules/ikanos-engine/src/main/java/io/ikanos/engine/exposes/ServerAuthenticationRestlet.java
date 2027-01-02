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

import io.ikanos.engine.util.Resolver;
import io.ikanos.engine.util.Secrets;
import io.ikanos.spec.consumes.http.ApiKeyAuthenticationSpec;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.ikanos.spec.consumes.http.BasicAuthenticationSpec;
import io.ikanos.spec.consumes.http.BearerAuthenticationSpec;
import io.ikanos.spec.consumes.http.DigestAuthenticationSpec;
import io.ikanos.spec.consumes.http.OAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.http.OAuth2IntrospectionSpec;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Status;

import java.util.List;
import java.util.Map;

/**
 * Restlet responsible for API server-side authentication for bearer and apikey schemes.
 */
public class ServerAuthenticationRestlet extends Restlet {

    private final AuthenticationSpec authentication;
    private final Restlet next;
    private final Map<String, Object> bindings;

    public ServerAuthenticationRestlet(AuthenticationSpec authentication, Restlet next) {
        this(authentication, next, null);
    }

    public ServerAuthenticationRestlet(AuthenticationSpec authentication, Restlet next,
                                       Map<String, Object> bindings) {
        this.authentication = authentication;
        this.next = next;
        this.bindings = bindings != null ? bindings : Map.of();
    }

    @Override
    public void handle(Request request, Response response) {
        if (authentication == null || authentication.getType() == null) {
            next.handle(request, response);
            return;
        }

        String type = authentication.getType();
        boolean authorized = false;

        switch (type) {
            case "bearer":
                authorized = authenticateBearer(request);
                break;
            case "apikey":
                authorized = authenticateApiKey(request);
                break;
            default:
                // A configuration error that fails every request
                response.setStatus(Status.SERVER_ERROR_NOT_IMPLEMENTED);
                response.setEntity("Unsupported REST server authentication type: " + type,
                        MediaType.TEXT_PLAIN);
                return;
        }

        if (!authorized) {
            response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
            response.setEntity("Unauthorized", MediaType.TEXT_PLAIN);
            return;
        }

        next.handle(request, response);
    }

    private boolean authenticateBearer(Request request) {
        if (!(authentication instanceof BearerAuthenticationSpec bearerAuth)) {
            return false;
        }

        String expectedToken = Secrets.resolve(bearerAuth.getToken(), bindings);

        if (expectedToken == null || expectedToken.isBlank()) {
            return false;
        }

        String actualToken = null;

        if (request.getChallengeResponse() != null
                && request.getChallengeResponse().getRawValue() != null) {
            actualToken = request.getChallengeResponse().getRawValue();
        }

        if (actualToken == null || actualToken.isBlank()) {
            String authorization = request.getHeaders().getFirstValue("Authorization", true);

            if (authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
                actualToken = authorization.substring(7).trim();
            }
        }

        return Secrets.matches(expectedToken, actualToken);
    }

    /**
     * Whether the request carries the credential this authentication reads, valid or not: the
     * {@code Authorization} header for {@code bearer}, the key's header or query parameter for
     * {@code apikey}. A request without it may go through as anonymous when
     * {@code authentication.required} is {@code false} (#1291); one with it is checked.
     */
    boolean hasCredential(Request request) {
        if (authentication instanceof ApiKeyAuthenticationSpec apiKeyAuth) {
            String key = Secrets.resolve(apiKeyAuth.getKey(), bindings);
            if (key == null || key.isBlank()) {
                return true;
            }
            if (apiKeyAuth.isQueryPlacement()) {
                return request.getResourceRef() != null
                        && request.getResourceRef().getQueryAsForm() != null
                        && request.getResourceRef().getQueryAsForm().getFirst(key) != null;
            }
            return request.getHeaders().getFirstValue(key, true) != null;
        }
        return OptionalCredentialRestlet.hasAuthorizationHeader(request);
    }

    private boolean authenticateApiKey(Request request) {
        if (!(authentication instanceof ApiKeyAuthenticationSpec apiKeyAuth)) {
            return false;
        }

        String key = Secrets.resolve(apiKeyAuth.getKey(), bindings);
        String value = Secrets.resolve(apiKeyAuth.getValue(), bindings);

        // A blank expected value would match a blank header or query value (#856)
        if (key == null || key.isBlank() || value == null || value.isBlank()) {
            return false;
        }

        String actualValue = null;

        if (apiKeyAuth.isQueryPlacement()) {
            if (request.getResourceRef() != null
                    && request.getResourceRef().getQueryAsForm() != null) {
                actualValue = request.getResourceRef().getQueryAsForm().getFirstValue(key);
            }
        } else {
            actualValue = request.getHeaders().getFirstValue(key, true);
        }

        return Secrets.matches(value, actualValue);
    }

    /**
     * Checks, when the adapter is built, that the credentials a bearer, apikey, basic or digest
     * authentication expects are not blank, not even in part: an empty expected credential would
     * accept an empty one, and a partly empty one a guessable one (#856). Someone who wants no
     * credential removes the authentication block instead.
     *
     * <p>An oauth2 authentication that validates tokens by introspection (#1444) must declare an
     * {@code introspection} block whose {@code clientId}, {@code clientSecret} and, when declared,
     * {@code endpoint} are not blank, whose endpoint uses https, a loopback host or the
     * authorization server's origin, and whose {@code cacheTtl} is an ISO 8601 duration, not
     * negative and countable in milliseconds.</p>
     *
     * <p>A basic or digest password that is omitted stays an empty one, as decided in #699; a
     * declared one follows the same rule as the username.</p>
     *
     * @param authentication the adapter's authentication, may be null
     * @param bindings the capability's bindings, may be null
     * @param adapter how the error names the adapter, such as "the rest adapter 'shop' on port 8080"
     * @throws IllegalArgumentException naming the credential and its variables, never its value
     */
    static void requireCredentials(AuthenticationSpec authentication, Map<String, Object> bindings,
            String adapter) {
        if (authentication instanceof BearerAuthenticationSpec bearer) {
            requireNotBlank("bearer token", bearer.getToken(), bindings, adapter);
        } else if (authentication instanceof ApiKeyAuthenticationSpec apiKey) {
            requireNotBlank("apikey key", apiKey.getKey(), bindings, adapter);
            requireNotBlank("apikey value", apiKey.getValue(), bindings, adapter);
        } else if (authentication instanceof BasicAuthenticationSpec basic) {
            requireNotBlank("basic username", basic.getUsername(), bindings, adapter);
            requireDeclaredPassword("basic password", basic.getPassword(), bindings, adapter);
        } else if (authentication instanceof DigestAuthenticationSpec digest) {
            requireNotBlank("digest username", digest.getUsername(), bindings, adapter);
            requireDeclaredPassword("digest password", digest.getPassword(), bindings, adapter);
        } else if (authentication instanceof OAuth2AuthenticationSpec oauth2
                && oauth2.usesIntrospection()) {
            requireIntrospection(oauth2, bindings, adapter);
        }
    }

    /**
     * Fails when {@code tokenValidation: introspection} has no {@code introspection} block, a
     * credential or endpoint of it that renders blank, an endpoint that would get the tokens in
     * clear text, or a {@code cacheTtl} that is not a duration (#1444).
     */
    private static void requireIntrospection(OAuth2AuthenticationSpec oauth2,
            Map<String, Object> bindings, String adapter) {
        OAuth2IntrospectionSpec introspection = oauth2.getIntrospection();
        if (introspection == null) {
            throw new IllegalArgumentException("The oauth2 authentication of " + adapter
                    + " validates tokens by introspection but declares no 'introspection' block"
                    + " with the clientId and clientSecret to call the introspection endpoint"
                    + " with.");
        }
        requireNotBlank("oauth2 introspection clientId", introspection.getClientId(), bindings,
                adapter);
        requireNotBlank("oauth2 introspection clientSecret", introspection.getClientSecret(),
                bindings, adapter);
        if (introspection.getEndpoint() != null) {
            requireNotBlank("oauth2 introspection endpoint", introspection.getEndpoint(),
                    bindings, adapter);
            String endpoint = Secrets.resolve(introspection.getEndpoint(),
                    bindings != null ? bindings : Map.of());
            if (!OAuth2AuthenticationRestlet.isSafeIntrospectionEndpoint(endpoint,
                    oauth2.getAuthorizationServerUri())) {
                // Name the template, never the rendered value
                throw new IllegalArgumentException("The oauth2 introspection endpoint of "
                        + adapter + " (" + introspection.getEndpoint() + ") would receive the"
                        + " tokens and the client secret in clear text: use https://, a"
                        + " loopback host, or the origin of authorizationServerUri.");
            }
        }
        try {
            TokenIntrospection.cacheTtlMillis(introspection.cacheTtlOrDefault());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("The oauth2 introspection cacheTtl of " + adapter
                    + " (" + introspection.cacheTtlOrDefault() + ") is " + e.getMessage() + ".",
                    e);
        }
    }

    /** An omitted password is an empty one (#699); a declared one must not render blank. */
    private static void requireDeclaredPassword(String credential, char[] password,
            Map<String, Object> bindings, String adapter) {
        if (password != null) {
            requireNotBlank(credential, Secrets.password(password), bindings, adapter);
        }
    }

    /**
     * Fails when a variable of the credential names a whole bind namespace, when the credential
     * renders blank, and also when any of its variables is unbound or bound to a blank value:
     * {@code "sk-{{API_KY}}"} renders {@code "sk-"}, a value an attacker can guess when the
     * prefix is public.
     */
    private static void requireNotBlank(String credential, String template,
            Map<String, Object> bindings, String adapter) {
        Map<String, Object> values = bindings != null ? bindings : Map.of();
        List<String> namespaces = Resolver.namespaceVariables(template, values);
        if (!namespaces.isEmpty()) {
            // It would render, and so expect, every value of the namespace (#1064)
            throw new IllegalArgumentException("The " + credential + " of " + adapter + " "
                    + Resolver.describeNamespaceVariables(namespaces) + ".");
        }
        String resolved = Secrets.resolve(template, values);
        List<String> empty = Resolver.emptyVariables(template, values);
        boolean blank = resolved == null || resolved.isBlank();
        if (!blank && empty.isEmpty()) {
            return;
        }
        throw new IllegalArgumentException("The " + credential + " of " + adapter
                + (blank ? " is empty" : " has an empty part")
                + (empty.isEmpty() ? ""
                        : ": bind " + String.join(", ", empty) + " to a non-empty value")
                + ". To expose it without a credential, remove its authentication block.");
    }

}
