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
package io.ikanos.engine.exposes.mcp.handler;

import tools.jackson.databind.JsonNode;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.model.HandlerResult;
import io.ikanos.engine.exposes.mcp.model.HandlerSuccessResult;

import java.util.List;

/**
 * Answers {@code ping} with an empty result, as the handshake-based revisions require (#747): a
 * client uses it as a keep-alive. It reads nothing, so like the legacy {@code initialize} it has
 * no required headers and no processors, and a client of either era may send it.
 */
public class PingHandler extends McpCallHandler {

    public static final String METHOD_NAME = "ping";

    public PingHandler(McpServerAdapter adapter) {
        super(adapter, List.of(), List.of(), List.of());
    }

    @Override
    public HandlerResult handle(JsonNode requestBody) {
        return new HandlerSuccessResult(MAPPER.createObjectNode());
    }

    @Override
    public String getMethodName() {
        return METHOD_NAME;
    }
}
