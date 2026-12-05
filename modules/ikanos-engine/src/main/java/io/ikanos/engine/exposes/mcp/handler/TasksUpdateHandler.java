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

import java.util.List;
import io.ikanos.engine.exposes.mcp.McpCallContext;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.model.HandlerFailureResult;
import io.ikanos.engine.exposes.mcp.model.HandlerResult;
import io.ikanos.engine.exposes.mcp.model.HandlerSuccessResult;
import io.ikanos.engine.exposes.mcp.model.McpHeader;
import io.ikanos.engine.exposes.mcp.model.McpResultType;
import io.ikanos.engine.exposes.mcp.processor.DispatchPostProcessor;
import io.ikanos.engine.exposes.mcp.processor.DispatchPreProcessor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.INVALID_PARAMS;
import static io.ikanos.engine.util.JsonRpcResponseBuilder.buildJsonRpcError;

/**
 * Handles {@code tasks/update} (SEP-2663): the answers to the input requests of a task waiting
 * in {@code input_required}. The acknowledgement follows the delivery of the answers, not the
 * resumed work, which the extension's eventual consistency allows; responses to keys the task
 * does not wait on are ignored.
 */
public class TasksUpdateHandler extends McpCallHandler {

    public static final String METHOD_NAME = "tasks/update";

    public TasksUpdateHandler(McpServerAdapter adapter, List<McpHeader> requiredHeaders,
            List<DispatchPreProcessor> preProcessors, List<DispatchPostProcessor> postProcessors) {
        super(adapter, requiredHeaders, preProcessors, postProcessors);
    }

    @Override
    public HandlerResult handle(JsonNode requestBody) {
        JsonNode idNode = requestBody.get("id");
        JsonNode params = requestBody.path("params");
        String taskId = params.path("taskId").asString(null);
        boolean known;
        try {
            known = adapter.getTaskService() != null && adapter.getTaskService().update(
                    taskId, McpCallContext.principal(), params.get("inputResponses"),
                    adapter.taskWork());
        } catch (IllegalArgumentException e) {
            // A malformed answer: nothing was delivered, and the task keeps waiting.
            return new HandlerFailureResult(INVALID_PARAMS, buildJsonRpcError(idNode,
                    INVALID_PARAMS.getCode(), "Invalid params: " + e.getMessage()));
        }
        if (!known) {
            return new HandlerFailureResult(INVALID_PARAMS,
                    buildJsonRpcError(idNode, INVALID_PARAMS.getCode(), "Task not found"));
        }
        ObjectNode result = MAPPER.createObjectNode();
        result.put(McpResultType.FIELD, McpResultType.COMPLETE.wireValue());
        return new HandlerSuccessResult(result);
    }

    @Override
    public String getMethodName() {
        return METHOD_NAME;
    }
}
