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
package io.ikanos.engine.exposes.mcp.processor;

import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.INVALID_PARAMS;
import static io.ikanos.engine.util.JsonRpcResponseBuilder.buildJsonRpcError;
import java.util.Optional;
import io.ikanos.engine.exposes.mcp.McpLogging;
import io.ikanos.engine.exposes.mcp.model.RequestClientCapabilities;
import io.ikanos.exception.ProcessorException;
import tools.jackson.databind.JsonNode;

/**
 * A pre-processor that checks the {@code _meta} every MCP 2026-07-28 request carries (SEP-2575),
 * before any other check: a request without {@code params._meta}, without
 * {@code io.modelcontextprotocol/protocolVersion} or without
 * {@code io.modelcontextprotocol/clientCapabilities}, or whose
 * {@code io.modelcontextprotocol/logLevel} is no MCP log level (#73), is refused with
 * {@code -32602 Invalid params}, which Streamable HTTP answers with {@code 400 Bad Request}.
 *
 * <p>It runs before the protocol version check, so a request that names no version is told its
 * {@code _meta} is invalid, not that its version is unsupported. Over HTTP, Restlet's MCP edge
 * compares the headers with the body before this check runs, so a request that both lacks
 * {@code _meta} and sends a mismatched header is reported as a header mismatch.</p>
 */
public class RequestMetaValidator implements DispatchPreProcessor {

    /** The {@code _meta} key of the protocol version of the request. */
    public static final String PROTOCOL_VERSION_META_KEY =
            "io.modelcontextprotocol/protocolVersion";

    @Override
    public void apply(JsonNode request) throws ProcessorException {
        Optional<String> invalid = invalidMeta(request);
        if (invalid.isPresent()) {
            String message = "Invalid params: " + invalid.get();
            throw new ProcessorException(message, INVALID_PARAMS,
                    buildJsonRpcError(request.get("id"), INVALID_PARAMS.getCode(), message));
        }
    }

    /**
     * What is wrong with the {@code _meta} of {@code request}, or nothing when it is valid.
     *
     * @param request the JSON-RPC request
     * @return the reason, without the {@code Invalid params: } prefix
     */
    public static Optional<String> invalidMeta(JsonNode request) {
        JsonNode meta = request.path("params").path("_meta");
        if (!meta.isObject()) {
            return Optional.of("missing _meta");
        }
        JsonNode version = meta.get(PROTOCOL_VERSION_META_KEY);
        if (version == null || !version.isString() || version.asString().isEmpty()) {
            return Optional.of("_meta is missing " + PROTOCOL_VERSION_META_KEY);
        }
        if (!meta.path(RequestClientCapabilities.META_KEY).isObject()) {
            return Optional.of("_meta is missing " + RequestClientCapabilities.META_KEY);
        }
        try {
            McpLogging.levelOf(request);
        } catch (IllegalArgumentException e) {
            return Optional.of(e.getMessage());
        }
        return Optional.empty();
    }
}
