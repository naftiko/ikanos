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
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.engine.consumes.Freshness;
import io.ikanos.engine.consumes.mcp.InsufficientScopeException;
import io.ikanos.engine.consumes.oauth2.TokenUnavailableException;
import io.ikanos.engine.exposes.mcp.McpErrors;
import io.ikanos.engine.exposes.mcp.McpResponseCache;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.ResourceHandler;
import io.ikanos.engine.exposes.mcp.model.HandlerFailureResult;
import io.ikanos.engine.exposes.mcp.model.HandlerResult;
import io.ikanos.engine.exposes.mcp.model.HandlerSuccessResult;
import io.ikanos.engine.exposes.mcp.model.McpHeader;
import io.ikanos.engine.exposes.mcp.processor.CacheHints;
import io.ikanos.engine.exposes.mcp.processor.DispatchPostProcessor;
import io.ikanos.engine.exposes.mcp.processor.DispatchPreProcessor;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.engine.exposes.mcp.model.McpResultType;
import org.restlet.Context;

import java.util.List;
import java.util.Optional;
import java.util.logging.Level;

import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.INTERNAL_ERROR;
import static io.ikanos.engine.exposes.mcp.model.JsonRpcError.INVALID_PARAMS;
import static io.ikanos.engine.util.JsonRpcResponseBuilder.buildJsonRpcError;

/**
 * The resources/read handler.
 */
public class ResourcesReadHandler extends McpCallHandler {

    public static final String METHOD_NAME = "resources/read";

    public ResourcesReadHandler(McpServerAdapter adapter, List<McpHeader> requiredHeaders, List<DispatchPreProcessor> preProcessors, List<DispatchPostProcessor> postProcessors) {
        super(adapter, requiredHeaders, preProcessors, postProcessors);
    }

    @Override
    public HandlerResult handle(JsonNode requestBody) {
        JsonNode idNode = requestBody.get("id");
        JsonNode params = requestBody.get("params");

        if (params == null) {
            return new HandlerFailureResult(INVALID_PARAMS, buildJsonRpcError(idNode, INVALID_PARAMS.getCode(), "Invalid params: missing params"));
        }
        String uri = params.path("uri").asString("");
        if (uri.isEmpty()) {
            return new HandlerFailureResult(INVALID_PARAMS, buildJsonRpcError(idNode, INVALID_PARAMS.getCode(), "Invalid params: uri is required"));
        }

        try {
            // Response cache: behind the authorization check, which ran for this request
            String cacheKey = cacheKey(params, uri);
            if (cacheKey != null) {
                Optional<ObjectNode> kept = adapter.getResponseCache().get(cacheKey);
                if (kept.isPresent()) {
                    return new HandlerSuccessResult(kept.get());
                }
            }
            // A resource with steps may ask for input: multi round-trip, as for tools
            HandlerResult outcome = inRounds(idNode, params, "Resource '" + uri + "'", uri, null,
                    () -> {
                        try {
                            return readResource(uri);
                        } catch (RuntimeException e) {
                            throw e;
                        } catch (Exception e) {
                            throw new ReadFailure(e);
                        }
                    });
            if (outcome instanceof HandlerSuccessResult success
                    && isInteractive(params, success.result())) {
                // The content depends on what this caller answered, which the URI does not carry,
                // and a requestState is bound to its caller: neither may be reused
                CacheHints.UNCACHEABLE.writeTo(success.result());
            } else if (cacheKey != null && outcome instanceof HandlerSuccessResult success
                    && McpResultType.COMPLETE.wireValue().equals(
                            success.result().path(McpResultType.FIELD).asString(""))) {
                adapter.getResponseCache().put(cacheKey, success.result(),
                        adapter.resourceCacheTtl(uri));
            }
            return outcome;
        } catch (OperationStepExecutor.StepFailedException e) {
            // An upstream error, unless a token, a scope or a caller claim (#998) is at fault
            return ResourceReads.failure(idNode, uri, e);
        } catch (IllegalArgumentException e) {
            HandlerResult known = ResourceReads.failure(idNode, uri, e);
            if (known != null) {
                return known;
            }
            Context.getCurrentLogger().log(Level.SEVERE, "Error handling resources/read", e);
            return new HandlerFailureResult(INVALID_PARAMS, buildJsonRpcError(idNode, INVALID_PARAMS.getCode(), "Invalid params: " + e.getMessage()));
        } catch (Exception e) {
            Throwable cause = e instanceof ReadFailure ? e.getCause() : e;
            HandlerResult known = ResourceReads.failure(idNode, uri, cause);
            if (known != null) {
                return known;
            }
            return new HandlerFailureResult(INTERNAL_ERROR,
                    McpErrors.internalError(idNode, "Error handling resources/read", cause));
        }
    }

    /**
     * The error of a run whose consumed {@code oauth2} adapter could not get an access token, or
     * lacks a scope, for the entry {@code label} names; {@code null} when that is not why it
     * failed. Shared with {@code prompts/get} (#1307).
     */
    static HandlerResult tokenFailure(JsonNode idNode, String label, Throwable error) {
        InsufficientScopeException insufficient = InsufficientScopeException.find(error);
        if (insufficient != null) {
            return new HandlerFailureResult(INTERNAL_ERROR, McpErrors.insufficientScope(idNode,
                    label, insufficient));
        }
        TokenUnavailableException unavailable = TokenUnavailableException.find(error);
        return unavailable == null ? null : new HandlerFailureResult(INTERNAL_ERROR,
                McpErrors.tokenUnavailable(idNode, label, unavailable));
    }

    /**
     * The response cache key of a read of {@code uri} by the current caller, or {@code null}
     * when it is not served from the cache nor kept in it: the resource declares no
     * {@code cache}, may ask its caller, or the read carries answers ({@code requestState},
     * {@code inputResponses}). A skill is never cached.
     */
    String cacheKey(JsonNode params, String uri) {
        McpResponseCache cache = adapter.getResponseCache();
        if (cache == null || params.hasNonNull("requestState") || params.has("inputResponses")
                || adapter.servesSkill(uri) || adapter.resourceCacheTtl(uri) == null
                || mayAsk(uri) || !askModes(uri).isEmpty()) {
            return null;
        }
        return cache.keyFor(METHOD_NAME, uri, null);
    }

    /** Whether this read asks for input, or completes with answers the caller gave. */
    private static boolean isInteractive(JsonNode params, ObjectNode result) {
        return !params.path("requestState").asString("").isEmpty()
                || McpResultType.INPUT_REQUIRED.wireValue()
                        .equals(result.path(McpResultType.FIELD).asString(""));
    }

    /** Reads a resource and returns its {@code ReadResourceResult}. */
    private ObjectNode readResource(String uri) throws Exception {
        // skill:// URIs are reserved for skills (SEP-2640) and served from their snapshot
        boolean skill = adapter.servesSkill(uri);
        List<ResourceHandler.ResourceContent> contents = skill
                ? List.of(adapter.getSkillHandler().read(uri))
                : adapter.getResourceHandler().read(uri);
        ObjectNode result = MAPPER.createObjectNode();
        if (!skill) {
            // A resource's own hints override the adapter's, which CacheDataAppender adds;
            // with ttlFromUpstream, the upstream's caching headers set the TTL (#1019)
            Freshness upstream = contents.isEmpty()
                    ? Freshness.UNKNOWN : contents.get(0).freshness;
            CacheHints.forRead(adapter.getMcpServerSpec(),
                    adapter.getResourceHandler().find(uri), upstream).writeTo(result);
        }
        ArrayNode contentsArray = result.putArray("contents");
        for (ResourceHandler.ResourceContent c : contents) {
            contentsArray.add(ResourceReads.contentNode(MAPPER, c));
        }
        result.put(McpResultType.FIELD, McpResultType.COMPLETE.wireValue());
        return result;
    }

    /** Carries a checked read failure through the round, unwrapped by {@link #handle}. */
    private static final class ReadFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;

        ReadFailure(Exception cause) {
            super(cause);
        }
    }

    @Override
    protected boolean bindsToToken(String uri) {
        return adapter.bindsResourceToToken(uri);
    }

    @Override
    protected boolean mayAsk(String uri) {
        return adapter.resourceMayElicit(uri);
    }

    @Override
    protected java.util.Set<String> askModes(String uri) {
        return adapter.resourceElicitationModes(uri);
    }

    @Override
    public String getMethodName() {
        return METHOD_NAME;
    }
}
