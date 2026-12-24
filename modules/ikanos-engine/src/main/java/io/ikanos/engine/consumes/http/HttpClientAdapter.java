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

import java.util.Base64;
import org.restlet.Client;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Reference;
import org.restlet.engine.header.ContentType;
import org.restlet.representation.ByteArrayRepresentation;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import io.ikanos.Capability;
import io.ikanos.engine.consumes.ClientAdapter;
import io.ikanos.engine.consumes.oauth2.OAuth2TokenManager;
import io.ikanos.engine.consumes.tunnel.Tunnel;
import io.ikanos.engine.consumes.tunnel.TunnelClientTransport;
import io.ikanos.engine.consumes.tunnel.TunnelRouteTable;
import io.ikanos.engine.observability.MtlsCertificates;
import io.ikanos.validation.CallerRoot;
import io.ikanos.validation.InputDefaults;
import io.ikanos.engine.util.Resolver;
import io.ikanos.engine.util.TextDecoding;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.consumes.http.HttpClientOperationSpec;
import io.ikanos.spec.consumes.http.HttpClientResourceSpec;
import io.ikanos.spec.consumes.http.ConsumedMtlsAuthenticationSpec;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import static org.restlet.data.Protocol.HTTP;
import static org.restlet.data.Protocol.HTTPS;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import io.ikanos.validation.RequestHeaders;

import io.ikanos.validation.ConsumedHeaderValidator;
/**
 * HTTP Client Adapter implementation
 */
public class HttpClientAdapter extends ClientAdapter {

    private static final ObjectMapper JSON = IkanosMappers.json();

    /**
     * A {@code baseUri} made of one binding placeholder and a literal path, such as
     * {@code {{GITLAB_URL}}/api/v4} (#1422). The placeholder is the server root, scheme included,
     * as self-hosted APIs usually expose it.
     */
    private static final Pattern ROOT_VARIABLE_AND_PATH =
            Pattern.compile("(\\{\\{[A-Za-z0-9_.-]+\\}\\})(/[^{]*)");

    /**
     * Fully-qualified class name of the {@link IkanosHttpClientHelper} that Restlet instantiates
     * reflectively for every adapter that does not route through a tunnel (#925).
     */
    public static final String HTTP_CLIENT_HELPER_CLASS_NAME =
            "io.ikanos.engine.consumes.http.IkanosHttpClientHelper";

    /**
     * The Restlet client context attribute holding the {@code SslContextFactory} the connector
     * builds its TLS context from ({@code org.restlet.engine.ssl.SslUtils}).
     */
    static final String SSL_CONTEXT_FACTORY = "sslContextFactory";

    private final Client httpClient;

    /** {@code baseUri} after binding resolution; never resolved from call parameters. */
    private final String baseUri;

    /** The token manager of an {@code oauth2} adapter (#260), or {@code null}. */
    private final OAuth2TokenManager tokens;

    /** The client certificate of an {@code mtls} adapter (#379), or {@code null}. */
    private final MtlsMaterial mtls;
    public HttpClientAdapter(Capability capability, HttpClientSpec spec) {
        this(capability, spec, Map.of());
    }

    /**
     * Tunnel-aware constructor used by {@link Capability} bootstrap.
     *
     * <p>When {@code spec.getTunnel()} is non-null AND {@code tunnels} contains an entry for
     * the tunnel's type, a {@link TunnelClientTransport} is set on the client's context, so
     * Restlet's Netty connector routes the {@code baseUri} host through the tunnel. Other hosts
     * go over TCP, as with the 2-arg constructor.
     *
     * @param capability the owning capability
     * @param spec the consumed-HTTP spec
     * @param tunnels {@code tunnel.type → Tunnel} map of started tunnel instances; an empty
     *     map disables tunnel routing
     */
    public HttpClientAdapter(
            Capability capability, HttpClientSpec spec, Map<String, Tunnel> tunnels) {
        super(capability, spec);
        this.baseUri = resolveBaseUri(spec.getNamespace(), spec.getBaseUri(),
                capability != null ? capability.getBindings() : null);
        checkCharsets(spec);
        Tunnel tunnel = selectTunnel(spec, tunnels);
        IkanosHttpClientHelper.ensureRegistered();
        Context restletContext = ConsumedAuthentication.clientContext(spec.getAuthentication());
        // Read and checked now, so a bad certificate fails the capability before any call (#379)
        this.mtls = spec.getAuthentication() instanceof ConsumedMtlsAuthenticationSpec mtlsSpec
                ? loadMtls(spec.getNamespace(), mtlsSpec, this.baseUri,
                        capability != null ? capability.getBindings() : null)
                : null;
        if (this.mtls != null) {
            restletContext.getAttributes().put(SSL_CONTEXT_FACTORY, this.mtls.sslContextFactory());
        }
        if (tunnel != null) {
            TunnelRouteTable routes = new TunnelRouteTable();
            routes.register(extractHost(this.baseUri), tunnel);
            TunnelClientTransport.install(restletContext, routes);
        }
        this.httpClient = new Client(restletContext, List.of(HTTP, HTTPS),
                HTTP_CLIENT_HELPER_CLASS_NAME);
        this.tokens = spec.getAuthentication() instanceof ConsumedOAuth2AuthenticationSpec oauth2
                ? new OAuth2TokenManager(spec.getNamespace(), oauth2,
                        capability != null ? capability.getBindings() : null, null, httpClient)
                : null;
    }

    /**
     * Refuses an operation {@code charset} this runtime does not know (#74), when the capability
     * loads rather than on the first call.
     */
    static void checkCharsets(HttpClientSpec spec) {
        for (HttpClientResourceSpec resource : spec.getResources().values()) {
            for (HttpClientOperationSpec op : resource.getOperations().values()) {
                try {
                    TextDecoding.charset(op.getCharset());
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("consumes '" + spec.getNamespace()
                            + "' operation '" + op.getName() + "': " + e.getMessage(), e);
                }
            }
        }
    }

    /**
     * Reads the client certificate of an {@code mtls} adapter. It is only presented over TLS, so
     * a {@code baseUri} that is not {@code https://} once resolved is refused.
     */
    static MtlsMaterial loadMtls(String namespace, ConsumedMtlsAuthenticationSpec spec,
            String baseUri, Map<String, Object> bindings) {
        if (baseUri == null || !baseUri.regionMatches(true, 0, "https://", 0, 8)) {
            throw new IllegalArgumentException("consumes '" + namespace + "': mtls "
                    + "authentication needs an https:// baseUri, since the client certificate "
                    + "is presented during the TLS handshake");
        }
        return MtlsMaterial.load(namespace, spec, bindings);
    }

    /**
     * Package-private for testing. Resolves the {@link Tunnel} instance that should serve
     * {@code spec}, or {@code null} when no tunnel is configured or available.
     */
    static Tunnel selectTunnel(HttpClientSpec spec, Map<String, Tunnel> tunnels) {
        if (spec == null || spec.getTunnel() == null || tunnels == null || tunnels.isEmpty()) {
            return null;
        }
        return tunnels.get(spec.getTunnel().getType());
    }

    /**
     * Package-private for testing. Extracts the host portion of {@link HttpClientSpec#getBaseUri()}
     * for use as the {@link TunnelRouteTable} key.
     */
    static String extractHost(HttpClientSpec spec) {
        return extractHost(spec.getBaseUri());
    }

    /**
     * Extracts the host of a resolved {@code baseUri} for use as the {@link TunnelRouteTable} key.
     */
    static String extractHost(String baseUri) {
        if (baseUri == null || baseUri.isBlank()) {
            throw new IllegalArgumentException(
                    "ConsumesHttp.baseUri is required when tunnel is configured");
        }
        try {
            URI uri = new URI(baseUri);
            String host = uri.getHost();
            if (host == null) {
                throw new IllegalArgumentException(
                        "ConsumesHttp.baseUri must include a host: " + baseUri);
            }
            return host;
        } catch (URISyntaxException ex) {
            throw new IllegalArgumentException(
                    "Invalid ConsumesHttp.baseUri: " + baseUri, ex);
        }
    }

    public HttpClientSpec getHttpClientSpec() {
        return (HttpClientSpec) getSpec();
    }

    /**
     * @return the {@code baseUri} with its binding placeholders resolved at load time
     */
    public String getBaseUri() {
        return baseUri;
    }

    /**
     * Resolve {@code baseUri} against the capability bindings, once, when the adapter is built
     * (see {@link #resolveUriFromBindings}). A trailing {@code /} is removed from a resolved value,
     * and from a placeholder followed by a literal path, before that path, since a resource path
     * is appended to it; the {@code ikanos-consumes-baseuri-no-trailing-slash}
     * lint rule only sees the placeholder, so it cannot catch a bound value ending in {@code /}.
     */
    static String resolveBaseUri(String namespace, String baseUri, Map<String, Object> bindings) {
        Matcher rootAndPath = baseUri == null ? null : ROOT_VARIABLE_AND_PATH.matcher(baseUri);
        if (rootAndPath != null && rootAndPath.matches()) {
            return resolveRootAndPath(namespace, rootAndPath.group(1), rootAndPath.group(2),
                    bindings);
        }
        String resolved = resolveUriFromBindings(namespace, "baseUri", baseUri, bindings);
        if (resolved == null || resolved.equals(baseUri)) {
            return resolved;
        }
        return withoutTrailingSlashes(resolved);
    }

    /**
     * Resolve the root placeholder alone, check it as a whole {@code baseUri}, drop its trailing
     * {@code /} so that {@code http://host/} and {@code /api} give {@code http://host/api}, then
     * append the literal path. A root with a query or a fragment is refused, since the path would
     * land inside it.
     */
    private static String resolveRootAndPath(String namespace, String root, String path,
            Map<String, Object> bindings) {
        String resolvedRoot = withoutTrailingSlashes(
                resolveUriFromBindings(namespace, "baseUri", root, bindings));
        URI parsed = URI.create(resolvedRoot);
        if (parsed.getRawQuery() != null || parsed.getRawFragment() != null) {
            throw new IllegalArgumentException("consumes '" + namespace + "' baseUri placeholder "
                    + root + " must resolve to a URI without a query or a fragment, since a path"
                    + " follows it");
        }
        return withoutTrailingSlashes(resolvedRoot + path);
    }

    private static String withoutTrailingSlashes(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }

    /**
     * Finds the HttpOperationSpec for a given operationId by searching through all resources and
     * their operations.
     * 
     * @param operationName The ID of the operation to find
     * @return The HttpOperationSpec if found, or null if not found
     */
    public HttpClientOperationSpec getOperationSpec(String operationName) {
        for (HttpClientResourceSpec res : getHttpClientSpec().getResources().values()) {
            for (HttpClientOperationSpec op : res.getOperations().values()) {
                if (op.getName().equals(operationName)) {
                    return op;
                }
            }
        }

        return null;
    }

    @Override
    public boolean declaresOperation(String operationName) {
        return getOperationSpec(operationName) != null;
    }

    /**
     * Build a Restlet request for one consumed operation: URI templating, client-, resource- and
     * operation-level input parameters, body, authentication and default headers.
     *
     * @return the prepared invocation, or {@code null} when the operation is not declared
     * @throws IllegalArgumentException when URI or body templates cannot be resolved
     */
    @Override
    public HttpInvocation prepare(String operationName, Map<String, Object> parameters) {
        HttpClientOperationSpec clientOp = getOperationSpec(operationName);
        if (clientOp == null) {
            return null;
        }
        // A null map acts as an empty one, so that declared values (a path default, a value a
        // later template uses) are kept for the URI and the body (#978)
        if (parameters == null) {
            parameters = new HashMap<>();
        }

        // The operator's environment values replace any caller value of the same name before the
        // URI is resolved, not after (GHSA-23xc-9c84-r6qv)
        Resolver.applyEnvironmentParameters(getHttpClientSpec().getInputParameters(), parameters);
        Resolver.applyEnvironmentParameters(clientOp.getParentResource().getInputParameters(),
                parameters);
        Resolver.applyEnvironmentParameters(clientOp.getInputParameters(), parameters);

        // An operation expanded from a consumed OpenAPI adapter (#1417) has typed inputs: their
        // defaults apply, and a required one without a value fails the call before it is sent.
        // After the environment values, which can fill one
        parameters = applyContractInputs(clientOp, parameters, operationName);

        List<InputParameterSpec> declared = declaredInputParameters(
                getHttpClientSpec().getInputParameters(),
                clientOp.getParentResource().getInputParameters(),
                clientOp.getInputParameters());

        Set<InputParameterSpec> replaced = replacedInputParameters(declared);
        // The caller root alone is no input: the URI is still checked (#998)
        boolean noCallParameters = Resolver.hasNoInputs(parameters);
        // The URI sees the call parameters and the in: path values only, so a query or header
        // parameter of the same name never changes the path (#978)
        Map<String, Object> uriParameters = new HashMap<>(parameters);
        Map<String, Object> pathValues = new HashMap<>();

        // The method is known before the parameters are resolved: a precondition of a write that
        // has no value fails the call (#1001)
        Request clientRequest = new Request();
        clientRequest.setMethod(Method.valueOf(clientOp.getMethod()));

        // Resolve every declared parameter once, in declaration order, before the URI is
        // rendered: a path variable needs no declaration and takes the call parameter of the same
        // name, but an in: path entry with a value sets it, and that value can use any earlier
        // parameter (#978). Query and header parameters are sent once the URI exists.
        List<Resolver.ResolvedInputParameter> resolved = Resolver.resolveInputParameterValues(
                clientRequest, declared, parameters, replaced, pathValues);
        uriParameters.putAll(pathValues);

        String clientResUri = getBaseUri()
                + clientOp.getParentResource().getPath();
        if (noCallParameters) {
            rejectMissing("URI", clientResUri, uriParameters);
        }

        // Resolve Mustache templates. Each substituted value is marked, then percent-encoded by
        // position, so a caller value stays one path segment or one query value
        // (GHSA-rvg4-2rxw-mc64).
        clientResUri = Resolver.resolveMustacheTemplate(clientResUri, uriParameters,
                PathSegmentEncoder::mark);

        clientResUri = PathSegmentEncoder.encodeMarkedValues(clientResUri);

        clientRequest.setResourceRef(new Reference(clientResUri));

        // Send the client-level, resource-level and operation-level header and query parameters
        // NOTE: setResourceRef must be called first so that query params
        // (in: query) are appended to the correct base URI, not to null.
        Resolver.applyInputParametersToRequest(clientRequest, resolved);

        List<?> multipartData = multipartData(clientOp.getBody());
        if (multipartData != null) {
            MultipartFormBody multipart = MultipartFormBody.build(multipartData, parameters);
            clientRequest.setEntity(
                    new ByteArrayRepresentation(multipart.bytes(), multipart.mediaType()));
        } else if (isBinaryBody(clientOp.getBody())) {
            clientRequest.setEntity(binaryEntity((Map<?, ?>) clientOp.getBody(), parameters,
                    operationName));
        } else if (clientOp.getBody() != null) {
            String resolvedBody;
            MediaType bodyMediaType = MediaType.APPLICATION_JSON;
            boolean renderedAsJson = true;

            Object bodySpec = clientOp.getBody();
            if (bodySpec instanceof String) {
                // Legacy: plain Mustache template string, sent as application/json, so caller
                // values are JSON-encoded and cannot change the document's structure.
                rejectUnresolved("body", (String) bodySpec, parameters);
                resolvedBody = Resolver.resolveJsonTemplate((String) bodySpec, parameters);
            } else {
                // Structured {type, data} RequestBody object
                @SuppressWarnings("unchecked")
                Map<String, Object> bodyMap = (Map<String, Object>) bodySpec;
                String bodyType = String.valueOf(bodyMap.getOrDefault("type", "json"));
                boolean jsonBody = "json".equalsIgnoreCase(bodyType);
                Object data = bodyMap.get("data");
                if ("formUrlEncoded".equalsIgnoreCase(bodyType) && data instanceof Map) {
                    renderedAsJson = false;
                    resolvedBody = FormUrlEncodedBody.encode((Map<?, ?>) data, parameters);
                } else if (data instanceof String) {
                    renderedAsJson = jsonBody;
                    // String data (text/xml/sparql, pre-encoded form, or a JSON template) is sent
                    // as-is after Mustache resolution, never JSON-quoted. A pre-encoded form only
                    // encodes the substituted values (see FormUrlEncodedBody#resolve), and a JSON
                    // template JSON-encodes them (see Resolver#resolveJsonTemplate).
                    rejectUnresolved("body", (String) data, parameters);
                    if ("formUrlEncoded".equalsIgnoreCase(bodyType)) {
                        resolvedBody = FormUrlEncodedBody.resolve((String) data, parameters);
                    } else if (jsonBody) {
                        resolvedBody = Resolver.resolveJsonTemplate((String) data, parameters);
                    } else {
                        resolvedBody = Resolver.resolveMustacheTemplate((String) data, parameters);
                    }
                } else {
                    // Structured data (a YAML object or array): build the JSON tree directly, so
                    // an absent placeholder member is left out and values keep their JSON type.
                    try {
                        resolvedBody = JSON.writeValueAsString(
                                Resolver.resolveJsonData(data, parameters));
                    } catch (JacksonException e) {
                        throw new IllegalArgumentException(
                                "Invalid structured body data for operation: "
                                        + getHttpClientSpec().getNamespace() + "."
                                        + operationName,
                                e);
                    }
                }
                if ("formUrlEncoded".equalsIgnoreCase(bodyType)) {
                    bodyMediaType = MediaType.APPLICATION_WWW_FORM;
                } else if ("xml".equalsIgnoreCase(bodyType)) {
                    bodyMediaType = MediaType.APPLICATION_XML;
                } else if ("sparql".equalsIgnoreCase(bodyType)) {
                    bodyMediaType = MediaType.valueOf("application/sparql-query");
                }
            }

            if (renderedAsJson) {
                requireValidJson(resolvedBody, operationName);
            }

            clientRequest.setEntity(resolvedBody, bodyMediaType);
        }

        // A Content-Type input was resolved before the body existed (#1001). A multipartForm or
        // formUrlEncoded body keeps the media type of the encoding the engine produced, so the
        // multipart boundary is never lost. An operation-level input that does not describe that
        // encoding is refused, at load when static (ConsumedHeaderValidator); one inherited from
        // the adapter or the resource still describes the bodies of other operations
        if (!encodesBody(clientOp.getBody())) {
            StandardRequestHeaders.applyContentType(clientRequest);
        } else {
            // Also kept when a later step, such as an apikey header, sets a Content-Type
            clientRequest.getAttributes().put(StandardRequestHeaders.ENCODED_BODY, Boolean.TRUE);
        }
        if (encodesBody(clientOp.getBody())
                && declaresContentType(clientOp.getInputParameters())
                && clientRequest.getAttributes().get(
                        StandardRequestHeaders.PENDING_CONTENT_TYPE) instanceof ContentType input
                && !describesEncodedBody(clientOp.getBody(), input.getMediaType())) {
            throw new IllegalArgumentException("The Content-Type input of operation '"
                    + operationName + "' does not describe its "
                    + ((Map<?, ?>) clientOp.getBody()).get("type") + " body");
        }

        // Set authentication. Header parameters, the adapter's included, were already set with
        // their resolved values above: setting them again from their raw value sent a template
        // as text and ignored wireName (#1070).
        setChallengeResponse(null, clientRequest, clientRequest.getResourceRef().toString(),
                parameters);
        return new HttpInvocation(this, clientOp, clientRequest);
    }

    /**
     * Applies the defaults of the typed inputs of an operation expanded from a consumed OpenAPI
     * adapter (#1417), and refuses a call that leaves a required one without a value.
     *
     * @return {@code parameters}, or a copy holding the defaults
     * @throws IllegalArgumentException naming the first required input without a value
     */
    static Map<String, Object> applyContractInputs(HttpClientOperationSpec clientOp,
            Map<String, Object> parameters, String operationName) {
        List<InputParameterSpec> inputs = clientOp.getContractInputs();
        if (inputs.isEmpty()) {
            return parameters;
        }
        Map<String, Object> applied = InputDefaults.apply(inputs, parameters);
        for (InputParameterSpec input : inputs) {
            Object value = applied != null ? applied.get(input.getName()) : null;
            boolean absent = value == null || value instanceof CallerRoot
                    || (value instanceof JsonNode node && (node.isNull() || node.isMissingNode()));
            if (absent && input.isRequired()) {
                throw new IllegalArgumentException("Missing required input '"
                        + input.getName() + "' for operation '" + operationName + "'");
            }
        }
        return applied;
    }

    /**
     * The adapter-, resource- and operation-level input parameters, in that order (#909).
     * Parameters are resolved in this order, so a template can use any earlier parameter.
     */
    @SafeVarargs
    static List<InputParameterSpec> declaredInputParameters(List<InputParameterSpec>... levels) {
        List<InputParameterSpec> declared = new ArrayList<>();
        for (List<InputParameterSpec> level : levels) {
            if (level != null) {
                declared.addAll(level);
            }
        }
        return declared;
    }

    /**
     * The parameters replaced by a later one with the same name and location, as in OpenAPI: a
     * narrower level replaces a broader one (#909). They are still resolved in their position, so
     * a template that uses them sees the same value as before, but they are not sent, so a query
     * parameter is sent once.
     */
    static Set<InputParameterSpec> replacedInputParameters(List<InputParameterSpec> declared) {
        Set<InputParameterSpec> replaced = Collections.newSetFromMap(new IdentityHashMap<>());
        Map<String, InputParameterSpec> last = new HashMap<>();
        for (InputParameterSpec spec : declared) {
            String in = spec.getIn() == null ? "body" : spec.getIn().toLowerCase();
            InputParameterSpec previous = last.put(in + ":" + spec.getName(), spec);
            if (previous != null) {
                replaced.add(previous);
            }
        }
        return replaced;
    }

    /**
     * Rejects a URI or body template that uses a variable the request cannot provide (#858).
     *
     * <p>Rendering only leaves a variable unresolved when there are no parameters at all; with any
     * parameter present, a missing one renders as an empty string. So the check only applies then,
     * and it inspects the template, not the rendered output: a caller value that itself contains
     * {@code {{...}}} is data and is sent as is. The message names the missing variables and does
     * not echo the template or any value.</p>
     */
    static void rejectUnresolved(String where, String template,
            Map<String, Object> parameters) {
        // The caller root alone is no input: the template is still checked (#998)
        if (!Resolver.hasNoInputs(parameters)) {
            return;
        }
        rejectMissing(where, template, parameters);
    }

    /**
     * Rejects a template that uses a variable absent from {@code parameters}. The URI is checked
     * this way when the call had no parameters at all, after the declared values are resolved:
     * a declared value can fill a path variable, and a constant header must not hide a missing
     * one (#858, #978).
     */
    static void rejectMissing(String where, String template, Map<String, Object> parameters) {
        List<String> missing = Resolver.missingVariables(template, parameters);
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException(
                    "Unresolved template parameters in " + where + ": " + missing);
        }
    }

    /**
     * @return {@code true} when {@code bodySpec} is a {@code multipartForm} or
     *         {@code formUrlEncoded} body, whose media type describes the encoding the engine
     *         produces (with the multipart boundary), so no {@code Content-Type} input can
     *         replace it
     */
    static boolean encodesBody(Object bodySpec) {
        return RequestHeaders.encodesBody(bodySpec);
    }

    /**
     * @return {@code true} when {@code mediaType} describes the encoding of the
     *         {@code multipartForm} ({@code multipart/*}) or {@code formUrlEncoded}
     *         ({@code application/x-www-form-urlencoded}) body {@code bodySpec}
     */
    static boolean describesEncodedBody(Object bodySpec, MediaType mediaType) {
        return mediaType != null && RequestHeaders.describesEncodedBody(bodySpec,
                mediaType.getMainType() + "/" + mediaType.getSubType());
    }

    /**
     * @return {@code true} when {@code parameters} declare a {@code Content-Type} header input
     */
    static boolean declaresContentType(List<InputParameterSpec> parameters) {
        if (parameters == null) {
            return false;
        }
        for (InputParameterSpec parameter : parameters) {
            String name = parameter.getWireName() != null && !parameter.getWireName().isBlank()
                    ? parameter.getWireName() : parameter.getName();
            if ("header".equalsIgnoreCase(parameter.getIn())
                    && "Content-Type".equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    /** @return {@code true} when {@code bodySpec} is a {@code type: binary} body */
    static boolean isBinaryBody(Object bodySpec) {
        return bodySpec instanceof Map<?, ?> bodyMap
                && "binary".equalsIgnoreCase(String.valueOf(bodyMap.get("type")));
    }

    /**
     * The entity of a {@code type: binary} body: the decoded bytes of its rendered base64
     * {@code data}, such as a file input's {@code {{report.data}}}, with its rendered
     * {@code contentType}, {@code application/octet-stream} by default. Neither message echoes a
     * value.
     *
     * @throws IllegalArgumentException when {@code data} is missing or does not render to
     *         base64, or {@code contentType} is not one media type
     */
    static ByteArrayRepresentation binaryEntity(Map<?, ?> bodySpec,
            Map<String, Object> parameters, String operationName) {
        byte[] bytes = binaryBytes(bodySpec, parameters, operationName);
        MediaType mediaType = MediaType.APPLICATION_OCTET_STREAM;
        Object contentType = bodySpec.get("contentType");
        if (contentType != null) {
            String type = Resolver.resolveMustacheTemplate(String.valueOf(contentType),
                    parameters);
            if (type != null && (type.indexOf('\r') >= 0 || type.indexOf('\n') >= 0)) {
                throw new IllegalArgumentException("Line break in the contentType of the binary"
                        + " body of operation '" + operationName + "'");
            }
            if (type != null && !type.isBlank()) {
                mediaType = MediaType.valueOf(type.trim());
            }
        }
        return new ByteArrayRepresentation(bytes, mediaType);
    }

    /**
     * The bytes of a {@code type: binary} body: its rendered base64 {@code data} decoded, shared
     * with the {@code write} and {@code append} of the file adapter (#74). The message never
     * echoes a value.
     *
     * @throws IllegalArgumentException when {@code data} is missing or does not render to base64
     */
    public static byte[] binaryBytes(Map<?, ?> bodySpec, Map<String, Object> parameters,
            String operationName) {
        if (!(bodySpec.get("data") instanceof String template)) {
            throw new IllegalArgumentException("The binary body of operation '" + operationName
                    + "' requires a base64 template in 'data'");
        }
        rejectUnresolved("body", template, parameters);
        String rendered = Resolver.resolveMustacheTemplate(template, parameters);
        byte[] bytes;
        try {
            // Strip whitespace so line-wrapped input decodes, as for a base64 multipart part
            bytes = Base64.getDecoder().decode(rendered == null ? ""
                    : rendered.replaceAll("\\s", ""));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("The binary body of operation '" + operationName
                    + "' is not valid base64", e);
        }
        return bytes;
    }

    /**
     * Returns the parts list of a {@code type: multipartForm} body, or {@code null} for any other
     * body. A {@code multipartForm} body whose {@code data} is not a list is rejected, rather than
     * sent as JSON.
     */
    static List<?> multipartData(Object bodySpec) {
        if (!(bodySpec instanceof Map<?, ?> bodyMap)
                || !"multipartForm".equalsIgnoreCase(String.valueOf(bodyMap.get("type")))) {
            return null;
        }
        Object data = bodyMap.get("data");
        if (!(data instanceof List<?> parts)) {
            throw new IllegalArgumentException(
                    "A multipartForm body requires a list of parts in 'data'");
        }
        return parts;
    }

    /**
     * Fail closed when a rendered JSON body is not a single valid JSON document, for example when
     * an unquoted placeholder received a value that breaks the syntax. A blank body (a template
     * that rendered to nothing) is left alone, as before. The body itself is not echoed, since it
     * may carry caller data or credentials.
     *
     * <p>A body where two members of the same object have the same key is rejected too: a
     * placeholder in a member name ({@code "{{field}}":"{{value}}"}) could otherwise repeat a
     * member the template already sets, and most upstreams keep the last one
     * (GHSA-6359-rp48-m9j6).</p>
     */
    private void requireValidJson(String body, String operationName) {
        if (body.isBlank()) {
            return;
        }
        String operation = getHttpClientSpec().getNamespace() + "." + operationName;
        if (!parsesAsJson(body, false)) {
            throw new IllegalArgumentException("Rendered JSON body is not valid JSON for operation: "
                    + operation
                    + ". Check that string placeholders are quoted in the body template.");
        }
        if (!parsesAsJson(body, true)) {
            throw new IllegalArgumentException(
                    "Two members of the rendered JSON body have the same key for operation: "
                            + operation
                            + ". A placeholder in a member name must not repeat another member.");
        }
    }

    static boolean parsesAsJson(String body, boolean rejectDuplicateKeys) {
        ObjectReader reader = JSON.readerFor(JsonNode.class)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        if (rejectDuplicateKeys) {
            reader = reader.with(StreamReadFeature.STRICT_DUPLICATE_DETECTION);
        }
        try {
            JsonNode parsed = reader.readValue(body);
            return parsed != null && !parsed.isMissingNode();
        } catch (JacksonException e) {
            return false;
        }
    }

    /**
     * Set the appropriate authentication headers on the client request based on the specification
     */
    public void setChallengeResponse(Request serverRequest, Request clientRequest, String targetRef,
            Map<String, Object> parameters) {
        ConsumedAuthentication.apply(getHttpClientSpec().getAuthentication(), tokens,
                serverRequest, clientRequest, targetRef, ConsumedAuthentication.withBindings(parameters,
                        getCapability() != null ? getCapability().getBindings() : null));
    }

    public Client getHttpClient() {
        return httpClient;
    }

    /** @return the token manager of an {@code oauth2} adapter, or {@code null} */
    public OAuth2TokenManager getTokenManager() {
        return tokens;
    }

    /** @return the client certificate of an {@code mtls} adapter, or {@code null} */
    public MtlsMaterial getMtlsMaterial() {
        return mtls;
    }

    /**
     * Package-private test helper. Returns the {@link TunnelRouteTable} installed on this
     * adapter's underlying Restlet {@link Client} context, or {@code null} when this adapter
     * is not tunnel-routed.
     *
     * <p>This indirection lets tests assert tunnel-routing behaviour without reaching
     * through the Restlet {@link Context} / attributes API in every assertion. If a future
     * refactor changes how the route table is stored (e.g. moves it off the Restlet context
     * to a dedicated field, or to a lazy-init slot for connection-pool reset), only this
     * single method needs updating — the test suite stays green.
     */
    TunnelRouteTable tunnelRouteTable() {
        if (httpClient == null) {
            return null;
        }
        Context context = httpClient.getContext();
        if (context == null) {
            return null;
        }
        Object attribute = context.getAttributes().get(TunnelRouteTable.CONTEXT_ATTRIBUTE);
        return attribute instanceof TunnelRouteTable table ? table : null;
    }

    @Override
    public void start() throws Exception {
        getHttpClient().start();
        if (mtls != null) {
            MtlsCertificates.register(mtls, mtls.getNamespace(), mtls.notAfter());
        }
    }

    @Override
    public void stop() throws Exception {
        if (mtls != null) {
            MtlsCertificates.unregister(mtls);
        }
        getHttpClient().stop();
    }

}
