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

import static io.ikanos.engine.exposes.mcp.ProtocolDispatcher.JSONRPC_VERSION;
import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.INVALID_REQUEST;
import static io.ikanos.engine.util.JsonRpcResponseBuilder.buildJsonRpcError;
import io.ikanos.exception.ProcessorException;
import tools.jackson.databind.JsonNode;

/**
 * A pre-processor that checks the JSON-RPC envelope before anything else: a request whose
 * {@code jsonrpc} is not {@code "2.0"} is an {@code -32600 Invalid Request}, whatever its
 * {@code params} hold, so it runs before {@link RequestMetaValidator} (#1304).
 */
public class JsonRpcVersionValidator implements DispatchPreProcessor {

    @Override
    public void apply(JsonNode request) throws ProcessorException {
        String jsonrpc = request.path("jsonrpc").asString("");
        if (!JSONRPC_VERSION.equals(jsonrpc)) {
            throw new ProcessorException(
                    "Invalid Request: jsonrpc must be '2.0', got %s".formatted(jsonrpc),
                    INVALID_REQUEST, buildJsonRpcError(request.get("id"),
                            INVALID_REQUEST.getCode(), "Invalid Request: jsonrpc must be '2.0'"));
        }
    }
}
