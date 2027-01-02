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
import io.ikanos.engine.exposes.mcp.model.HandlerSuccessResult;
import io.ikanos.engine.exposes.mcp.model.HandlerResult;
import io.ikanos.engine.exposes.mcp.model.McpHeader;
import io.ikanos.engine.exposes.mcp.processor.DispatchPostProcessor;
import io.ikanos.engine.exposes.mcp.processor.DispatchPreProcessor;
import io.ikanos.spec.exposes.mcp.McpServerResourceSpec;
import io.ikanos.engine.exposes.mcp.model.McpResultType;

import java.util.List;
import java.util.Map;

/**
 * The resources/templates/list handler.
 */
public class ResourcesTemplatesListHandler extends McpCallHandler {

    public static final String METHOD_NAME = "resources/templates/list";

    public ResourcesTemplatesListHandler(McpServerAdapter adapter, List<McpHeader> requiredHeaders, List<DispatchPreProcessor> preProcessors, List<DispatchPostProcessor> postProcessors) {
        super(adapter, requiredHeaders, preProcessors, postProcessors);
    }

    @Override
    public HandlerResult handle(JsonNode requestBody) {
        ObjectNode result = MAPPER.createObjectNode();
        ArrayNode templatesArray = result.putArray("resourceTemplates");

        for (McpServerResourceSpec spec : adapter.getResourceHandler().listTemplates()) {
            ObjectNode node = MAPPER.createObjectNode();
            node.put("uriTemplate", spec.getUri());
            node.put("name", spec.getName());
            if (spec.getTitle() != null) {
                node.put("title", spec.getTitle());
            }
            if (spec.getDescription() != null) {
                node.put("description", spec.getDescription());
            }
            if (spec.getMimeType() != null) {
                node.put("mimeType", spec.getMimeType());
            }
            // The resource's meta (#1290), as resources/list and resources/read carry it
            Map<String, Object> meta = McpAppsMetadata.resourceMeta(spec.getMeta());
            if (meta != null) {
                node.set("_meta", MAPPER.valueToTree(meta));
            }
            templatesArray.add(node);
        }

        result.put(McpResultType.FIELD, McpResultType.COMPLETE.wireValue());
        return new HandlerSuccessResult(result);
    }

    @Override
    public String getMethodName() {
        return METHOD_NAME;
    }
}
