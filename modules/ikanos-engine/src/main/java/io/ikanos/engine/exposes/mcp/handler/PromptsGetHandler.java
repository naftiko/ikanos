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
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.engine.exposes.mcp.McpErrors;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.PromptHandler;
import io.ikanos.engine.exposes.mcp.model.HandlerFailureResult;
import io.ikanos.engine.exposes.mcp.model.HandlerSuccessResult;
import io.ikanos.engine.exposes.mcp.model.HandlerResult;
import io.ikanos.engine.exposes.mcp.model.McpHeader;
import io.ikanos.engine.exposes.mcp.processor.DispatchPostProcessor;
import io.ikanos.engine.exposes.mcp.processor.DispatchPreProcessor;
import io.ikanos.engine.exposes.mcp.model.McpResultType;
import io.ikanos.spec.util.IkanosMappers;
import org.restlet.Context;

import java.util.List;
import java.util.Map;
import java.util.logging.Level;

import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.INTERNAL_ERROR;
import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.INVALID_PARAMS;
import static io.ikanos.engine.util.JsonRpcResponseBuilder.buildJsonRpcError;

/**
 * The prompts/get handler.
 */
public class PromptsGetHandler extends McpCallHandler {

    private static final ObjectMapper JSON = IkanosMappers.json();

    public static final String METHOD_NAME = "prompts/get";

    public PromptsGetHandler(McpServerAdapter adapter,
                             List<McpHeader> requiredHeaders,
                             List<DispatchPreProcessor> preProcessors,
                             List<DispatchPostProcessor> postProcessors) {
        super(adapter, requiredHeaders, preProcessors, postProcessors);
    }

    @Override
    @SuppressWarnings("unchecked")
    public HandlerResult handle(JsonNode requestBody) {
        JsonNode idNode = requestBody.get("id");
        JsonNode params = requestBody.get("params");

        if (params == null) {
            return new HandlerFailureResult(INVALID_PARAMS, buildJsonRpcError(idNode, INVALID_PARAMS.getCode(), "Invalid params: missing params"));
        }

        String name = params.path("name").asString("");
        if (name.isEmpty()) {
            return new HandlerFailureResult(INVALID_PARAMS, buildJsonRpcError(idNode, INVALID_PARAMS.getCode(), "Invalid params: name is required"));
        }

        try {
            JsonNode argumentsNode = params.get("arguments");
            Map<String, Object> arguments = argumentsNode != null
                    ? MAPPER.treeToValue(argumentsNode, Map.class)
                    : new java.util.HashMap<>();

            List<PromptHandler.RenderedMessage> messages =
                    adapter.getPromptHandler().render(name, arguments);

            ObjectNode result = MAPPER.createObjectNode();
            ArrayNode messagesArray = result.putArray("messages");
            for (PromptHandler.RenderedMessage msg : messages) {
                ObjectNode msgNode = MAPPER.createObjectNode();
                msgNode.put("role", msg.role);
                writeContent(msgNode.putObject("content"), msg);
                messagesArray.add(msgNode);
            }

            result.put(McpResultType.FIELD, McpResultType.COMPLETE.wireValue());
            return new HandlerSuccessResult(result);
        } catch (PromptHandler.EmbeddedResourceException e) {
            return embeddedResourceFailure(idNode, e);
        } catch (IllegalArgumentException e) {
            Context.getCurrentLogger().log(Level.SEVERE, "Error handling prompts/get", e);
            return new HandlerFailureResult(INVALID_PARAMS, buildJsonRpcError(idNode, INVALID_PARAMS.getCode(), "Invalid params: " + e.getMessage()));
        } catch (Exception e) {
            return new HandlerFailureResult(INTERNAL_ERROR,
                    McpErrors.internalError(idNode, "Error handling prompts/get", e));
        }
    }

    /**
     * The error of a prompt whose embedded resource could not be read: the error
     * {@code resources/read} answers for that URI (token, scope, caller claim, upstream), invalid
     * params for a URI the adapter does not serve, otherwise an internal error.
     */
    static HandlerResult embeddedResourceFailure(JsonNode idNode,
            PromptHandler.EmbeddedResourceException e) {
        Throwable cause = e.getCause();
        HandlerResult known = ResourceReads.failure(idNode, e.getUri(), cause);
        if (known != null) {
            return known;
        }
        if (cause instanceof IllegalArgumentException) {
            return new HandlerFailureResult(INVALID_PARAMS, buildJsonRpcError(idNode,
                    INVALID_PARAMS.getCode(), "Invalid params: " + cause.getMessage()));
        }
        return new HandlerFailureResult(INTERNAL_ERROR,
                McpErrors.internalError(idNode, "Error handling prompts/get", cause));
    }

    /**
     * Write the content block of a rendered message: text, image, or embedded resource (written
     * as {@code resources/read} writes a content item).
     */
    static void writeContent(ObjectNode contentNode, PromptHandler.RenderedMessage msg) {
        if (msg.isImage()) {
            contentNode.put("type", "image");
            contentNode.put("data", msg.imageData);
            contentNode.put("mimeType", msg.imageMimeType);
        } else if (msg.isResource()) {
            contentNode.put("type", "resource");
            contentNode.set("resource", ResourceReads.contentNode(JSON, msg.resource));
        } else {
            contentNode.put("type", "text");
            contentNode.put("text", msg.text);
        }
    }

    @Override
    public String getMethodName() {
        return METHOD_NAME;
    }
}
