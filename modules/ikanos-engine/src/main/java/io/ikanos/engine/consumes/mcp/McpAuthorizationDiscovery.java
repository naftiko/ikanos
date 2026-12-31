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
package io.ikanos.engine.consumes.mcp;

import java.io.IOException;
import java.io.Reader;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Preference;
import org.restlet.data.Status;
import org.restlet.representation.Representation;
import io.ikanos.engine.consumes.http.IkanosHttpClientHelper;
import io.ikanos.engine.consumes.oauth2.AuthorizationServer;
import io.ikanos.engine.consumes.oauth2.BearerChallenge;
import io.ikanos.engine.consumes.oauth2.SignInTarget;
import io.ikanos.engine.consumes.oauth2.TokenEndpointDiscovery;
import io.ikanos.engine.util.BoundedReader;
import io.ikanos.engine.util.SecureUris;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * Finds the authorization server of an upstream MCP server, as the MCP authorization
 * specification (2026-07-28) asks of a client (#1220):
 *
 * <ol>
 * <li>send one request without a token; on {@code 401}, read {@code resource_metadata} and
 * {@code scope} from the {@code Bearer} challenge;</li>
 * <li>fetch the Protected Resource Metadata (RFC 9728) there, otherwise at the well-known URI
 * with the endpoint's path, then at the root;</li>
 * <li>require its {@code resource} to be this server, and take the authorization server whose
 * issuer the adapter declares ({@code issuer}), which it must list;</li>
 * <li>fetch that server's metadata (RFC 8414, then OpenID Connect discovery, path-aware) and
 * require its {@code issuer} to match exactly;</li>
 * <li>take its {@code token_endpoint}.</li>
 * </ol>
 *
 * <p>Every URL fetched, and the token endpoint, must be {@code https://}: they come from the
 * upstream, which must not be able to point the token request at a listener on the loopback
 * interface of the pod. An authorization server on a loopback address (a gateway, a sidecar) is
 * declared with {@code tokenEndpoint}, which is not discovered. Together with the declared
 * {@code issuer} and the {@code resource} and {@code issuer} checks, this keeps a server, or anyone
 * in between, from steering the client's credentials to another authorization server: they are
 * only ever sent to the one the operator named.</p>
 *
 * <p>With {@code allowLoopbackHttpDiscovery: true} (#1337, for local test harnesses), a URL may
 * also be {@code http://} when its host is on the loopback interface. The adapter only takes the
 * flag when its own endpoint is loopback, so an upstream reached over the network never gets to
 * point the token request at a loopback listener: what it could steer to is the machine it
 * already runs on. An {@code http://} URL to any other host is refused all the same.</p>
 */
final class McpAuthorizationDiscovery implements TokenEndpointDiscovery {

    /** Longest metadata document read. */
    static final int MAX_METADATA_CHARS = 256 * 1024;

    private final Restlet client;
    private final String endpoint;
    private final String declaredIssuer;
    private final boolean allowLoopbackHttp;

    /**
     * @param client   the adapter's client
     * @param endpoint the resolved MCP endpoint: the URL the metadata must describe (RFC 9728
     *                 §3.3), whatever {@code resource} the token requests carry
     * @param issuer   the issuer of the authorization server the adapter's credentials belong to,
     *                 as declared and resolved; discovery takes that entry of the server's
     *                 {@code authorization_servers}, and no other (MCP authorization, "Authorization
     *                 Server Binding")
     */
    McpAuthorizationDiscovery(Restlet client, String endpoint, String issuer) {
        this(client, endpoint, issuer, false);
    }

    /**
     * @param allowLoopbackHttp whether {@code http://} URLs on the loopback interface are
     *                          followed too ({@code allowLoopbackHttpDiscovery}); ignored, and
     *                          only {@code https://} followed, unless {@code endpoint} is itself
     *                          loopback
     */
    McpAuthorizationDiscovery(Restlet client, String endpoint, String issuer,
            boolean allowLoopbackHttp) {
        this.client = client;
        this.endpoint = endpoint;
        this.declaredIssuer = issuer;
        // Checked again here, whatever the caller checked: the flag never applies to an upstream
        // reached over the network
        this.allowLoopbackHttp = allowLoopbackHttp && SecureUris.isLoopback(endpoint);
    }

    @Override
    public Discovered discover() {
        return discover(Map.of());
    }

    @Override
    public Discovered discover(Map<String, String> challenge) {
        SignInTarget target = target(false, challenge.isEmpty() ? probe() : challenge);
        AuthorizationServer server = target.server();
        // The endpoint's canonical URI is what the adapter sends already
        String resource = McpClientAdapter.canonicalResource(target.resource())
                .equals(McpClientAdapter.canonicalResource(endpoint)) ? null : target.resource();
        return new Discovered(server.issuer(), server.tokenEndpoint(), target.scopes(),
                server.authMethods(), server.signingAlgorithms(), resource, target.resource());
    }

    /**
     * The identity provider {@code issuer} (#1611), from its own metadata: the operator names it,
     * so nothing an MCP server says is read. {@code http://} is followed only when the issuer is
     * itself on the loopback interface.
     *
     * @param signIn whether a user is to sign in there, which needs an authorization endpoint
     */
    static AuthorizationServer identityProvider(Restlet client, String issuer, boolean signIn) {
        McpAuthorizationDiscovery discovery =
                new McpAuthorizationDiscovery(client, issuer, issuer, true);
        return discovery.server(issuer, discovery.authorizationServerMetadata(issuer), signIn);
    }

    /**
     * Where a user signs in (#1336): the same checks, also of the authorization endpoint. When the
     * adapter declares no {@code issuer}, the one authorization server the metadata lists: the
     * user sees where they sign in, and the login is then bound to it.
     */
    SignInTarget signInTarget() {
        return target(true, probe());
    }

    private SignInTarget target(boolean signIn, Map<String, String> challenge) {
        JsonNode resourceMetadata = protectedResourceMetadata(challenge.get("resource_metadata"));
        if (signIn && resourceMetadata.path("resource").asString().contains("#")) {
            throw new DiscoveryException("the protected resource metadata of " + endpoint
                    + " names a resource with a fragment, which no token can be asked for"
                    + " (RFC 8707)");
        }
        String issuer = authorizationServer(resourceMetadata, signIn);
        AuthorizationServer server =
                server(issuer, authorizationServerMetadata(issuer), signIn);

        List<String> scopes = BearerChallenge.scopes(challenge.get("scope"));
        if (scopes.isEmpty()) {
            scopes = BearerChallenge.scopes(
                    String.join(" ", strings(resourceMetadata.get("scopes_supported"))));
        }
        return new SignInTarget(server, resourceMetadata.path("resource").asString(), scopes);
    }

    /** What the metadata of {@code issuer} says, its endpoints checked. */
    private AuthorizationServer server(String issuer, JsonNode serverMetadata, boolean signIn) {
        String tokenEndpoint = serverMetadata.path("token_endpoint").asString(null);
        if (tokenEndpoint == null || tokenEndpoint.isBlank()) {
            throw new DiscoveryException("the metadata of authorization server " + issuer
                    + " has no token_endpoint");
        }
        requireSecure(tokenEndpoint, "the token endpoint of authorization server " + issuer);
        String authorizationEndpoint = null;
        String registrationEndpoint = null;
        if (signIn) {
            authorizationEndpoint = optional(serverMetadata, "authorization_endpoint", issuer);
            registrationEndpoint = optional(serverMetadata, "registration_endpoint", issuer);
            if (authorizationEndpoint == null) {
                throw new DiscoveryException("the metadata of authorization server " + issuer
                        + " has no authorization_endpoint: no user can sign in there");
            }
        }
        return new AuthorizationServer(issuer, authorizationEndpoint,
                tokenEndpoint, registrationEndpoint,
                strings(serverMetadata.get("scopes_supported")),
                strings(serverMetadata.get("token_endpoint_auth_methods_supported")),
                strings(serverMetadata.get("token_endpoint_auth_signing_alg_values_supported")),
                strings(serverMetadata.get("code_challenge_methods_supported")),
                serverMetadata.path("client_id_metadata_document_supported").asBoolean(false),
                serverMetadata.path("authorization_response_iss_parameter_supported")
                        .asBoolean(false), true);
    }

    private String optional(JsonNode serverMetadata, String name, String issuer) {
        String url = serverMetadata.path(name).asString(null);
        if (url == null || url.isBlank()) {
            return null;
        }
        requireSecure(url, "the " + name + " of authorization server " + issuer);
        return url;
    }

    /** The server's {@code Bearer} challenge to a request without a token; empty for none. */
    Map<String, String> probe() {
        // The first request an MCP client sends, with no token: a POST, as a GET may be refused
        // (405) before the server reaches authorization
        Request request = new Request(Method.POST, endpoint);
        request.setEntity("{\"jsonrpc\":\"2.0\",\"id\":0,\"method\":\"ping\"}",
                MediaType.APPLICATION_JSON);
        request.getClientInfo().getAcceptedMediaTypes()
                .add(new Preference<>(MediaType.APPLICATION_JSON));
        request.getClientInfo().getAcceptedMediaTypes()
                .add(new Preference<>(MediaType.valueOf("text/event-stream")));
        // A redirect could lead the metadata requests off the checked https URL
        request.getAttributes().put(IkanosHttpClientHelper.NO_REDIRECTS, Boolean.TRUE);
        Response response = client.handle(request);
        try {
            return Status.CLIENT_ERROR_UNAUTHORIZED.equals(response.getStatus())
                    ? BearerChallenge.parameters(response) : Map.of();
        } finally {
            if (response.getEntity() != null) {
                response.getEntity().release();
            }
        }
    }

    private JsonNode protectedResourceMetadata(String challenged) {
        List<String> candidates = new ArrayList<>();
        if (challenged != null && !challenged.isBlank()) {
            candidates.add(challenged);
        } else {
            candidates.addAll(wellKnown(endpoint, "oauth-protected-resource", false));
        }
        Found found = firstFound(candidates, "protected resource metadata of " + endpoint);
        JsonNode metadata = found.document();
        String declared = metadata.path("resource").asString(null);
        // Metadata at the root well-known URI describes the origin, as RFC 9728 §3.3 derives
        // that URI from it; an endpoint under the origin is then part of that resource
        boolean origin = declared != null && (challenged == null || challenged.isBlank())
                && found.url().equals(origin(endpoint) + "/.well-known/oauth-protected-resource")
                && McpClientAdapter.canonicalResource(declared)
                        .equals(McpClientAdapter.canonicalResource(origin(endpoint)));
        if (declared == null || !(origin || McpClientAdapter.canonicalResource(declared)
                .equals(McpClientAdapter.canonicalResource(endpoint)))) {
            throw new DiscoveryException("the protected resource metadata of " + endpoint
                    + " names another resource than " + endpoint);
        }
        return metadata;
    }

    private String authorizationServer(JsonNode resourceMetadata, boolean signIn) {
        List<String> servers = strings(resourceMetadata.get("authorization_servers"));
        if (signIn && (declaredIssuer == null || declaredIssuer.isBlank())) {
            if (servers.size() == 1) {
                return servers.getFirst();
            }
            throw new DiscoveryException("the protected resource metadata of " + endpoint
                    + (servers.isEmpty() ? " lists no authorization server"
                            : " lists several authorization servers (" + String.join(", ", servers)
                                    + "): name the one to sign in at in issuer"));
        }
        if (declaredIssuer == null || declaredIssuer.isBlank()) {
            throw new DiscoveryException("the adapter declares no issuer: name the authorization"
                    + " server its credentials belong to");
        }
        if (!servers.contains(declaredIssuer)) {
            throw new DiscoveryException("the protected resource metadata of " + endpoint
                    + " does not list authorization server " + declaredIssuer
                    + (servers.isEmpty() ? ": it lists none"
                            : ": it lists " + servers.size() + " other"
                                    + (servers.size() == 1 ? "" : "s")));
        }
        return declaredIssuer;
    }

    private JsonNode authorizationServerMetadata(String issuer) {
        List<String> candidates = new ArrayList<>();
        candidates.addAll(wellKnown(issuer, "oauth-authorization-server", false));
        candidates.addAll(wellKnown(issuer, "openid-configuration", true));
        // Only the path-inserted and path-appended forms of this issuer: never the root's
        JsonNode metadata = firstFound(dedupe(candidates),
                "metadata of authorization server " + issuer).document();
        if (!issuer.equals(metadata.path("issuer").asString(null))) {
            throw new DiscoveryException("the metadata of authorization server " + issuer
                    + " declares another issuer");
        }
        return metadata;
    }

    /**
     * The well-known URIs of {@code suffix} for {@code url}: with the path inserted after the
     * well-known segment (RFC 8414 §3.1, RFC 9728 §3.1), then, for a protected resource, at the
     * root, and, for OpenID Connect, with the segment appended to the path.
     */
    static List<String> wellKnown(String url, String suffix, boolean alsoAppended) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new DiscoveryException(url + " is not a URI");
        }
        if (uri.getScheme() == null || uri.getRawAuthority() == null) {
            throw new DiscoveryException(url + " is not an absolute URI");
        }
        String origin = origin(url);
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        List<String> urls = new ArrayList<>();
        urls.add(origin + "/.well-known/" + suffix + path);
        if (alsoAppended) {
            urls.add(origin + path + "/.well-known/" + suffix);
        } else if (suffix.equals("oauth-protected-resource") && !path.isEmpty()) {
            urls.add(origin + "/.well-known/" + suffix);
        }
        return urls;
    }

    /** The scheme and authority of an absolute URI. */
    static String origin(String url) {
        URI uri = URI.create(url);
        return uri.getScheme() + "://" + uri.getRawAuthority();
    }

    private static List<String> dedupe(List<String> urls) {
        List<String> unique = new ArrayList<>();
        for (String url : urls) {
            if (!unique.contains(url)) {
                unique.add(url);
            }
        }
        return unique;
    }

    private record Found(String url, JsonNode document) {
    }

    /** The first candidate that answers a JSON object; fails naming every URL tried. */
    private Found firstFound(List<String> candidates, String what) {
        for (String url : candidates) {
            requireSecure(url, "the URL of the " + what);
            JsonNode found = fetch(url);
            if (found != null) {
                return new Found(url, found);
            }
        }
        throw new DiscoveryException("no " + what + " at " + String.join(" or ", candidates));
    }

    private void requireSecure(String url, String what) {
        if (allowLoopbackHttp) {
            if (!SecureUris.isHttpsOrLoopback(url)) {
                throw new DiscoveryException(what + " must be https://, or http:// on the"
                        + " loopback interface with allowLoopbackHttpDiscovery, as the upstream"
                        + " chose it: " + url);
            }
        } else if (!SecureUris.isHttps(url)) {
            throw new DiscoveryException(what + " must be https://, as the upstream chose it: "
                    + url + ". An authorization server on a loopback address is declared with"
                    + " tokenEndpoint");
        }
    }

    /** The JSON object at {@code url}, or {@code null} when it answers anything else. */
    private JsonNode fetch(String url) {
        Request request = new Request(Method.GET, url);
        request.getClientInfo().getAcceptedMediaTypes()
                .add(new Preference<>(MediaType.APPLICATION_JSON));
        request.getAttributes().put(IkanosHttpClientHelper.NO_REDIRECTS, Boolean.TRUE);
        Response response = client.handle(request);
        Representation entity = response.getEntity();
        try {
            if (!Status.SUCCESS_OK.equals(response.getStatus()) || entity == null) {
                return null;
            }
            Reader reader = entity.getReader();
            if (reader == null) {
                return null;
            }
            JsonNode node = IkanosMappers.json()
                    .readTree(BoundedReader.readAll(reader, MAX_METADATA_CHARS));
            return node != null && node.isObject() ? node : null;
        } catch (IOException | JacksonException e) {
            return null;
        } finally {
            if (entity != null) {
                entity.release();
            }
        }
    }

    private static List<String> strings(JsonNode array) {
        List<String> values = new ArrayList<>();
        if (array != null && array.isArray()) {
            for (JsonNode item : array) {
                if (item.isString() && !item.asString().isBlank()) {
                    values.add(item.asString());
                }
            }
        }
        return values;
    }
}
