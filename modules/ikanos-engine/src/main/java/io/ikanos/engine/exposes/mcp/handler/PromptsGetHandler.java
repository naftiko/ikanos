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
import io.ikanos.engine.exposes.mcp.PromptSteps;
import io.ikanos.engine.execution.InputDeclinedException;
import io.ikanos.validation.CallerClaimMissingException;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.engine.exposes.mcp.ResourceHandler;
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
import java.util.Set;
import java.util.logging.Level;

import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.INTERNAL_ERROR;
import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.INVALID_PARAMS;
import static io.ikanos.engine.util.JsonRpcResponseBuilder.buildJsonRpcError;

/**
 * The prompts/get handler. A prompt that declares steps runs them first, and one whose steps ask
 * for input answers in rounds ({@link McpCallHandler#inRounds}), as {@code tools/call} does: an
 * {@code InputRequiredResult} with a sealed {@code requestState}, then the rendered messages
 * once the retry carries the answers (#1307).
 */
public class PromptsGetHandler extends McpCallHandler {

    private static final ObjectMapper JSON = IkanosMappers.json();

    public static final String METHOD_NAME = "prompts/get";

    /** Runs the steps a prompt declares before its messages are rendered; made on first use. */
    private volatile PromptSteps promptSteps;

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

            // A prompt with steps may ask for input: multi round-trip, as for tools (#1307)
            return inRounds(idNode, params, "Prompt '" + name + "'", name, argumentsNode,
                    () -> {
                        try {
                            return renderPrompt(name, arguments);
                        } catch (RuntimeException e) {
                            throw e;
                        } catch (Exception e) {
                            throw new RenderFailure(e);
                        }
                    });
        } catch (InputDeclinedException e) {
            // The caller declined what a step asked: the request cannot be answered as asked
            return new HandlerFailureResult(INVALID_PARAMS, buildJsonRpcError(idNode,
                    INVALID_PARAMS.getCode(), "Invalid params: " + e.getMessage()));
        } catch (OperationStepExecutor.StepFailedException e) {
            HandlerResult noToken = ResourcesReadHandler.tokenFailure(idNode,
                    "Prompt '" + name + "'", e);
            if (noToken != null) {
                return noToken;
            }
            CallerClaimMissingException missing = CallerClaimMissingException.find(e);
            if (missing != null) {
                return new HandlerFailureResult(INVALID_PARAMS, buildJsonRpcError(idNode,
                        INVALID_PARAMS.getCode(), "Invalid params: " + missing.getMessage()));
            }
            return new HandlerFailureResult(INTERNAL_ERROR, McpErrors.upstreamError(idNode,
                    "Step failed for prompt '" + name + "'", e));
        } catch (IllegalArgumentException e) {
            HandlerResult noToken = ResourcesReadHandler.tokenFailure(idNode,
                    "Prompt '" + name + "'", e);
            if (noToken != null) {
                return noToken;
            }
            Context.getCurrentLogger().log(Level.SEVERE, "Error handling prompts/get", e);
            return new HandlerFailureResult(INVALID_PARAMS, buildJsonRpcError(idNode, INVALID_PARAMS.getCode(), "Invalid params: " + e.getMessage()));
        } catch (Exception e) {
            Throwable cause = e instanceof RenderFailure ? e.getCause() : e;
            if (cause instanceof PromptHandler.EmbeddedResourceException embedded) {
                return embeddedResourceFailure(idNode, embedded);
            }
            HandlerResult noToken = ResourcesReadHandler.tokenFailure(idNode,
                    "Prompt '" + name + "'", cause);
            if (noToken != null) {
                return noToken;
            }
            CallerClaimMissingException missing = CallerClaimMissingException.find(cause);
            if (missing != null) {
                return new HandlerFailureResult(INVALID_PARAMS, buildJsonRpcError(idNode,
                        INVALID_PARAMS.getCode(), "Invalid params: " + missing.getMessage()));
            }
            return new HandlerFailureResult(INTERNAL_ERROR,
                    McpErrors.internalError(idNode, "Error handling prompts/get", cause));
        }
    }

    /**
     * Runs the prompt's steps, if any ({@link PromptSteps}), then renders its messages with the
     * caller's arguments and what the steps produced, as a {@code GetPromptResult}.
     *
     * @throws io.ikanos.engine.execution.InputRequiredException when a step asks for input
     */
    ObjectNode renderPrompt(String name, Map<String, Object> arguments) throws Exception {
        PromptHandler prompts = adapter.getPromptHandler();
        io.ikanos.spec.exposes.mcp.McpServerPromptSpec spec = prompts.find(name);
        if (spec != null && spec.getCall() != null) {
            // A consumed MCP prompt: its messages, as the upstream gave them
            ObjectNode result = MAPPER.createObjectNode();
            result.set("messages", promptSteps().get(spec, arguments).deepCopy());
            result.put(McpResultType.FIELD, McpResultType.COMPLETE.wireValue());
            return result;
        }
        Map<String, Object> values = promptSteps().run(prompts.find(name), arguments);
        List<PromptHandler.RenderedMessage> messages = prompts.render(name, values);

        ObjectNode result = MAPPER.createObjectNode();
        ArrayNode messagesArray = result.putArray("messages");
        for (PromptHandler.RenderedMessage msg : messages) {
            ObjectNode msgNode = MAPPER.createObjectNode();
            msgNode.put("role", msg.role);
            writeContent(msgNode.putObject("content"), msg);
            messagesArray.add(msgNode);
        }

        result.put(McpResultType.FIELD, McpResultType.COMPLETE.wireValue());
        return result;
    }

    private PromptSteps promptSteps() {
        PromptSteps steps = promptSteps;
        if (steps == null) {
            // Two first calls at once may each make one: they are equivalent
            steps = new PromptSteps(adapter.getCapability(),
                    adapter.getMcpServerSpec().getNamespace());
            promptSteps = steps;
        }
        return steps;
    }

    /** Carries a checked render failure through the round, unwrapped by {@link #handle}. */
    private static final class RenderFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;

        RenderFailure(Exception cause) {
            super(cause);
        }
    }

    @Override
    protected boolean bindsToToken(String name) {
        return adapter.bindsPromptToToken(name);
    }

    @Override
    protected boolean mayAsk(String name) {
        return !askModes(name).isEmpty();
    }

    @Override
    protected Set<String> askModes(String name) {
        return adapter.promptElicitationModes(name);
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
