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
package io.ikanos.engine.exposes.mcp;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.engine.exposes.AccessControl;
import io.ikanos.engine.exposes.CallerClaims;
import io.ikanos.engine.exposes.mcp.handler.McpCallHandler;
import io.ikanos.engine.exposes.mcp.model.DispatchResult;
import io.ikanos.engine.exposes.mcp.model.JsonRpcCodeMapper;
import io.ikanos.engine.exposes.mcp.model.JsonRpcError;
import io.ikanos.engine.exposes.mcp.model.McpHeader;
import io.ikanos.spec.exposes.AuthorizationSpec;
import org.restlet.data.Header;
import org.restlet.data.MediaType;
import org.restlet.data.Status;
import org.restlet.representation.Representation;
import org.restlet.representation.StringRepresentation;
import org.restlet.resource.Delete;
import org.restlet.resource.Get;
import org.restlet.resource.Post;
import org.restlet.resource.ServerResource;
import org.restlet.util.Series;
import tools.jackson.core.JacksonException;
import java.util.List;
import java.util.Optional;
import java.util.logging.Level;

import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.HEADER_MISMATCH;
import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.INTERNAL_ERROR;
import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.PARSE_ERROR;
import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.UNSUPPORTED_PROTOCOL_VERSION;
import static io.ikanos.engine.util.JsonRpcResponseBuilder.buildJsonRpcError;

/**
 * Restlet ServerResource implementing the MCP Streamable HTTP transport protocol.
 *
 * Handles a single endpoint supporting:
 * <ul>
 * <li>POST: JSON-RPC requests (tools/list, tools/call, server/discover, …). A client of a
 * handshake-based revision (2025-06-18, 2025-11-25) is served statelessly (#747): its
 * {@code initialize} is answered without an {@code Mcp-Session-Id}, and its later messages,
 * recognized by their {@code MCP-Protocol-Version} header, are rewritten into the 2026-07-28 shape
 * ({@link LegacyProtocol}).</li>
 * <li>GET: SSE stream for server-initiated messages (returns 405 - not supported)</li>
 * <li>DELETE: returns 405 - not supported, kept for backwards compatibility</li>
 * </ul>
 *
 * Delegates protocol dispatch to {@link ProtocolDispatcher} and adds HTTP-specific concerns:
 * HTTP status codes and content types. It keeps no session.
 */
public class McpServerResource extends ServerResource {

    @Post("json")
    public Representation handlePost(Representation entity) {
        ProtocolDispatcher dispatcher = getDispatcher();
        ObjectMapper mapper = dispatcher.getMapper();

        try {
            String body = (entity != null) ? entity.getText() : null;

            if (body == null || body.isBlank()) {
                getLogger().log(Level.WARNING,
                        "Error processing request. Missing or empty body");
                ObjectNode error = buildJsonRpcError(null, PARSE_ERROR.getCode(),
                        "Parse error: empty body");
                setStatusCode(PARSE_ERROR);
                return toJsonRepresentation(mapper, error);
            }

            JsonNode parsed = mapper.readTree(body);
            Series<Header> headers = getRequest().getHeaders();
            String versionHeader = McpHeader.MCP_PROTOCOL_VERSION.getHeaderValue(headers);
            // A client of a handshake-based revision (#747) sends none of the 2026-07-28
            // headers: its message is rewritten into the 2026-07-28 shape instead of checked
            // against them, but a header it does send is still checked against the body.
            boolean legacy = LegacyProtocol.isLegacy(parsed, versionHeader);
            if (!legacy && versionHeader != null
                    && !ProtocolDispatcher.SUPPORTED_PROTOCOL_VERSIONS.contains(versionHeader)) {
                setStatusCode(UNSUPPORTED_PROTOCOL_VERSION);
                return toJsonRepresentation(mapper, unsupportedVersion(mapper, parsed, versionHeader));
            }
            Optional<String> error = legacy ? validateLegacyHeaders(headers, parsed)
                    : validateHeaders(headers, parsed);
            if (error.isPresent()) {
                setStatusCode(HEADER_MISMATCH);
                return toJsonRepresentation(mapper, buildJsonRpcError(parsed.get("id"), HEADER_MISMATCH.getCode(), error.get()));
            }
            JsonNode root = legacy ? LegacyProtocol.toModern(parsed) : parsed;

            // Refuse a token that lacks the tool's (or adapter's) scopes or claims before
            // dispatching: the OAuth2 restlet in front turns the denial into a 403 with an
            // insufficient_scope challenge, so the client can step up its authorization (#999).
            // The challenge keeps the granted scopes the adapter still requires elsewhere. A
            // call of the call meta-tool is checked against each tool it runs, so the first tool
            // the token falls short of gets the challenge a direct call of it would get.
            for (AuthorizationSpec requirement : dispatcher.requirementsFor(root, getRequest())) {
                if (!AccessControl.enforce(requirement, dispatcher.requiredScopes(),
                        getRequest(), getResponse())) {
                    return new StringRepresentation("Forbidden", MediaType.TEXT_PLAIN);
                }
            }

            // Extract W3C trace context (params._meta takes precedence over the inbound HTTP
            // traceparent header — see McpMetaTraceContextBridge), create the SERVER span,
            // populate MDC, and delegate to the shared protocol dispatcher.
            // The caller's validated claims, for {{auth.claims...}} templates of tools and
            // resources (#998): taken from this request here, read once by the handlers.
            DispatchResult result = CallerClaims.runAs(CallerClaims.of(getRequest()),
                    () -> dispatcher.dispatchWithTracing(root, getRequest()));
            if (result.isOnError()) {
                setStatusCode(result.rpcError());
            }

            if (result.responseBody() != null) {
                return toJsonRepresentation(mapper, result.responseBody());
            } else {
                // Notification — no response body
                setStatus(Status.SUCCESS_ACCEPTED);
                return new StringRepresentation("");
            }
        } catch (JacksonException e) {
            getLogger().log(Level.SEVERE, "Error processing request", e);
            setStatusCode(PARSE_ERROR);
            ObjectNode error = buildJsonRpcError(null, PARSE_ERROR.getCode(),
                    "Parse error: " + e.getMessage());
            try {
                return toJsonRepresentation(mapper, error);
            } catch (Exception ex) {
                setStatusCode(INTERNAL_ERROR);
                return new StringRepresentation("Internal server error", MediaType.TEXT_PLAIN);
            }
        } catch (Exception e) {
            setStatusCode(INTERNAL_ERROR);
            ObjectNode error = McpErrors.internalError(null, "Error processing request", e);
            try {
                return toJsonRepresentation(mapper, error);
            } catch (Exception ex) {
                return new StringRepresentation("Internal server error", MediaType.TEXT_PLAIN);
            }
        }
    }

    /**
     * Sets the HTTP status based on the JsonRpc error.
     * @param rpcError the {@link JsonRpcError}.
     */
    private void setStatusCode(JsonRpcError rpcError) {
        int httpStatus = JsonRpcCodeMapper.getHttpStatusCodeOfJsonRpcCode(rpcError);
        if (httpStatus != -1) {
            setStatus(Status.valueOf(httpStatus));
        }
    }

    /**
     * The error for a protocol version header naming a revision served neither way (such as
     * 2025-03-26): the same {@code UnsupportedProtocolVersionError} a body version gets, with the
     * versions served in {@code error.data.supported} and, in the message, the handshake-based
     * ones served after an {@code initialize} (#747).
     */
    private static ObjectNode unsupportedVersion(ObjectMapper mapper, JsonNode request,
            String version) {
        ObjectNode data = mapper.createObjectNode();
        ProtocolDispatcher.putSupportedProtocolVersions(data, "supported");
        data.put("requested", version);
        return buildJsonRpcError(request.get("id"), UNSUPPORTED_PROTOCOL_VERSION.getCode(),
                "Unsupported protocol version %s: this server serves %s, and %s after an initialize"
                        .formatted(version,
                                String.join(", ", ProtocolDispatcher.SUPPORTED_PROTOCOL_VERSIONS),
                                String.join(", ", LegacyProtocol.VERSIONS)),
                data);
    }

    /**
     * Check a message of a handshake-based client (#747). It sends none of the 2026-07-28
     * headers, so none is required; but one it does send must still agree with the body, as on
     * the 2026-07-28 path, so a gateway that routes or denies on {@code Mcp-Method} or
     * {@code Mcp-Name} sees what the server runs. The handshake itself is not checked: some
     * clients send a 2026-07-28 {@code Mcp-Method} header with an {@code initialize} body (#732).
     * A body that carries the 2026-07-28 per-request protocol version contradicts a header
     * naming a handshake-based revision, and is refused rather than overwritten.
     */
    private Optional<String> validateLegacyHeaders(Series<Header> headers, JsonNode requestBody) {
        if (LegacyProtocol.isHandshake(requestBody)) {
            return Optional.empty();
        }
        if (LegacyProtocol.carriesModernVersion(requestBody)) {
            return Optional.of("%s header '%s' names a handshake-based revision, but the body"
                    .formatted(McpHeader.MCP_PROTOCOL_VERSION.getHeaderName(),
                            McpHeader.MCP_PROTOCOL_VERSION.getHeaderValue(headers))
                    + " carries a 2026-07-28 protocol version in params._meta");
        }
        String method = requestBody.path("method").asString("");
        McpCallHandler handler = getDispatcher().getMethodHandler(method);
        try {
            for (McpHeader header : List.of(McpHeader.MCP_METHOD, McpHeader.MCP_NAME)) {
                boolean named = header != McpHeader.MCP_NAME
                        || (handler != null && handler.getRequiredHeaders().contains(header));
                if (named && header.getHeaderValue(headers) != null) {
                    Optional<String> error = validateHeader(header, method, headers, requestBody);
                    if (error.isPresent()) {
                        return error;
                    }
                }
            }
        } catch (IllegalArgumentException e) {
            return Optional.of("A header value contains invalid characters");
        }
        return Optional.empty();
    }

    private Optional<String> validateHeaders(Series<Header> headers, JsonNode requestBody) {
        // 1. Validate the presence of the mandatory headers
        // The Mcp-Method is required on all requests and allows us to get the mandatory headers for the relevant method
        String mcpMethod = McpHeader.MCP_METHOD.getHeaderValue(headers);
        Optional<String> error = validateHeader(McpHeader.MCP_METHOD, mcpMethod, headers, requestBody);
        if (error.isPresent()) {
            return error;
        }

        McpCallHandler methodHandler = getDispatcher().getMethodHandler(mcpMethod);
        if (methodHandler != null) { // The absence of a handler will be handled by the dispatcher
            for (var header : methodHandler.getRequiredHeaders()) {
                try {
                    Optional<String> header1 = validateHeader(header, mcpMethod, headers, requestBody);
                    if (header1.isPresent()) {
                        return header1;
                    }
                } catch (IllegalArgumentException ignored) {
                    return Optional.of("The value of the header %s contains invalid characters".formatted(header.getHeaderName()));
                }
            }
        }

        return Optional.empty();
    }

    private Optional<String> validateHeader(McpHeader header,
                                            String mcpMethod,
                                            Series<Header> headers,
                                            JsonNode requestBody) {
        String headerValue = header.getHeaderValue(headers);
        if (headerValue == null) {
            return Optional.of("Missing mandatory header: " + header.getHeaderName());
        } else {
            String bodyValue = header.extractValueFromRequestBody(mcpMethod, requestBody);
            if (!headerValue.equals(bodyValue)) {
                return Optional.of("Header mismatch: %s header value '%s' does not match body value '%s'".formatted(header.getHeaderName(),
                        headerValue, bodyValue));
            }
        }

        return Optional.empty();
    }

    @Delete
    public Representation handleDelete() {
        setStatus(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED);
        return new StringRepresentation("DELETE not supported", MediaType.TEXT_PLAIN);
    }

    @Get
    public Representation handleGet() {
        setStatus(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED);
        return new StringRepresentation("GET not supported", MediaType.TEXT_PLAIN);
    }

    private ProtocolDispatcher getDispatcher() {
        return (ProtocolDispatcher) getContext().getAttributes().get("dispatcher");
    }

    private Representation toJsonRepresentation(ObjectMapper mapper, ObjectNode body) {
        String json = mapper.writeValueAsString(body);
        return new StringRepresentation(json, MediaType.APPLICATION_JSON);
    }
}
