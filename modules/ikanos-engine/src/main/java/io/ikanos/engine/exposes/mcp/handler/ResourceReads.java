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

import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.INTERNAL_ERROR;
import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.INVALID_PARAMS;
import static io.ikanos.engine.util.JsonRpcResponseBuilder.buildJsonRpcError;

import io.ikanos.engine.exposes.mcp.EmbeddedResourceDeniedException;
import io.ikanos.engine.exposes.mcp.McpErrors;
import io.ikanos.engine.exposes.mcp.ResourceHandler;
import io.ikanos.engine.exposes.mcp.ResourceNotFoundException;
import io.ikanos.engine.exposes.mcp.model.HandlerFailureResult;
import io.ikanos.engine.exposes.mcp.model.HandlerResult;
import io.ikanos.engine.util.CallerClaimMissingException;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.engine.util.OutputSelectionException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * What {@code resources/read} and {@code prompts/get} (for a resource a prompt message embeds)
 * share about reading a resource: the JSON of a content item, and the errors a failed read
 * answers, so both report a failure of the same resource the same way.
 */
final class ResourceReads {

    private ResourceReads() {}

    /**
     * Write a content item as an MCP {@code TextResourceContents} or
     * {@code BlobResourceContents}: {@code uri}, {@code mimeType}, {@code text} or {@code blob},
     * and {@code _meta} when the resource declares any.
     */
    static ObjectNode contentNode(ObjectMapper mapper, ResourceHandler.ResourceContent c) {
        ObjectNode contentNode = mapper.createObjectNode();
        contentNode.put("uri", c.uri);
        if (c.mimeType != null) {
            contentNode.put("mimeType", c.mimeType);
        }
        if (c.blob != null) {
            contentNode.put("blob", c.blob);
        } else {
            contentNode.put("text", c.text != null ? c.text : "");
        }
        if (c.meta != null) {
            contentNode.set("_meta", mapper.valueToTree(c.meta));
        }
        return contentNode;
    }

    /**
     * The error a read of {@code uri} that failed with {@code error} answers, or {@code null}
     * when the failure is none of the known ones (the caller then answers its own default):
     * <ul>
     *   <li>a consumed {@code oauth2} adapter that could not get a token (#260), or an upstream
     *       MCP server that refused it for a missing scope (#1220): neither the caller's params
     *       nor the upstream are at fault;</li>
     *   <li>a claim the caller's token does not carry (#998): invalid params;</li>
     *   <li>a {@code select: single} output that matched nothing (#1104): invalid params, as for
     *       an unknown resource. Several matches are the data's fault, not the caller's: the
     *       caller answers its own default;</li>
     *   <li>a failed step or upstream call: an upstream error.</li>
     * </ul>
     */
    static HandlerResult failure(JsonNode idNode, String uri, Throwable error) {
        HandlerResult noToken = ResourcesReadHandler.tokenFailure(idNode,
                "Resource '" + uri + "'", error);
        if (noToken != null) {
            return noToken;
        }
        CallerClaimMissingException missing = CallerClaimMissingException.find(error);
        if (missing != null) {
            return new HandlerFailureResult(INVALID_PARAMS, buildJsonRpcError(idNode,
                    INVALID_PARAMS.getCode(), "Invalid params: " + missing.getMessage()));
        }
        if (error instanceof EmbeddedResourceDeniedException denied) {
            return new HandlerFailureResult(INVALID_PARAMS, buildJsonRpcError(idNode,
                    INVALID_PARAMS.getCode(), "Invalid params: " + denied.getMessage()));
        }
        if (error instanceof ResourceNotFoundException notFound) {
            // SEP-2164: the requested URI goes in data.uri
            return new HandlerFailureResult(INVALID_PARAMS, McpErrors.resourceNotFound(idNode, notFound));
        }
        if (error instanceof OutputSelectionException selection && selection.getMatches() == 0) {
            return new HandlerFailureResult(INVALID_PARAMS, buildJsonRpcError(idNode,
                    INVALID_PARAMS.getCode(), "Invalid params: " + selection.getMessage()));
        }
        if (error instanceof OperationStepExecutor.StepFailedException) {
            return new HandlerFailureResult(INTERNAL_ERROR, McpErrors.upstreamError(idNode,
                    "Step failed for resource '" + uri + "'", error));
        }
        return null;
    }
}
