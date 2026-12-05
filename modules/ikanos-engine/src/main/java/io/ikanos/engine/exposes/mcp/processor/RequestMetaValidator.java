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
import io.ikanos.engine.exposes.mcp.McpLogging;
import io.ikanos.exception.ProcessorException;
import tools.jackson.databind.JsonNode;

/**
 * A pre-processor that checks the values a request sets in its {@code _meta}: a
 * {@code io.modelcontextprotocol/logLevel} that is no MCP log level is refused with
 * {@code -32602 Invalid params} (#73).
 */
public class RequestMetaValidator implements DispatchPreProcessor {

    @Override
    public void apply(JsonNode request) throws ProcessorException {
        try {
            McpLogging.levelOf(request);
        } catch (IllegalArgumentException e) {
            String message = "Invalid params: " + e.getMessage();
            throw new ProcessorException(message, INVALID_PARAMS,
                    buildJsonRpcError(request.get("id"), INVALID_PARAMS.getCode(), message));
        }
    }
}
