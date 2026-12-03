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
import io.ikanos.engine.util.McpClientCredentialsExtension;
import io.ikanos.engine.observability.OtelRestletBridge;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.engine.util.BinarySize;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.opentelemetry.context.propagation.TextMapSetter;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.engine.execution.StepOutcomes;
import tools.jackson.core.JacksonException;

/**
 * Stateless MCP {@code 2026-07-28} Streamable HTTP transport over the Restlet client stack.
 *
 * <p>Each call is one JSON-RPC POST: no {@code initialize}, no session id, no stream held open. The
 * request carries the protocol version, the client capabilities (empty unless the call declares
 * them) and W3C trace context in {@code params._meta}, and the {@code MCP-Protocol-Version}, {@code Mcp-Method} and (for named
 * calls) {@code Mcp-Name} headers the specification requires to mirror the body. A
 * {@code text/event-stream} reply is read incrementally, event by event, until the JSON-RPC
 * response matching the request id; the stream is then closed without waiting for the upstream
 * to end it. Every response body is capped at {@link #MAX_RESPONSE_CHARS} characters.</p>
 */
public class McpStreamableHttpTransport implements UpstreamTransport {

    /** MCP protocol revision spoken by this client. */
    public static final String PROTOCOL_VERSION = "2026-07-28";

    /** {@code _meta} key carrying the protocol version. */
    public static final String META_PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion";

    /**
     * {@code _meta} key carrying the client capabilities, which every {@code 2026-07-28} request
     * declares. Empty unless the call declares its own, as {@code UpstreamCall} does for the
     * elicitation capability and the tasks extension, or the adapter authenticates with
     * {@code clientCredentials}, which declares the OAuth Client Credentials extension.
     */
    public static final String META_CLIENT_CAPABILITIES =
            "io.modelcontextprotocol/clientCapabilities";

    /** JSON-RPC error code for an unsupported protocol version. */
    public static final int UNSUPPORTED_PROTOCOL_VERSION = -32022;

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

    @Override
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
    @Override
    public JsonNode call(String method, String name, ObjectNode params,
            Map<String, Object> templates, boolean withCredential) {
        long id = ids.incrementAndGet();
        ObjectNode meta = params.withObjectProperty("_meta");
        meta.put(META_PROTOCOL_VERSION, PROTOCOL_VERSION);
        declareClientCapabilities(meta, withCredential
                && McpClientCredentialsExtension.declaredBy(authentication));
        if (method.startsWith("tasks/")) {
            // A task method needs the tasks extension, else the upstream answers -32021
            meta.withObjectProperty(META_CLIENT_CAPABILITIES).withObjectProperty("extensions")
                    .putObject("io.modelcontextprotocol/tasks");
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
            request.getHeaders().set("Mcp-Name", name);
        }
        ConsumedAuthentication.apply(withCredential ? authentication : null, tokens, null,
                request, endpoint, templates);
        OtelRestletBridge.injectContext(request);

        // With oauth2, a 401 renews the token and sends the request once more (#1218)
        Response response = new Response(request);
        (withCredential && authorizing != null ? authorizing : client).handle(request, response);
        return unwrap(method, id, response);
    }

    /**
     * The outcome of a JSON-RPC error: what its HTTP status says when that is more than a
     * failure, else {@code not-found} for MCP's resource-not-found code, else {@code failure}.
     */
    static String outcomeOf(boolean httpOk, int httpStatus, int code) {
        String byStatus = httpOk ? StepOutcomes.SUCCESS : StepOutcomes.of(httpStatus);
        if (!StepOutcomes.SUCCESS.equals(byStatus) && !StepOutcomes.FAILURE.equals(byStatus)) {
            return byStatus;
        }
        return code == RESOURCE_NOT_FOUND ? StepOutcomes.NOT_FOUND : StepOutcomes.FAILURE;
    }

    /** MCP's JSON-RPC error code for a resource that does not exist. */
    static final int RESOURCE_NOT_FOUND = -32002;

    /**
     * Make sure {@code meta} declares the client capabilities, keeping those the caller set, and
     * add the OAuth Client Credentials extension to them when the request carries a credential
     * obtained with the {@code client_credentials} grant (#1294). Package-private for tests.
     *
     * @param meta              the request's {@code _meta}
     * @param clientCredentials whether to declare the OAuth Client Credentials extension
     */
    static void declareClientCapabilities(ObjectNode meta, boolean clientCredentials) {
        ObjectNode capabilities = meta.withObjectProperty(META_CLIENT_CAPABILITIES);
        if (clientCredentials) {
            capabilities.withObjectProperty("extensions")
                    .putObject(McpClientCredentialsExtension.EXTENSION_ID);
        }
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
                throw new McpClientException("Upstream MCP server at " + endpoint
                        + " does not support protocol " + PROTOCOL_VERSION + " (" + message
                        + "). Only stateless upstreams are supported.");
            }
            throw new McpClientException("Upstream MCP " + method + " failed: " + code + " "
                    + message, outcomeOf(httpOk, httpStatus, code));
        }
        if (!httpOk) {
            throw new McpClientException("Upstream MCP server returned HTTP " + httpStatus
                    + " for " + method + excerpt(body), StepOutcomes.of(httpStatus));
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
