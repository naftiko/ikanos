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

import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.INTERNAL_ERROR;
import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.INVALID_PARAMS;
import static io.ikanos.engine.util.JsonRpcResponseBuilder.buildJsonRpcError;
import java.util.logging.Level;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.engine.consumes.mcp.InsufficientScopeException;
import io.ikanos.engine.consumes.oauth2.CallerTokenException;
import io.ikanos.engine.consumes.oauth2.TokenUnavailableException;
import io.ikanos.engine.exposes.ErrorReference;

/**
 * Builds the JSON-RPC error responses the MCP adapter returns for unexpected failures.
 */
public final class McpErrors {

    private McpErrors() {}

    /**
     * Log an unexpected failure and build the JSON-RPC internal-error envelope for it. The caller
     * receives only a generic message plus a correlation identifier; the exception detail stays in
     * the log under the same identifier. See {@link ErrorReference}.
     */
    public static ObjectNode internalError(JsonNode id, String logContext, Throwable cause) {
        String ref = ErrorReference.record(Level.SEVERE, logContext, cause);
        return buildJsonRpcError(id, INTERNAL_ERROR.getCode(),
                ErrorReference.withReference("Internal error", ref));
    }

    /**
     * Log that a consumed {@code oauth2} adapter could not get an access token (#260) and build
     * the JSON-RPC error for it: the adapter and the wait, plus a correlation identifier. The API
     * was never called, so it is not reported as an upstream failure.
     */
    public static ObjectNode tokenUnavailable(JsonNode id, String logContext,
            TokenUnavailableException cause) {
        return buildJsonRpcError(id, INTERNAL_ERROR.getCode(),
                tokenUnavailable(logContext, cause));
    }

    /** Logs that a call had no access token; what to tell its caller, with a reference. */
    static String tokenUnavailable(String logContext, TokenUnavailableException cause) {
        // The caller's own token cannot be used for the API (#1631): waiting does not help
        boolean caller = cause instanceof CallerTokenException;
        String ref = ErrorReference.record(caller ? Level.INFO : Level.WARNING, logContext, cause);
        return ErrorReference.withReference(caller ? cause.getMessage() : cause.getMessage()
                + "; retry in " + cause.getRetryAfterSeconds() + " s", ref);
    }

    /**
     * Log that an upstream MCP server refused the adapter's token for a missing scope (#1220)
     * and build the JSON-RPC error naming the scopes it asked for, with a reference.
     */
    public static ObjectNode insufficientScope(JsonNode id, String logContext,
            InsufficientScopeException cause) {
        String ref = ErrorReference.record(Level.WARNING, logContext, cause);
        return buildJsonRpcError(id, INTERNAL_ERROR.getCode(),
                ErrorReference.withReference(cause.getMessage(), ref));
    }

    /**
     * Log a failed upstream call (no answer, or a failed step) and build the JSON-RPC error for
     * it: "An upstream call failed" plus a correlation identifier, the same message tools and
     * REST give (#873). The cause stays in the log under the same identifier.
     */
    public static ObjectNode upstreamError(JsonNode id, String logContext, Throwable cause) {
        String ref = ErrorReference.record(Level.WARNING, logContext, cause);
        return buildJsonRpcError(id, INTERNAL_ERROR.getCode(),
                ErrorReference.withReference("An upstream call failed", ref));
    }

    /**
     * Build the SEP-2164 error for a URI that no resource serves: {@code -32602} (Invalid Params)
     * with the requested URI in {@code data.uri}, so that a client can tell which read failed.
     * It is the caller's mistake, so nothing is logged.
     */
    public static ObjectNode resourceNotFound(JsonNode id, ResourceNotFoundException cause) {
        ObjectNode data = JsonNodeFactory.instance.objectNode();
        data.put("uri", cause.getUri());
        return buildJsonRpcError(id, INVALID_PARAMS.getCode(),
                "Invalid params: " + cause.getMessage(), data);
    }
}
