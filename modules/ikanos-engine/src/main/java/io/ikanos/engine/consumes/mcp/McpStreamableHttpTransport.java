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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.restlet.Client;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Preference;
import org.restlet.representation.Representation;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import javax.annotation.Nonnull;
import io.ikanos.engine.consumes.http.ConsumedAuthentication;
import io.ikanos.engine.consumes.oauth2.OAuth2TokenManager;
import io.ikanos.engine.util.BoundedReader;
import io.ikanos.engine.observability.OtelRestletBridge;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.engine.util.BinarySize;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.opentelemetry.context.propagation.TextMapSetter;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.core.JacksonException;

/**
 * Stateless MCP {@code 2026-07-28} Streamable HTTP transport over the Restlet client stack.
 *
 * <p>Each call is one JSON-RPC POST: no {@code initialize}, no session id, no stream held open. The
 * request carries the protocol version, the client capabilities (empty unless the call declares
 * them), the client information and W3C trace context in {@code params._meta}, and the
 * {@code MCP-Protocol-Version}, {@code Mcp-Method} and (for named calls) {@code Mcp-Name} headers
 * the specification requires to mirror the body, with the {@code Mcp-Param-*} headers of a
 * {@code tools/call} its caller passes (SEP-2243); a name that is not header-safe goes
 * Base64-encoded ({@link McpParamHeaders#encode(String)}). A request refused with
 * {@code UnsupportedProtocolVersionError} by an upstream that lists {@value #PROTOCOL_VERSION}
 * among the versions it supports is sent once more, with a new id: that is the version this
 * client would retry with. A
 * {@code text/event-stream} reply is read incrementally, event by event, until the JSON-RPC
 * response matching the request id; the stream is then closed without waiting for the upstream
 * to end it. Every response body is capped at {@link #MAX_RESPONSE_CHARS} characters.</p>
 */
public class McpStreamableHttpTransport {

    /** MCP protocol revision spoken by this client. */
    public static final String PROTOCOL_VERSION = "2026-07-28";

    /** {@code _meta} key carrying the protocol version. */
    public static final String META_PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion";

    /**
     * {@code _meta} key carrying the client capabilities, which every {@code 2026-07-28} request
     * declares. Empty unless the call declares its own, as {@code UpstreamCall} does for the
     * elicitation capability and the tasks extension.
     */
    public static final String META_CLIENT_CAPABILITIES =
            "io.modelcontextprotocol/clientCapabilities";

    /**
     * {@code _meta} key carrying the client's name and version, which the specification asks
     * every request to include (a SHOULD).
     */
    public static final String META_CLIENT_INFO = "io.modelcontextprotocol/clientInfo";

    /** Name the client gives itself in {@value #META_CLIENT_INFO}. */
    static final String CLIENT_NAME = "ikanos";

    /** JSON-RPC error code for an unsupported protocol version. */
    public static final int UNSUPPORTED_PROTOCOL_VERSION = -32022;

    /**
     * JSON-RPC error code of a request whose headers do not match its body ({@code HeaderMismatch},
     * SEP-2243), such as a {@code tools/call} without the {@code Mcp-Param-*} headers the tool's
     * current {@code inputSchema} designates.
     */
    public static final int HEADER_MISMATCH = -32020;

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final MediaType EVENT_STREAM = MediaType.valueOf("text/event-stream");

    /** Longest body excerpt quoted in an HTTP-status error message. */
    private static final int MAX_EXCERPT = 200;

    /** Upper bound on the characters read from one response body (the engine's 10 MiB cap). */
    static final long MAX_RESPONSE_CHARS = BinarySize.DEFAULT_MAX_BINARY_SIZE_BYTES;

    /** Writes W3C trace-context entries into a {@code _meta} object node. */
    @Nonnull
    private static final TextMapSetter<ObjectNode> META_SETTER = (carrier, key, value) -> {
        if (carrier != null && key != null && value != null) {
            carrier.put(key, value);
        }
    };

    private final Client client;
    private final String endpoint;
    private final AuthenticationSpec authentication;
    private final OAuth2TokenManager tokens;
    /** Sends a request through the client with the token's handling: see the filter. */
    private final Restlet authorizing;
    private final AtomicLong ids = new AtomicLong();

    public McpStreamableHttpTransport(Client client, String endpoint,
            AuthenticationSpec authentication) {
        this(client, endpoint, authentication, null);
    }

    /**
     * @param tokens the token manager of an {@code oauth2} adapter (#260), or {@code null}
     */
    public McpStreamableHttpTransport(Client client, String endpoint,
            AuthenticationSpec authentication, OAuth2TokenManager tokens) {
        this.client = client;
        this.endpoint = endpoint;
        this.authentication = authentication;
        this.tokens = tokens;
        // In front of the connector, not inside this class: what sends the request can change
        this.authorizing = tokens != null ? new McpAuthorizationFilter(client, tokens) : null;
    }

    public String getEndpoint() {
        return endpoint;
    }

    /**
     * Send one JSON-RPC request and return its {@code result} object.
     *
     * @param method     the MCP method, e.g. {@code tools/call}
     * @param name       the value for {@code Mcp-Name}, or {@code null}
     * @param params     the request params (a {@code _meta} object is added)
     * @param templates  parameters for credential templates (already merged with bindings)
     * @return the JSON-RPC {@code result}
     * @throws McpClientException on transport, HTTP or JSON-RPC failure
     */
    public JsonNode call(String method, String name, ObjectNode params,
            Map<String, Object> templates) {
        return call(method, name, params, templates, true);
    }

    /**
     * Same as {@link #call(String, String, ObjectNode, Map)}, optionally without the credential.
     *
     * @param withCredential {@code false} to send the request with no authentication
     */
    public JsonNode call(String method, String name, ObjectNode params,
            Map<String, Object> templates, boolean withCredential) {
        return call(method, name, params, templates, withCredential, Map.of());
    }

    /**
     * Same as {@link #call(String, String, ObjectNode, Map, boolean)}, with more headers: the
     * {@code Mcp-Param-<Name>} headers of a {@code tools/call} (SEP-2243), already encoded.
     *
     * @param headers header names to values, sent as given
     */
    public JsonNode call(String method, String name, ObjectNode params,
            Map<String, Object> templates, boolean withCredential, Map<String, String> headers) {
        try {
            return send(method, name, params, templates, withCredential, headers);
        } catch (UnsupportedVersionException e) {
            if (!e.supported) {
                throw e;
            }
            // The upstream lists the version it refused: retried once, under a new id, as a
            // client retries with a version both sides support. A second refusal stands.
            return send(method, name, params, templates, withCredential, headers);
        }
    }

    /** Send one JSON-RPC request, under a new id, and return its {@code result} object. */
    private JsonNode send(String method, String name, ObjectNode params,
            Map<String, Object> templates, boolean withCredential, Map<String, String> headers) {
        long id = ids.incrementAndGet();
        ObjectNode meta = params.withObjectProperty("_meta");
        meta.put(META_PROTOCOL_VERSION, PROTOCOL_VERSION);
        if (!meta.has(META_CLIENT_CAPABILITIES)) {
            meta.putObject(META_CLIENT_CAPABILITIES);
        }
        if (!meta.has(META_CLIENT_INFO)) {
            meta.putObject(META_CLIENT_INFO).put("name", CLIENT_NAME)
                    .put("version", VersionHelper.getEngineVersion());
        }
        TelemetryBootstrap.get().getOpenTelemetry().getPropagators().getTextMapPropagator()
                .inject(OtelRestletBridge.currentContext(), meta, META_SETTER);

        ObjectNode envelope = JSON.createObjectNode();
        envelope.put("jsonrpc", "2.0");
        envelope.put("id", id);
        envelope.put("method", method);
        envelope.set("params", params);

        Request request = new Request(Method.POST, endpoint);
        try {
            request.setEntity(JSON.writeValueAsString(envelope), MediaType.APPLICATION_JSON);
        } catch (JacksonException e) {
            throw new McpClientException("Cannot serialize MCP request", e);
        }
        request.getClientInfo().getAcceptedMediaTypes()
                .add(new Preference<>(MediaType.APPLICATION_JSON));
        request.getClientInfo().getAcceptedMediaTypes().add(new Preference<>(EVENT_STREAM));
        request.getHeaders().set("MCP-Protocol-Version", PROTOCOL_VERSION);
        request.getHeaders().set("Mcp-Method", method);
        if (name != null) {
            // A name outside the header-safe characters goes Base64-encoded, as a parameter does
            request.getHeaders().set("Mcp-Name", McpParamHeaders.encode(name));
        }
        if (headers != null) {
            headers.forEach((header, value) -> request.getHeaders().set(header, value));
        }
        ConsumedAuthentication.apply(withCredential ? authentication : null, tokens, null,
                request, endpoint, templates);
        OtelRestletBridge.injectContext(request);

        // With oauth2, a 401 renews the token and sends the request once more (#1218)
        Response response = new Response(request);
        (withCredential && authorizing != null ? authorizing : client).handle(request, response);
        return unwrap(method, id, response);
    }

    /** Extract the JSON-RPC result, or throw with a precise message. Package-private for tests. */
    JsonNode unwrap(String method, long id, Response response) {
        int httpStatus = response.getStatus() != null ? response.getStatus().getCode() : 0;
        boolean httpOk = httpStatus >= 200 && httpStatus < 300;

        String body = null;
        JsonNode rpc = null;
        Representation entity = response.getEntity();
        try {
            if (entity != null) {
                MediaType type = entity.getMediaType();
                Reader reader = entity.getReader();
                if (reader != null && type != null && type.equals(EVENT_STREAM, true)) {
                    rpc = fromEventStream(reader, id, MAX_RESPONSE_CHARS);
                } else if (reader != null) {
                    body = readAll(reader, MAX_RESPONSE_CHARS);
                    rpc = body.isBlank() ? null : parse(body);
                }
            }
        } catch (IOException e) {
            throw new McpClientException("Cannot read MCP response", e);
        } catch (McpClientException notJsonRpc) {
            if (httpOk) {
                throw notJsonRpc;
            }
            // Non-2xx with a body that is not JSON-RPC (e.g. a proxy's HTML page): the HTTP
            // status is the real cause, reported below.
        } finally {
            if (entity != null) {
                entity.release();
            }
        }

        if (rpc != null && isJsonRpcError(rpc)) {
            JsonNode error = rpc.get("error");
            int code = error.path("code").asInt();
            String message = error.path("message").asString("");
            if (code == UNSUPPORTED_PROTOCOL_VERSION) {
                throw new UnsupportedVersionException("Upstream MCP server at " + endpoint
                        + " does not support protocol " + PROTOCOL_VERSION + " (" + message
                        + "). Only stateless upstreams are supported.",
                        lists(error.path("data").path("supported"), PROTOCOL_VERSION));
            }
            if (code == HEADER_MISMATCH) {
                throw new HeaderMismatchException("Upstream MCP " + method
                        + " refused the request headers: " + message);
            }
            throw new McpClientException("Upstream MCP " + method + " failed: " + code + " "
                    + message);
        }
        if (!httpOk) {
            throw new McpClientException("Upstream MCP server returned HTTP " + httpStatus
                    + " for " + method + excerpt(body));
        }
        if (rpc == null || !rpc.has("result")) {
            throw new McpClientException("Upstream MCP " + method
                    + " returned no JSON-RPC result");
        }
        return rpc.get("result");
    }

    /**
     * Whether {@code rpc} carries a JSON-RPC error object with a numeric {@code code}. Gateways
     * and OAuth proxies often answer a non-2xx with {@code {"error":"invalid_token"}}; a string
     * {@code error} is not a JSON-RPC error, so the HTTP status is reported instead.
     */
    private static boolean isJsonRpcError(JsonNode rpc) {
        if (rpc == null) {
            return false;
        }
        JsonNode error = rpc.get("error");
        return error != null && error.isObject() && error.path("code").isIntegralNumber();
    }

    /** Whether {@code versions}, an array of strings, holds {@code version}. */
    private static boolean lists(JsonNode versions, String version) {
        for (JsonNode supported : versions) {
            if (version.equals(supported.asString(null))) {
                return true;
            }
        }
        return false;
    }

    /**
     * An {@code UnsupportedProtocolVersionError}, telling whether the upstream lists
     * {@value #PROTOCOL_VERSION} among the versions it supports, and so may take the request
     * sent again.
     */
    static final class UnsupportedVersionException extends McpClientException {

        private static final long serialVersionUID = 1L;

        /** Whether the upstream lists {@value McpStreamableHttpTransport#PROTOCOL_VERSION}. */
        final boolean supported;

        UnsupportedVersionException(String message, boolean supported) {
            super(message);
            this.supported = supported;
        }
    }

    /**
     * A {@code HeaderMismatch} refusal: the upstream read headers that do not match the body, or
     * missed one it expected. The request was not processed, so it may be sent again.
     */
    static final class HeaderMismatchException extends McpClientException {

        private static final long serialVersionUID = 1L;

        HeaderMismatchException(String message) {
            super(message);
        }
    }

    /** A short, bounded, single-line excerpt of a response body, or an empty string. */
    static String excerpt(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        String flat = body.strip().replaceAll("\\s+", " ");
        return ": " + (flat.length() > MAX_EXCERPT
                ? flat.substring(0, MAX_EXCERPT) + "..."
                : flat);
    }

    private static JsonNode parse(String body) {
        try {
            return JSON.readTree(body);
        } catch (JacksonException e) {
            throw new McpClientException("Upstream MCP response is not JSON", e);
        }
    }

    /** Read a whole (non-streamed) body, failing once it exceeds {@code maxChars}. */
    private static String readAll(Reader reader, long maxChars) throws IOException {
        try {
            return BoundedReader.readAll(reader, maxChars);
        } catch (BoundedReader.TooLargeException e) {
            throw tooLarge(maxChars, e);
        }
    }

    private static McpClientException tooLarge(long maxChars, IOException cause) {
        return new McpClientException("Upstream MCP response exceeds " + maxChars + " characters",
                cause);
    }

    /** Read SSE events from a complete body until the JSON-RPC message whose id matches. */
    static JsonNode fromEventStream(String body, long id) {
        return fromEventStream(new StringReader(body), id, MAX_RESPONSE_CHARS);
    }

    /**
     * Read SSE events incrementally until the JSON-RPC message whose id matches, then close the
     * reader. Package-private for tests.
     *
     * @throws McpClientException when the stream ends without a match, a message is not JSON, or
     *         more than {@code maxChars} characters are read
     */
    static JsonNode fromEventStream(Reader source, long id, long maxChars) {
        StringBuilder data = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new BoundedReader(source, maxChars))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    JsonNode message = matching(data, id);
                    if (message != null) {
                        return message;
                    }
                    data.setLength(0);
                } else if (line.startsWith("data:")) {
                    if (!data.isEmpty()) {
                        data.append('\n');
                    }
                    data.append(line.substring(5).stripLeading());
                }
            }
        } catch (BoundedReader.TooLargeException e) {
            throw tooLarge(maxChars, e);
        } catch (IOException e) {
            throw new McpClientException("Cannot read MCP event stream", e);
        }
        JsonNode last = matching(data, id);
        if (last != null) {
            return last;
        }
        throw new McpClientException("Upstream MCP event stream ended without a response");
    }

    private static JsonNode matching(StringBuilder data, long id) {
        if (data.isEmpty()) {
            return null;
        }
        JsonNode message = parse(data.toString());
        JsonNode messageId = message.get("id");
        if (messageId != null && messageId.asLong() == id
                && (message.has("result") || message.has("error"))) {
            return message;
        }
        return null;
    }
}
