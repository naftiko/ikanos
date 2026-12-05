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
package io.ikanos.engine.consumes.http;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import io.ikanos.engine.consumes.oauth2.ClientAssertionKeys;
import io.ikanos.engine.util.Resolver;
import io.ikanos.engine.util.SecureUris;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.ContractClientSpec;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;

/**
 * Load-time checks of a consumed {@code oauth2} authentication (#260). The schema enforces most
 * of them, but the engine loads a capability without checking the schema, and code can build a
 * spec. A capability that fails one refuses to load, rather than failing every call.
 */
public final class ConsumedOAuth2Checks {

    /** Token request fields the engine sends itself, never taken from a parameter. */
    static final Set<String> RESERVED_PARAMETERS = Set.of("grant_type", "client_id",
            "client_secret", "client_assertion", "client_assertion_type", "scope",
            "refresh_token");

    /** The algorithms of a {@code privateKeyJwt} client assertion. */
    static final Set<String> SIGNING_ALGORITHMS = Set.of("RS256", "RS384", "ES256", "ES384");

    private ConsumedOAuth2Checks() {
    }

    /**
     * What keeps this engine from sending an {@code oauth2} credential for {@code client}, or
     * {@code null} when it can.
     *
     * @param client         the consumed adapter
     * @param authentication its authentication, of type {@code oauth2}
     * @return a message naming the problem, never a value; or {@code null}
     */
    static String unsupported(ClientSpec client, AuthenticationSpec authentication) {
        boolean mcp = client instanceof McpClientSpec;
        if (!(client instanceof HttpClientSpec) && !mcp
                && !(client instanceof ContractClientSpec)) {
            return "oauth2 authentication is only supported on consumes type http, mcp, grpc,"
                    + " graphql and smithy";
        }
        if (!(authentication instanceof ConsumedOAuth2AuthenticationSpec oauth2)) {
            return "this oauth2 authentication is the exposed form, which validates callers'"
                    + " tokens; a consumed adapter needs grant, tokenEndpoint and clientId";
        }
        if (isBlank(oauth2.getGrant()) || isBlank(oauth2.getClientId())) {
            return "an oauth2 credential needs a grant and a clientId";
        }
        boolean refresh =
                ConsumedOAuth2AuthenticationSpec.GRANT_REFRESH_TOKEN.equals(oauth2.getGrant());
        if (refresh && isBlank(oauth2.getRefreshToken())) {
            return "the refreshToken grant needs a refreshToken";
        }
        if (refresh && !isBindsReference(oauth2.getRefreshToken())) {
            // As the schema's SecretString: the token is never written in the capability
            return "refreshToken must be exactly one binds reference, such as"
                    + " {{secrets.REFRESH_TOKEN}}";
        }
        if (!refresh && !isBlank(oauth2.getRefreshToken())) {
            return "a refreshToken is only for the refreshToken grant";
        }
        if (!refresh
                && !ConsumedOAuth2AuthenticationSpec.GRANT_CLIENT_CREDENTIALS.equals(oauth2.getGrant())) {
            return "unknown oauth2 grant '" + oauth2.getGrant()
                    + "': use clientCredentials or refreshToken";
        }
        String method = oauth2.effectiveClientAuthentication();
        if (ConsumedOAuth2AuthenticationSpec.PRIVATE_KEY_JWT.equals(method)) {
            if (isBlank(oauth2.getPrivateKey())) {
                return "clientAuthentication privateKeyJwt needs a privateKey";
            }
            if (!SIGNING_ALGORITHMS.contains(oauth2.getSigningAlgorithm())) {
                return "clientAuthentication privateKeyJwt needs a signingAlgorithm: RS256,"
                        + " RS384, ES256 or ES384";
            }
        } else if (ConsumedOAuth2AuthenticationSpec.NONE.equals(method)) {
            if (!refresh) {
                return "clientAuthentication none is only for the refreshToken grant";
            }
            if (!isBlank(oauth2.getClientSecret()) || !isBlank(oauth2.getPrivateKey())) {
                return "clientAuthentication none sends no clientSecret or privateKey";
            }
        } else if (!ConsumedOAuth2AuthenticationSpec.CLIENT_SECRET_BASIC.equals(method)
                && !ConsumedOAuth2AuthenticationSpec.CLIENT_SECRET_POST.equals(method)) {
            return "unknown clientAuthentication '" + method + "'";
        } else if (isBlank(oauth2.getClientSecret())) {
            return "clientAuthentication " + method + " needs a clientSecret";
        }
        if (isBlank(oauth2.getTokenEndpoint()) && !mcp) {
            // An MCP adapter finds it through the server's metadata (#1220)
            return "an oauth2 credential needs a tokenEndpoint";
        }
        if (isBlank(oauth2.getTokenEndpoint()) && isBlank(oauth2.getIssuer())) {
            // The credentials are bound to the authorization server that issued them: the
            // server's own metadata does not get to choose which one receives them
            return "an MCP adapter that discovers its token endpoint needs an issuer: the"
                    + " authorization server its credentials belong to";
        }
        if (oauth2.getAllowLoopbackHttpDiscovery() != null && !mcp) {
            return "allowLoopbackHttpDiscovery is for consumes type mcp, which discovers its"
                    + " token endpoint";
        }
        if (oauth2.allowsLoopbackHttpDiscovery() && !isBlank(oauth2.getTokenEndpoint())) {
            // Nothing is discovered: the flag would only suggest a check that never runs
            return "allowLoopbackHttpDiscovery only applies to a discovered token endpoint:"
                    + " leave out tokenEndpoint, or the flag";
        }
        if (!mcp && oauth2.getResource() != null) {
            return "resource is for consumes type mcp; send it through tokenRequestParameters";
        }
        if (oauth2.getPropagation() != null && !ConsumedOAuth2AuthenticationSpec
                .PROPAGATION_SERVICE.equals(oauth2.getPropagation())) {
            return "propagation '" + oauth2.getPropagation()
                    + "' is not supported: only service, one token per adapter";
        }
        if (oauth2.getTokenRequestParameters() != null) {
            for (String name : oauth2.getTokenRequestParameters().keySet()) {
                if (RESERVED_PARAMETERS.contains(name) || (mcp && "resource".equals(name))) {
                    return "tokenRequestParameters cannot set '" + name
                            + "', which the engine sends itself";
                }
            }
        }
        return null;
    }

    /**
     * Finds the consumed {@code oauth2} credentials that the bindings alone cannot render, and
     * the token endpoints that resolve to plain HTTP outside the loopback interface. The token is
     * shared by every caller of the adapter, so its fields render from the bindings only, never
     * from call parameters or the caller's claims: unlike other credentials, an unbound variable
     * is an error, not a warning.
     *
     * @param spec     the capability spec, may be null
     * @param bindings the capability's bindings, may be null
     * @return one message per problem, naming the field and its variables, never a value
     */
    public static List<String> findBindingErrors(IkanosSpec spec, Map<String, Object> bindings) {
        List<String> errors = new ArrayList<>();
        for (ClientSpec client : ConsumedAuthentication.consumedClients(spec)) {
            AuthenticationSpec authentication = ConsumedAuthentication.authenticationOf(client);
            if (!(authentication instanceof ConsumedOAuth2AuthenticationSpec oauth2)) {
                continue;
            }
            String where = client.getNamespace() + " authentication";
            ConsumedAuthentication.credentials(oauth2, where).forEach((field, template) -> {
                List<String> unbound = Resolver.emptyVariables(template, bindings);
                if (!unbound.isEmpty()) {
                    errors.add(field + " uses " + String.join(", ", unbound)
                            + ", which no binding gives a value: an oauth2 credential renders"
                            + " from bindings only");
                }
            });
            String key = oauth2.getPrivateKey();
            if (key != null && SIGNING_ALGORITHMS.contains(oauth2.getSigningAlgorithm())
                    && Resolver.emptyVariables(key, bindings).isEmpty()
                    && Resolver.namespaceVariables(key, bindings).isEmpty()) {
                // Read at load, so a wrong key fails the capability, not every call (#1102)
                try {
                    ClientAssertionKeys.read(Resolver.resolveMustacheTemplate(key, bindings),
                            oauth2.getSigningAlgorithm());
                } catch (IllegalArgumentException e) {
                    errors.add(where + " private key: " + e.getMessage());
                }
            }
            String endpoint = oauth2.getTokenEndpoint();
            if (endpoint != null && Resolver.emptyVariables(endpoint, bindings).isEmpty()
                    && Resolver.namespaceVariables(endpoint, bindings).isEmpty()
                    && !SecureUris.isHttpsOrLoopback(
                            Resolver.resolveMustacheTemplate(endpoint, bindings))) {
                errors.add(where + " token endpoint must resolve to an https:// URI unless it"
                        + " targets localhost");
            }
            boolean loopbackHttp = oauth2.allowsLoopbackHttpDiscovery();
            String mcpEndpoint = client instanceof McpClientSpec mcp ? mcp.getEndpoint() : null;
            if (loopbackHttp && mcpEndpoint != null && resolvable(mcpEndpoint, bindings)
                    && !SecureUris.isLoopback(
                            Resolver.resolveMustacheTemplate(mcpEndpoint, bindings))) {
                // An upstream reached over the network must never steer the token request to
                // a loopback listener (#1337)
                errors.add(where + " allowLoopbackHttpDiscovery is only for an endpoint on the"
                        + " loopback interface (localhost, 127.0.0.0/8, [::1]): this one is not");
            }
            String issuer = oauth2.getIssuer();
            if (issuer != null && resolvable(issuer, bindings)) {
                String resolved = Resolver.resolveMustacheTemplate(issuer, bindings);
                if (loopbackHttp && !SecureUris.isHttpsOrLoopbackHttp(resolved)) {
                    errors.add(where + " issuer must resolve to an https:// URI, or http:// on"
                            + " the loopback interface with allowLoopbackHttpDiscovery");
                } else if (!loopbackHttp && !SecureUris.isHttps(resolved)) {
                    // Discovery refuses a plain-HTTP authorization server, so say so at load
                    errors.add(where + " issuer must resolve to an https:// URI: discovery does"
                            + " not accept plain HTTP, unless the endpoint is on the loopback"
                            + " interface and declares allowLoopbackHttpDiscovery");
                }
            }
        }
        return errors;
    }

    /** Whether every variable of {@code template} is a binding, so it renders at load. */
    private static boolean resolvable(String template, Map<String, Object> bindings) {
        return Resolver.emptyVariables(template, bindings).isEmpty()
                && Resolver.namespaceVariables(template, bindings).isEmpty();
    }

    /** Whether {@code value} is exactly one {@code binds} reference, as {@code SecretString}. */
    public static boolean isBindsReference(String value) {
        return value != null && value.matches("\\{\\{[A-Za-z0-9_.-]+\\}\\}");
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
