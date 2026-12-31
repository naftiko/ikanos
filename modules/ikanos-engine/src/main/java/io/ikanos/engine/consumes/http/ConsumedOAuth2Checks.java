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

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import io.ikanos.engine.consumes.oauth2.BearerChallenge;
import io.ikanos.engine.consumes.oauth2.ClientAssertionKeys;
import io.ikanos.engine.consumes.oauth2.OAuth2Login;
import io.ikanos.engine.util.Resolver;
import io.ikanos.engine.util.SecureUris;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.ContractClientSpec;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.http.ConsumedTokenExchangeSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientToolSpec;
import io.ikanos.spec.consumes.smithy.SmithyClientSpec;
import io.ikanos.spec.exposes.control.DurabilitySpec;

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

    /** Fields of an authorization code exchange, never taken from a parameter either. */
    static final Set<String> RESERVED_CODE_PARAMETERS =
            Set.of("code", "code_verifier", "redirect_uri");

    /** The field of a JWT bearer token request, never taken from a parameter either. */
    static final String RESERVED_JWT_BEARER_PARAMETER = "assertion";

    /** Fields of the exchange of a caller's token, or that {@code tokenExchange} sets (#1631). */
    static final Set<String> RESERVED_EXCHANGE_PARAMETERS = Set.of("subject_token",
            "subject_token_type", "actor_token", "actor_token_type", "requested_token_type",
            "requested_token_use", "assertion", "audience", "resource");

    /** Authorization request parameters {@code ikanos auth login} sends itself, or never sends. */
    static final Set<String> RESERVED_AUTHORIZATION_PARAMETERS = Set.of("response_type",
            "response_mode", "client_id", "client_secret", "redirect_uri", "scope", "state",
            "code_challenge", "code_challenge_method", "request", "request_uri");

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
        String propagation = oauth2.getPropagation();
        boolean exchange = oauth2.exchangesCallerToken();
        if (propagation != null && !exchange
                && !ConsumedOAuth2AuthenticationSpec.PROPAGATION_SERVICE.equals(propagation)) {
            return "unknown propagation '" + propagation + "': use service or exchange";
        }
        String exchangeProblem = exchange ? unsupportedExchange(client, oauth2)
                : oauth2.getTokenExchange() != null
                        ? "tokenExchange is only for propagation: exchange" : null;
        if (exchangeProblem != null) {
            return exchangeProblem;
        }
        boolean login = oauth2.usesLogin();
        boolean identity = oauth2.exchangesIdentity();
        if ((!exchange && isBlank(oauth2.getGrant())) || (!login && isBlank(oauth2.getClientId()))) {
            return "an oauth2 credential needs a grant and a clientId";
        }
        String loginProblem = login ? unsupportedLogin(oauth2, mcp) : onlyForLogin(oauth2);
        if (loginProblem == null) {
            loginProblem = identity ? unsupportedIdentity(client, oauth2)
                    : oauth2.getIdentityProvider() != null
                            ? "identityProvider is only for the jwtBearer grant" : null;
        }
        if (loginProblem != null) {
            return loginProblem;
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
        if (!refresh && !login && !identity && !exchange
                && !ConsumedOAuth2AuthenticationSpec.GRANT_CLIENT_CREDENTIALS.equals(oauth2.getGrant())) {
            return "unknown oauth2 grant '" + oauth2.getGrant()
                    + "': use clientCredentials, refreshToken, authorizationCode or jwtBearer";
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
            if (!refresh && !login && !identity) {
                return "clientAuthentication none is only for the refreshToken,"
                        + " authorizationCode and jwtBearer grants";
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
        if (isBlank(oauth2.getTokenEndpoint()) && isBlank(oauth2.getIssuer())
                && (!login || !isBlank(oauth2.getClientId()))) {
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
            return "resource is for consumes type mcp; send it through "
                    + (exchange ? "tokenExchange" : "tokenRequestParameters");
        }
        if (oauth2.waitsForChallenge() && client instanceof ContractClientSpec
                && !(client instanceof SmithyClientSpec)) {
            return "lazy is for consumes type http, mcp and smithy, whose API answers 401 to a"
                    + " call without a credential";
        }
        if (oauth2.getTokenRequestParameters() != null) {
            for (String name : oauth2.getTokenRequestParameters().keySet()) {
                if (RESERVED_PARAMETERS.contains(name) || (mcp && "resource".equals(name))
                        || (login && RESERVED_CODE_PARAMETERS.contains(name))
                        || (identity && RESERVED_JWT_BEARER_PARAMETER.equals(name))
                        || (exchange && RESERVED_EXCHANGE_PARAMETERS.contains(name))) {
                    return "tokenRequestParameters cannot set '" + name
                            + "', which the engine sends itself";
                }
            }
        }
        return null;
    }

    /**
     * Why the {@code scopes} of a consumed MCP tool (#1611) cannot be requested, or {@code null}:
     * they are for the token of an {@code oauth2} authentication that can ask for more.
     */
    static String unsupportedToolScopes(ClientSpec client) {
        if (!(client instanceof McpClientSpec mcp)) {
            return null;
        }
        for (Map.Entry<String, McpClientToolSpec> tool : mcp.getTools().entrySet()) {
            List<String> scopes = tool.getValue() == null ? null : tool.getValue().getScopes();
            if (scopes == null) {
                continue;
            }
            if (!(mcp.getAuthentication() instanceof ConsumedOAuth2AuthenticationSpec oauth2)) {
                return "the scopes of tool '" + tool.getKey()
                        + "' need an oauth2 authentication to request them";
            }
            if (ConsumedOAuth2AuthenticationSpec.GRANT_REFRESH_TOKEN.equals(oauth2.getGrant())) {
                return "the scopes of tool '" + tool.getKey() + "' cannot be requested with the"
                        + " refreshToken grant, whose token carries only the scopes the user"
                        + " granted: list them in the scopes of authentication";
            }
            if (scopes.stream().anyMatch(scope -> !BearerChallenge.isScope(scope))) {
                return "the scopes of tool '" + tool.getKey() + "' must be scope tokens: printable"
                        + " ASCII without spaces, double quotes or backslashes";
            }
        }
        return null;
    }

    /** What {@code propagation: exchange} (#1631) lacks or cannot take, or {@code null}. */
    private static String unsupportedExchange(ClientSpec client,
            ConsumedOAuth2AuthenticationSpec oauth2) {
        if (oauth2.getGrant() != null) {
            return "propagation: exchange takes no grant: the exchange of the caller's token is"
                    + " the grant";
        }
        if (client instanceof McpClientSpec mcp) {
            if (!McpClientSpec.PROTOCOL_MODERN.equals(mcp.protocol())) {
                return "propagation: exchange needs protocolVersion: modern, since the session of"
                        + " an earlier revision is shared by the callers";
            }
            if (mcp.isDiscoveryVerify()) {
                return "propagation: exchange needs discovery: off, since there is no caller at"
                        + " start-up to verify the tools for";
            }
        }
        ConsumedTokenExchangeSpec exchange = oauth2.effectiveTokenExchange();
        String type = exchange.getRequestedTokenType();
        switch (exchange.effectiveProtocol()) {
            case ConsumedTokenExchangeSpec.RFC_8693 -> {
                if (client instanceof McpClientSpec && exchange.getResource() != null) {
                    return "the resource of consumes type mcp is that of authentication, not of"
                            + " tokenExchange";
                }
                if (type != null && !ConsumedTokenExchangeSpec.ACCESS_TOKEN.equals(type)
                        && !ConsumedTokenExchangeSpec.JWT.equals(type)) {
                    return "unknown requestedTokenType '" + type + "': use accessToken or jwt";
                }
            }
            case ConsumedTokenExchangeSpec.ENTRA_ON_BEHALF_OF -> {
                if (oauth2.getScopes() == null || oauth2.getScopes().isEmpty()) {
                    return "tokenExchange protocol entraOnBehalfOf needs scopes, which name the"
                            + " API";
                }
                if (exchange.getAudience() != null || exchange.getResource() != null
                        || type != null || oauth2.getResource() != null) {
                    return "tokenExchange protocol entraOnBehalfOf takes no audience, resource or"
                            + " requestedTokenType: scopes name the API";
                }
            }
            default -> {
                return "unknown tokenExchange protocol '" + exchange.effectiveProtocol()
                        + "': use rfc8693 or entraOnBehalfOf";
            }
        }
        return null;
    }

    /** What an {@code authorizationCode} credential lacks or cannot take, or {@code null}. */
    private static String unsupportedLogin(ConsumedOAuth2AuthenticationSpec oauth2, boolean mcp) {
        if (!isBindsReference(oauth2.getLogin())) {
            return "the authorizationCode grant needs a login: exactly one binds reference, such"
                    + " as {{secrets.CRM_LOGIN}}, where ikanos auth login keeps what it obtained";
        }
        boolean authorizationEndpoint = !isBlank(oauth2.getAuthorizationEndpoint());
        boolean tokenEndpoint = !isBlank(oauth2.getTokenEndpoint());
        boolean clientId = !isBlank(oauth2.getClientId());
        if (!mcp || authorizationEndpoint || tokenEndpoint) {
            if (!authorizationEndpoint || !tokenEndpoint) {
                return "the authorizationCode grant needs an authorizationEndpoint and a"
                        + " tokenEndpoint" + (mcp ? ", or neither, to have both discovered" : "");
            }
            if (!clientId) {
                return "the authorizationCode grant with declared endpoints needs a clientId";
            }
            if (oauth2.getClientMetadataUrl() != null || oauth2.getRegistration() != null) {
                return "clientMetadataUrl and registration are for consumes type mcp, when it"
                        + " discovers its authorization server";
            }
            if (isBlank(oauth2.getIssuer())) {
                return "the authorizationCode grant with declared endpoints needs an issuer: the"
                        + " authorization server the clientId belongs to";
            }
        }
        if (!clientId && (oauth2.getClientSecret() != null || oauth2.getPrivateKey() != null
                || oauth2.getClientAuthentication() != null)) {
            return "clientSecret, privateKey and clientAuthentication go with a declared clientId:"
                    + " ikanos auth login keeps the credentials of a client it registers in login";
        }
        String registration = oauth2.getRegistration();
        if (registration != null
                && !ConsumedOAuth2AuthenticationSpec.REGISTRATION_DYNAMIC.equals(registration)
                && !ConsumedOAuth2AuthenticationSpec.REGISTRATION_NONE.equals(registration)) {
            return "unknown registration '" + registration + "': use dynamic or none";
        }
        if (oauth2.getAuthorizationRequestParameters() != null) {
            for (String name : oauth2.getAuthorizationRequestParameters().keySet()) {
                if (RESERVED_AUTHORIZATION_PARAMETERS.contains(name)
                        || (mcp && "resource".equals(name))) {
                    return "authorizationRequestParameters cannot set '" + name
                            + "', which ikanos auth login sends itself";
                }
            }
        }
        return null;
    }

    /** What a {@code jwtBearer} credential (#1611) lacks or cannot take, or {@code null}. */
    private static String unsupportedIdentity(ClientSpec client,
            ConsumedOAuth2AuthenticationSpec oauth2) {
        if (!(client instanceof McpClientSpec)) {
            return "the jwtBearer grant is for consumes type mcp";
        }
        if (isBlank(oauth2.getIssuer())) {
            return "the jwtBearer grant needs an issuer: the MCP authorization server the identity"
                    + " provider issues the grant for";
        }
        ConsumedOAuth2AuthenticationSpec signIn = oauth2.signInSpec();
        if (signIn == null || isBlank(signIn.getIssuer()) || isBlank(signIn.getClientId())) {
            return "the jwtBearer grant needs an identityProvider with an issuer and a clientId:"
                    + " where ikanos auth login signs a user in";
        }
        if (signIn.getIssuer().equals(oauth2.getIssuer())) {
            return "the issuer of identityProvider is the MCP authorization server's: with one"
                    + " server for both, use the authorizationCode grant";
        }
        String problem = unsupported(client, signIn);
        // Its login is the credential's own
        return problem == null ? null : isBindsReference(oauth2.getLogin())
                ? "identityProvider: " + problem
                : "the jwtBearer grant needs a login: exactly one binds reference, such as"
                        + " {{secrets.CRM_LOGIN}}, where ikanos auth login keeps what it obtained";
    }

    /** The first field of the {@code authorizationCode} grant another grant declares. */
    private static String onlyForLogin(ConsumedOAuth2AuthenticationSpec oauth2) {
        String field = oauth2.getLogin() != null && !oauth2.exchangesIdentity() ? "login"
                : oauth2.getAuthorizationEndpoint() != null ? "authorizationEndpoint"
                : oauth2.getClientMetadataUrl() != null ? "clientMetadataUrl"
                : oauth2.getRegistration() != null ? "registration"
                : oauth2.getAuthorizationRequestParameters() != null
                        ? "authorizationRequestParameters" : null;
        return field == null ? null : field + " is only for the authorizationCode grant";
    }

    /**
     * What is wrong with {@code url} as the address of a Client ID Metadata Document, or
     * {@code null}: it is the client ID, so it must be an {@code https://} URL with a path, and
     * without a fragment, user information or dot segments.
     */
    public static String invalidClientMetadataUrl(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            return "clientMetadataUrl is not a URL";
        }
        String path = uri.getRawPath();
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || path == null
                || path.isEmpty() || uri.getRawFragment() != null
                || uri.getRawUserInfo() != null
                || List.of(path.split("/")).stream().anyMatch(s -> s.equals(".") || s.equals(".."))) {
            return "clientMetadataUrl must be an https:// URL with a path, without a fragment, user"
                    + " information or dot segments";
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
            addBindingErrors(client, oauth2, bindings, false, errors);
        }
        return errors;
    }

    /**
     * What keeps {@code ikanos auth login} from signing a user in for {@code client}: the load-time
     * checks of its {@code oauth2} credential, without the one of the {@code login} it obtains.
     *
     * @param client   a consumed adapter with {@code grant: authorizationCode} or {@code jwtBearer}
     * @param bindings the bindings that have a value
     * @return one message per problem, never a value
     */
    public static List<String> findSignInErrors(ClientSpec client, Map<String, Object> bindings) {
        List<String> errors = new ArrayList<>();
        AuthenticationSpec authentication = ConsumedAuthentication.authenticationOf(client);
        String unsupported = unsupported(client, authentication);
        if (unsupported != null) {
            errors.add(unsupported);
        } else {
            addBindingErrors(client, (ConsumedOAuth2AuthenticationSpec) authentication, bindings,
                    true, errors);
        }
        return errors;
    }

    private static void addBindingErrors(ClientSpec client,
            ConsumedOAuth2AuthenticationSpec oauth2, Map<String, Object> bindings,
            boolean signingIn, List<String> errors) {
        String where = client.getNamespace() + " authentication";
        ConsumedOAuth2AuthenticationSpec signIn = oauth2.signInSpec();
        String loginTemplate = signIn != null ? oauth2.getLogin() : null;
        ConsumedAuthentication.credentials(oauth2, where).forEach((field, template) -> {
            List<String> unbound = Resolver.emptyVariables(template, bindings);
            if (!unbound.isEmpty() && template.equals(loginTemplate)) {
                if (!signingIn) {
                    errors.add(OAuth2Login.missing(client.getNamespace(), signIn.getIssuer()));
                }
            } else if (!unbound.isEmpty()) {
                errors.add(field + " uses " + String.join(", ", unbound)
                        + ", which no binding gives a value: an oauth2 credential renders"
                        + " from bindings only");
            }
        });
        if (!signingIn && loginTemplate != null && resolvable(loginTemplate, bindings)) {
            String invalid = OAuth2Login.unusable(client.getNamespace(), signIn, bindings);
            if (invalid != null) {
                errors.add(invalid);
            }
        }
        if (oauth2.exchangesIdentity()) {
            addServerErrors(client, where + " identity provider", signIn, bindings, true, errors);
        }
        addServerErrors(client, where, oauth2, bindings, (oauth2.usesLogin()
                || oauth2.exchangesIdentity()) && oauth2.getTokenEndpoint() != null, errors);
    }

    /**
     * The problems of the key and the addresses of one authorization server.
     *
     * @param operatorIssuer whether no upstream has a say in what its issuer leads to, so it may
     *                       be on the loopback interface
     */
    private static void addServerErrors(ClientSpec client, String where,
            ConsumedOAuth2AuthenticationSpec oauth2, Map<String, Object> bindings,
            boolean operatorIssuer, List<String> errors) {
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
        Map<String, String> endpoints = new LinkedHashMap<>();
        endpoints.put("token", oauth2.getTokenEndpoint());
        endpoints.put("authorization", oauth2.getAuthorizationEndpoint());
        endpoints.forEach((name, endpoint) -> {
            if (endpoint != null && resolvable(endpoint, bindings)
                    && !SecureUris.isHttpsOrLoopback(
                            Resolver.resolveMustacheTemplate(endpoint, bindings))) {
                errors.add(where + " " + name + " endpoint must resolve to an https:// URI unless"
                        + " it targets localhost");
            }
        });
        String metadataUrl = oauth2.getClientMetadataUrl();
        if (metadataUrl != null && resolvable(metadataUrl, bindings)) {
            String invalid = invalidClientMetadataUrl(
                    Resolver.resolveMustacheTemplate(metadataUrl, bindings));
            if (invalid != null) {
                errors.add(where + " " + invalid);
            }
        }
        // An issuer declared with its endpoints is the operator's, like them
        boolean loopbackHttp = oauth2.allowsLoopbackHttpDiscovery() || operatorIssuer;
        String mcpEndpoint = client instanceof McpClientSpec mcp ? mcp.getEndpoint() : null;
        if (oauth2.allowsLoopbackHttpDiscovery() && mcpEndpoint != null
                && resolvable(mcpEndpoint, bindings)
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
            if (operatorIssuer && !SecureUris.isHttpsOrLoopback(resolved)) {
                errors.add(where + " issuer must resolve to an https:// URI unless it targets"
                        + " localhost");
            } else if (loopbackHttp && !SecureUris.isHttpsOrLoopback(resolved)) {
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

    /**
     * The adapters whose {@code login} has no value yet, with the command that gives it one.
     *
     * @param bindings the bindings that have a value
     */
    public static List<String> findMissingLogins(IkanosSpec spec, Map<String, Object> bindings) {
        List<String> missing = new ArrayList<>();
        forEachLogin(spec, (namespace, oauth2) -> {
            if (!Resolver.emptyVariables(oauth2.getLogin(), bindings).isEmpty()) {
                missing.add(OAuth2Login.missing(namespace, oauth2.signInSpec().getIssuer()));
            }
        });
        return missing;
    }

    /**
     * Warns, per adapter, that a refresh token the server rotates is lost when the process stops:
     * under durability {@code none} or {@code memory}, a restart then needs a new sign-in.
     *
     * @param durability the capability's durability, or {@code null} when none is declared
     */
    public static List<String> findLoginWarnings(IkanosSpec spec, Map<String, Object> bindings,
            DurabilitySpec durability) {
        String mode = durability == null ? DurabilitySpec.MODE_NONE : durability.effectiveMode();
        List<String> warnings = new ArrayList<>();
        if (DurabilitySpec.MODE_LOCAL.equals(mode)
                || DurabilitySpec.MODE_DISTRIBUTED.equals(mode)) {
            return warnings;
        }
        forEachLogin(spec, (namespace, oauth2) -> {
            if (OAuth2Login.parse(Resolver.resolveMustacheTemplate(oauth2.getLogin(), bindings))
                    .renews()) {
                warnings.add(rotationWarning(namespace, mode));
            }
        });
        return warnings;
    }

    /** What an adapter that signs a user in risks under the durability mode {@code mode}. */
    public static String rotationWarning(String namespace, String mode) {
        return "consumes '" + namespace + "': under durability mode '" + mode + "', a refresh"
                + " token the authorization server rotates is lost when the capability stops, and"
                + " a restart then needs a new ikanos auth login. Declare durability mode 'local'"
                + " or 'distributed' to keep it";
    }

    private static void forEachLogin(IkanosSpec spec,
            BiConsumer<String, ConsumedOAuth2AuthenticationSpec> action) {
        for (ClientSpec client : ConsumedAuthentication.consumedClients(spec)) {
            if (ConsumedAuthentication.authenticationOf(client)
                    instanceof ConsumedOAuth2AuthenticationSpec oauth2
                    && oauth2.signInSpec() != null
                    && oauth2.getLogin() != null) {
                action.accept(client.getNamespace(), oauth2);
            }
        }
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
