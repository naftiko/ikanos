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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.data.ChallengeResponse;
import org.restlet.data.ChallengeScheme;
import io.ikanos.engine.consumes.oauth2.CallerKey;
import io.ikanos.engine.consumes.oauth2.OAuth2TokenManager;
import org.restlet.ext.crypto.internal.HttpAwsSigV4Helper;
import io.ikanos.engine.util.Resolver;
import io.ikanos.engine.util.Secrets;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.ContractClientSpec;
import io.ikanos.spec.consumes.http.ApiKeyAuthenticationSpec;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.ikanos.spec.consumes.http.AwsSigV4AuthenticationSpec;
import io.ikanos.spec.consumes.http.BasicAuthenticationSpec;
import io.ikanos.spec.consumes.http.BearerAuthenticationSpec;
import io.ikanos.spec.consumes.http.ConsumedMtlsAuthenticationSpec;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.http.DigestAuthenticationSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;

/**
 * Applies a consumed-side {@link AuthenticationSpec} to an outbound Restlet {@link Request}.
 *
 * <p>Shared by every consumed adapter that speaks HTTP on the wire (the HTTP adapter, the MCP
 * Streamable HTTP adapter, and the GraphQL and Smithy adapters), so credential handling has one
 * implementation. Mustache templates in
 * credential fields are resolved against the call parameters plus the capability bindings.</p>
 */
public final class ConsumedAuthentication {

    /** The types {@link #apply} sends, written as the schema writes them. */
    static final Set<String> SUPPORTED_TYPES = Set.of("apikey", "awsSigV4", "basic", "bearer",
            "digest", "mtls", "oauth2");

    private ConsumedAuthentication() {
    }

    /**
     * Merge call parameters with capability bindings; bindings win, as before.
     *
     * @param parameters call parameters, may be {@code null}
     * @param bindings   capability bindings, may be {@code null}
     * @return a new map
     */
    public static Map<String, Object> withBindings(Map<String, Object> parameters,
            Map<String, Object> bindings) {
        Map<String, Object> extended = new HashMap<>();
        if (parameters != null) {
            extended.putAll(parameters);
        }
        if (bindings != null) {
            extended.putAll(bindings);
        }
        return extended;
    }

    /**
     * Apply {@code authenticationSpec} to {@code clientRequest}. When the spec is {@code null} and
     * a {@code serverRequest} carries a challenge response, that response is forwarded. Only
     * REST forward mode passes a {@code serverRequest}, and only when {@code Authorization} is a
     * trusted header (#1010); every other caller passes {@code null}.
     *
     * @param authenticationSpec the consumed-side credential, or {@code null}
     * @param serverRequest      the inbound request (forward mode), or {@code null}
     * @param clientRequest      the outbound request to decorate
     * @param targetRef          the outbound target, used for query-placed API keys
     * @param parameters         template parameters (already merged with bindings)
     */
    public static void apply(AuthenticationSpec authenticationSpec, Request serverRequest,
            Request clientRequest, String targetRef, Map<String, Object> parameters) {
        apply(authenticationSpec, null, serverRequest, clientRequest, targetRef, parameters);
    }

    /**
     * Same as {@link #apply(AuthenticationSpec, Request, Request, String, Map)}, with the token
     * manager of an adapter whose authentication is {@code oauth2} (#260).
     *
     * @param tokens the adapter's token manager, required with {@code oauth2}, else ignored
     * @throws io.ikanos.engine.consumes.oauth2.TokenUnavailableException when the adapter could
     *         not get an access token; the request is then not decorated
     */
    public static void apply(AuthenticationSpec authenticationSpec, OAuth2TokenManager tokens,
            Request serverRequest, Request clientRequest, String targetRef,
            Map<String, Object> parameters) {
        if (authenticationSpec == null) {
            if (serverRequest != null && serverRequest.getChallengeResponse() != null) {
                clientRequest.setChallengeResponse(serverRequest.getChallengeResponse());
            }
            return;
        }
        // The declared authentication owns Authorization, whatever its type: an apikey sent in
        // another header or in the query never goes out beside the Authorization of an input or
        // of a trusted caller header (#1001)
        clientRequest.setChallengeResponse(null);

        ChallengeResponse challengeResponse;
        String type = authenticationSpec.getType();
        if (!isSupported(type)) {
            // Never send the call without the credential the capability asked for (#842)
            throw new IllegalArgumentException(unsupported(type));
        }
        switch (type) {
            case "basic":
                BasicAuthenticationSpec basicAuth = (BasicAuthenticationSpec) authenticationSpec;
                challengeResponse = new ChallengeResponse(ChallengeScheme.HTTP_BASIC);
                challengeResponse.setIdentifier(
                        render(basicAuth.getUsername(), parameters, "basic username"));
                challengeResponse.setSecret(render(Secrets.password(basicAuth.getPassword()),
                        parameters, "basic password").toCharArray());
                clientRequest.setChallengeResponse(challengeResponse);
                break;

            case "digest":
                DigestAuthenticationSpec digestAuth = (DigestAuthenticationSpec) authenticationSpec;
                challengeResponse = new ChallengeResponse(ChallengeScheme.HTTP_DIGEST);
                challengeResponse.setIdentifier(
                        render(digestAuth.getUsername(), parameters, "digest username"));
                challengeResponse.setSecret(render(Secrets.password(digestAuth.getPassword()),
                        parameters, "digest password").toCharArray());
                clientRequest.setChallengeResponse(challengeResponse);
                break;

            case "bearer":
                BearerAuthenticationSpec bearerAuth = (BearerAuthenticationSpec) authenticationSpec;
                challengeResponse = new ChallengeResponse(ChallengeScheme.HTTP_OAUTH_BEARER);
                challengeResponse.setRawValue(
                        render(bearerAuth.getToken(), parameters, "bearer token"));
                clientRequest.setChallengeResponse(challengeResponse);
                break;

            case "apikey":
                ApiKeyAuthenticationSpec apiKeyAuth = (ApiKeyAuthenticationSpec) authenticationSpec;
                String key = render(apiKeyAuth.getKey(), parameters, "apikey key");
                String value = render(apiKeyAuth.getValue(), parameters, "apikey value");
                if (key == null || key.isBlank() || value == null || value.isBlank()) {
                    // A last guard: the capability already refuses to load without them (#964)
                    throw new IllegalArgumentException(
                            "An apikey credential needs a key and a value to be sent");
                }

                if (apiKeyAuth.isQueryPlacement()) {
                    // Encoded like every query parameter, so the API reads it unchanged (#841)
                    clientRequest.setResourceRef(
                            Resolver.appendQueryParameter(targetRef, key, value));
                } else {
                    // A header, also when placement is omitted, as the schema says (#840). A
                    // standard header (Authorization #698, Cookie, …) is set through the
                    // property Restlet writes it from, or it would be dropped (#1001). It
                    // replaces every client copy, whatever its case, such as one forwarded through
                    // trustedHeaders: the value may carry the caller's identity, read directly or
                    // through another parameter, and must be the only one sent (#998)
                    StandardRequestHeaders.set(clientRequest, key, value);
                }
                break;

            case "awsSigV4":
                clientRequest.setChallengeResponse(
                        awsSigV4((AwsSigV4AuthenticationSpec) authenticationSpec, parameters));
                break;

            case "mtls":
                // Presented during the TLS handshake by the adapter's client (MtlsMaterial): no
                // header to set (#379)
                break;

            case "oauth2":
                if (!(authenticationSpec instanceof ConsumedOAuth2AuthenticationSpec)
                        || tokens == null) {
                    // An exposed oauth2 spec, or an adapter without a token manager: the
                    // capability refuses both when it loads (#260)
                    throw new IllegalArgumentException(
                            "A consumed oauth2 credential needs the adapter's token manager");
                }
                challengeResponse = new ChallengeResponse(ChallengeScheme.HTTP_OAUTH_BEARER);
                challengeResponse.setRawValue(tokens.token(CallerKey.SERVICE));
                clientRequest.setChallengeResponse(challengeResponse);
                break;

            default:
                throw new IllegalArgumentException(unsupported(type));
        }
    }

    /**
     * The challenge response signing a request with AWS Signature Version 4 (#954). The signature
     * itself is computed by Restlet's {@code HttpAwsSigV4Helper} ({@link
     * ChallengeScheme#HTTP_AWS_SIGV4}, from {@code org.restlet.ext.crypto}) when the client
     * connector writes the
     * {@code Authorization} header, after every other header, from the final request.
     */
    static ChallengeResponse awsSigV4(AwsSigV4AuthenticationSpec sigV4,
            Map<String, Object> parameters) {
        String accessKeyId = render(sigV4.getAccessKeyId(), parameters, "awsSigV4 access key ID");
        String secret = render(Secrets.password(sigV4.getSecretAccessKey()), parameters,
                "awsSigV4 secret access key");
        String region = render(sigV4.getRegion(), parameters, "awsSigV4 region");
        if (isBlank(accessKeyId) || isBlank(secret) || isBlank(region)) {
            throw new IllegalArgumentException("awsSigV4 authentication needs an accessKeyId, a "
                    + "secretAccessKey and a region. The request is not sent.");
        }

        ChallengeResponse challengeResponse =
                new ChallengeResponse(ChallengeScheme.HTTP_AWS_SIGV4, accessKeyId, secret);
        challengeResponse.getParameters().add(HttpAwsSigV4Helper.PARAM_REGION, region);
        if (sigV4.getService() != null) {
            challengeResponse.getParameters().add(HttpAwsSigV4Helper.PARAM_SERVICE,
                    render(sigV4.getService(), parameters, "awsSigV4 service"));
        }
        if (sigV4.getSessionToken() != null) {
            challengeResponse.getParameters().add(HttpAwsSigV4Helper.PARAM_SESSION_TOKEN,
                    render(sigV4.getSessionToken(), parameters, "awsSigV4 session token"));
        }
        if (Boolean.TRUE.equals(sigV4.getUnsignedPayload())) {
            challengeResponse.getParameters().add(HttpAwsSigV4Helper.PARAM_UNSIGNED_PAYLOAD, "true");
        }
        return challengeResponse;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * Renders a credential template, refusing one that uses a variable with no value: unbound (a
     * typo such as {@code {{TOKN}}}) or bound to a blank value. Rendering alone would turn it into
     * an empty string, or keep the placeholder when there are no parameters, and send that as the
     * credential (#843). It also refuses one that names a whole bind namespace, such as
     * {@code {{tenant}}}, which would render every value the namespace holds (#1064). The error
     * names the variables, never a value.
     *
     * @param template the credential template, may be null
     * @param parameters template parameters, already merged with the bindings
     * @param credential how the error names the credential, such as "bearer token"
     * @return the rendered credential, or {@code null} if {@code template} is null
     * @throws IllegalArgumentException when a variable of the template has no value
     */
    public static String render(String template, Map<String, Object> parameters,
            String credential) {
        // Bindings come before call parameters: never send a whole namespace's values (#1064)
        List<String> namespaces = Resolver.namespaceVariables(template, parameters);
        if (!namespaces.isEmpty()) {
            throw new IllegalArgumentException("The " + credential + " "
                    + Resolver.describeNamespaceVariables(namespaces)
                    + ". The credential is not sent.");
        }
        // A caller claim the token does not carry is the caller's, not a configuration error (#998)
        Resolver.requireCallerValues(template, parameters);
        List<String> empty = Resolver.emptyVariables(template, parameters);
        if (!empty.isEmpty()) {
            throw new IllegalArgumentException("Missing or empty template parameters in the "
                    + credential + ": " + empty + ". The credential is not sent.");
        }
        return Secrets.resolve(template, parameters);
    }

    /**
     * The values {@link #apply} renders as credential templates, keyed by where they are, such as
     * {@code "<where> token"}.
     *
     * @param authentication the consumed-side credential, may be null
     * @param where the prefix of each key, such as {@code "crm authentication"}
     * @return the templates in declaration order; empty for no authentication
     */
    public static Map<String, String> credentials(AuthenticationSpec authentication,
            String where) {
        Map<String, String> credentials = new LinkedHashMap<>();
        if (authentication instanceof BasicAuthenticationSpec basic) {
            credentials.put(where + " username", basic.getUsername());
            credentials.put(where + " password", passwordOrNull(basic.getPassword()));
        } else if (authentication instanceof DigestAuthenticationSpec digest) {
            credentials.put(where + " username", digest.getUsername());
            credentials.put(where + " password", passwordOrNull(digest.getPassword()));
        } else if (authentication instanceof BearerAuthenticationSpec bearer) {
            credentials.put(where + " token", bearer.getToken());
        } else if (authentication instanceof ApiKeyAuthenticationSpec apiKey) {
            credentials.put(where + " key", apiKey.getKey());
            credentials.put(where + " value", apiKey.getValue());
        } else if (authentication instanceof AwsSigV4AuthenticationSpec sigV4) {
            credentials.put(where + " access key ID", sigV4.getAccessKeyId());
            credentials.put(where + " secret access key",
                    passwordOrNull(sigV4.getSecretAccessKey()));
            credentials.put(where + " region", sigV4.getRegion());
            if (sigV4.getService() != null) {
                credentials.put(where + " service", sigV4.getService());
            }
            if (sigV4.getSessionToken() != null) {
                credentials.put(where + " session token", sigV4.getSessionToken());
            }
        } else if (authentication instanceof ConsumedMtlsAuthenticationSpec mtls) {
            // Rendered once, from the bindings, when the adapter is built (MtlsMaterial)
            putIfSet(credentials, where + " client certificate", mtls.getClientCertificate());
            putIfSet(credentials, where + " client private key",
                    passwordOrNull(mtls.getClientPrivateKey()));
            putIfSet(credentials, where + " client private key passphrase",
                    passwordOrNull(mtls.getClientPrivateKeyPassphrase()));
            putIfSet(credentials, where + " server certificate authorities",
                    mtls.getServerCertificateAuthorities());
        } else if (authentication instanceof ConsumedOAuth2AuthenticationSpec oauth2) {
            putIfSet(credentials, where + " token endpoint", oauth2.getTokenEndpoint());
            putIfSet(credentials, where + " issuer", oauth2.getIssuer());
            putIfSet(credentials, where + " client ID", oauth2.getClientId());
            putIfSet(credentials, where + " client secret", oauth2.getClientSecret());
            putIfSet(credentials, where + " private key", oauth2.getPrivateKey());
            putIfSet(credentials, where + " key ID", oauth2.getKeyId());
            putIfSet(credentials, where + " assertion audience", oauth2.getAssertionAudience());
            putIfSet(credentials, where + " refresh token", oauth2.getRefreshToken());
            if (oauth2.getTokenRequestParameters() != null) {
                oauth2.getTokenRequestParameters().forEach((name, value) -> putIfSet(credentials,
                        where + " token request parameter '" + name + "'", value));
            }
        }
        return credentials;
    }

    /**
     * @param authentication the consumed-side credential, may be null
     * @param parameters template parameters, already merged with the bindings
     * @return {@code true} when every variable of the credential has one value, so
     *         {@link #apply} can send it; also {@code true} with no authentication
     */
    public static boolean canRender(AuthenticationSpec authentication,
            Map<String, Object> parameters) {
        return credentials(authentication, "").values().stream()
                .allMatch(template -> Resolver.emptyVariables(template, parameters).isEmpty()
                        && Resolver.namespaceVariables(template, parameters).isEmpty());
    }

    private static void putIfSet(Map<String, String> credentials, String where, String template) {
        if (template != null) {
            credentials.put(where, template);
        }
    }

    private static String passwordOrNull(char[] password) {
        return password == null ? null : new String(password);
    }

    /**
     * The context of the Restlet {@link org.restlet.Client} that sends the calls of a consumed
     * adapter. With {@code awsSigV4}, the client doesn't follow redirects: the signature covers
     * the host and path it was computed for, and the HTTP client would re-send the request to the
     * new location without signing it again, with the {@code X-Amz-*} headers, session token
     * included. The caller gets the 3xx instead (#954).
     *
     * @param authentication the adapter's authentication, may be null
     * @return a new context for the adapter's client
     */
    public static Context clientContext(AuthenticationSpec authentication) {
        Context context = new Context();
        if (authentication instanceof AwsSigV4AuthenticationSpec) {
            context.getParameters().set("followRedirects", "false");
        }
        return context;
    }

    /**
     * Lists the consumed adapters whose credential {@link #apply} can never send: a type it doesn't
     * handle, such as {@code oauth2} or a type written with another case (#842), an
     * {@code apikey} without a {@code key} or a {@code value} (#964), or an {@code awsSigV4}
     * without an {@code accessKeyId}, a {@code secretAccessKey} or a {@code region} (#954). The schema refuses both, but
     * the engine loads a capability without checking the schema, and code can build a spec. The
     * capability refuses to load with one, rather than failing every call to that upstream.
     *
     * @param spec the capability spec, may be null
     * @return one message per such adapter, naming its namespace and what is wrong, never a value
     */
    public static List<String> findUnsupported(IkanosSpec spec) {
        List<String> errors = new ArrayList<>();
        for (ClientSpec client : consumedClients(spec)) {
            AuthenticationSpec authentication = authenticationOf(client);
            if (authentication == null) {
                continue;
            }
            if (!isSupported(authentication.getType())) {
                errors.add("consumes '" + client.getNamespace() + "': "
                        + unsupported(authentication.getType()));
            } else if ("oauth2".equals(authentication.getType())) {
                String unsupported = ConsumedOAuth2Checks.unsupported(client, authentication);
                if (unsupported != null) {
                    errors.add("consumes '" + client.getNamespace() + "': " + unsupported);
                }
            } else if ("mtls".equals(authentication.getType())) {
                String unsupported = unsupportedMtls(client, authentication);
                if (unsupported != null) {
                    errors.add("consumes '" + client.getNamespace() + "': " + unsupported);
                }
            } else if (authentication instanceof ApiKeyAuthenticationSpec apiKey) {
                String missing = missing(apiKey);
                if (missing != null) {
                    errors.add("consumes '" + client.getNamespace()
                            + "': an apikey credential needs a key and a value, and this one has "
                            + missing);
                }
            } else if (authentication instanceof AwsSigV4AuthenticationSpec sigV4) {
                String missing = missing(sigV4);
                if (missing != null) {
                    errors.add("consumes '" + client.getNamespace()
                            + "': an awsSigV4 credential needs an accessKeyId, a secretAccessKey"
                            + " and a region, and this one has " + missing);
                }
            }
        }
        return errors;
    }

    /**
     * @param client a consumed adapter
     * @return its adapter-level authentication: of an HTTP, MCP, gRPC, GraphQL or Smithy
     *         adapter; {@code null} for none or for another type
     */
    static AuthenticationSpec authenticationOf(ClientSpec client) {
        return client instanceof HttpClientSpec http ? http.getAuthentication()
                : client instanceof McpClientSpec mcp ? mcp.getAuthentication()
                : client instanceof ContractClientSpec contract ? contract.getAuthentication()
                : null;
    }

    /**
     * @param spec the capability spec, may be null
     * @return the consumed adapters of a standalone {@code consumes} document and of its
     *         capability, in that order
     */
    static List<ClientSpec> consumedClients(IkanosSpec spec) {
        List<ClientSpec> clients = new ArrayList<>();
        if (spec == null) {
            return clients;
        }
        if (spec.getConsumes() != null) {
            clients.addAll(spec.getConsumes());
        }
        if (spec.getCapability() != null && spec.getCapability().getConsumes() != null) {
            clients.addAll(spec.getCapability().getConsumes());
        }
        return clients;
    }

    /**
     * Why an {@code mtls} credential can't be presented, or {@code null} when it can: it is
     * presented by a consumed HTTP adapter's client only, and needs a certificate and a key (#379).
     */
    private static String unsupportedMtls(ClientSpec client, AuthenticationSpec authentication) {
        if (!(client instanceof HttpClientSpec)
                || !(authentication instanceof ConsumedMtlsAuthenticationSpec mtls)) {
            return "mtls authentication is only supported on a consumed http adapter, not on "
                    + "type '" + client.getType() + "'";
        }
        char[] key = mtls.getClientPrivateKey();
        String lacks = lacking(mtls.getClientCertificate(), "clientCertificate");
        String keyLacks = lacking(key == null ? null : new String(key), "clientPrivateKey");
        if (key != null) {
            java.util.Arrays.fill(key, '\0');
        }
        if (lacks == null && keyLacks == null) {
            return null;
        }
        return "an mtls credential needs a clientCertificate and a clientPrivateKey, and this one has "
                + (lacks != null && keyLacks != null ? lacks + " and " + keyLacks
                        : lacks != null ? lacks : keyLacks);
    }

    /**
     * What an apikey lacks to be sent, such as "no value" or "an empty key", or null when it has
     * both. A blank key or value would send an empty header, or a header with no name.
     */
    private static String missing(ApiKeyAuthenticationSpec apiKey) {
        String key = lacking(apiKey.getKey(), "key");
        String value = lacking(apiKey.getValue(), "value");
        if (key != null && value != null) {
            return key + " and " + value;
        }
        return key != null ? key : value;
    }

    /**
     * What an awsSigV4 credential lacks to sign a request, such as "no region" or "an empty
     * accessKeyId and no secretAccessKey", or null when it has all three. The signer can't sign
     * without them, so the capability refuses to load rather than fail every call (#957 review).
     */
    private static String missing(AwsSigV4AuthenticationSpec sigV4) {
        char[] secret = sigV4.getSecretAccessKey();
        List<String> lacks = new ArrayList<>();
        for (String lack : new String[] {lacking(sigV4.getAccessKeyId(), "accessKeyId"),
                lacking(secret == null ? null : new String(secret), "secretAccessKey"),
                lacking(sigV4.getRegion(), "region")}) {
            if (lack != null) {
                lacks.add(lack);
            }
        }
        if (lacks.isEmpty()) {
            return null;
        }
        String last = lacks.remove(lacks.size() - 1);
        return lacks.isEmpty() ? last : String.join(", ", lacks) + " and " + last;
    }

    /** "no key" when absent, "an empty key" when blank, or null when it has text. */
    private static String lacking(String text, String what) {
        if (text == null) {
            return "no " + what;
        }
        return text.isBlank() ? "an empty " + what : null;
    }

    /** {@code null} too: a spec built in code may have no type. */
    private static boolean isSupported(String type) {
        return type != null && SUPPORTED_TYPES.contains(type);
    }

    private static String unsupported(String type) {
        return "Unsupported consumed authentication type '" + type
                + "': the engine can send apikey, awsSigV4, basic, bearer, digest, mtls or"
                + " oauth2 credentials";
    }
}
