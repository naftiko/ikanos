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
import io.ikanos.engine.exposes.mcp.McpAppsMetadata;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.McpToolJson;
import io.ikanos.engine.exposes.mcp.model.HandlerSuccessResult;
import io.ikanos.engine.exposes.mcp.model.HandlerResult;
import io.ikanos.engine.exposes.mcp.model.McpHeader;
import io.ikanos.engine.exposes.mcp.model.McpRequestContext;
import io.ikanos.engine.exposes.mcp.model.RequestClientCapabilities;
import io.ikanos.engine.exposes.mcp.search.ToolSearchCatalog;
import io.ikanos.engine.exposes.mcp.search.ToolSearchMode;
import io.ikanos.engine.exposes.mcp.processor.DispatchPostProcessor;
import io.ikanos.engine.exposes.mcp.processor.DispatchPreProcessor;
import io.ikanos.engine.exposes.mcp.model.McpResultType;
import io.modelcontextprotocol.spec.McpSchema;

import java.util.List;
import java.util.Map;

/**
 * The tools/list handler.
 */
public class ToolsListHandler extends McpCallHandler {

    public static final String METHOD_NAME = "tools/list";

    public ToolsListHandler(McpServerAdapter adapter,
                            List<McpHeader> requiredHeaders,
                            List<DispatchPreProcessor> preProcessors,
                            List<DispatchPostProcessor> postProcessors) {
        super(adapter, requiredHeaders, preProcessors, postProcessors);
    }

    @Override
    public HandlerResult handle(JsonNode requestBody) {
        return handle(requestBody, McpRequestContext.of(adapter.getToolSearchCatalog()));
    }

    /**
     * Lists the tools in authored order, keeping only those that carry one of the context's tags
     * when the request sets a tag filter. The filter limits discovery, not access: a tool left
     * out here can still be called by name.
     *
     * <p>In deferred mode, the list is the two meta-tools, never filtered, followed by the pinned
     * tools. For a given client it never changes between requests (it varies only with the client's
     * capabilities, below), so it stays in the client's cached prompt prefix; the model finds the
     * other tools with the search meta-tool.</p>
     *
     * <p>An app-only tool (MCP Apps {@code visibility} without {@code model}) is listed only to a
     * client whose request declares the {@code io.modelcontextprotocol/ui} extension: a client
     * that renders no views would show it to its model, which is not meant to call it. Only the
     * listing is filtered: {@code tools/call} serves an app-only tool to any caller, as the host,
     * not the server, decides who may call it. As both variants of the list depend on the client,
     * an adapter with an app-only tool answers with {@code cacheScope: private}, whatever the
     * adapter declares.</p>
     *
     * <p>A tool that takes a file ({@code type: file}) is left out for a request that does not
     * declare the files extension, as the draft recommends: such a client could not fill its file
     * argument. For the same reason as app-only tools, an adapter with a tool that takes a file
     * answers with {@code cacheScope: private}, whatever the adapter declares.</p>
     */
    @Override
    public HandlerResult handle(JsonNode requestBody, McpRequestContext context) {
        ObjectNode result = MAPPER.createObjectNode();
        ArrayNode toolsArray = result.putArray("tools");
        Map<String, String> labels = adapter.getToolLabels();
        Map<String, List<String>> tags = adapter.getToolTags();
        ToolSearchCatalog catalog = adapter.getToolSearchCatalog();

        boolean rendersViews = McpAppsMetadata.rendersViews(
                RequestClientCapabilities.from(requestBody.get("params")));

        List<McpSchema.Tool> listed = adapter.getTools();
        io.ikanos.engine.exposes.mcp.codemode.CodeMode codeMode = adapter.getCodeMode();
        if (codeMode != null) {
            // Code mode: its meta-tools first; in code mode only, they are the whole list
            for (McpSchema.Tool metaTool : codeMode.metaTools()) {
                toolsArray.add(McpToolJson.write(metaTool, labels, MAPPER));
            }
            if (codeMode.isCodeOnly()) {
                listed = List.of();
            }
        } else if (context.mode() == ToolSearchMode.DEFERRED) {
            for (McpSchema.Tool metaTool : catalog.metaTools()) {
                toolsArray.add(McpToolJson.write(metaTool, labels, MAPPER));
            }
            listed = catalog.pinnedTools();
        }
        // Files extension (experimental): a tool that takes a file is listed only to a client
        // that declares the extension, which can fill its file object
        boolean files = RequestClientCapabilities.from(requestBody.path("params"))
                .supportsFiles();
        for (McpSchema.Tool tool : listed) {
            if (!rendersViews && McpAppsMetadata.isAppOnly(tool)) {
                continue;
            }
            if (!files && adapter.takesFiles(tool.name())) {
                continue;
            }
            if (context.acceptsTags(tags.getOrDefault(tool.name(), List.of()))) {
                toolsArray.add(McpToolJson.write(tool, labels, MAPPER));
            }
        }

        if (adapter.getTools().stream().anyMatch(tool -> McpAppsMetadata.isAppOnly(tool)
                || adapter.takesFiles(tool.name()))) {
            // The list depends on the client (its ui and files extensions): a shared cache must
            // not hand one client's list to another. CacheDataAppender keeps a scope the result
            // already carries.
            result.put("cacheScope", "private");
        }

        result.put(McpResultType.FIELD, McpResultType.COMPLETE.wireValue());
        return new HandlerSuccessResult(result);
    }

    @Override
    public String getMethodName() {
        return METHOD_NAME;
    }
}
