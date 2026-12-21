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
package io.ikanos.embedded.tck;

import java.util.List;
import java.util.Map;
import java.util.Set;
import io.ikanos.Capability;
import io.ikanos.approval.ToolHints;
import io.ikanos.embedded.EmbeddedTool;
import io.ikanos.embedded.EmbeddedToolCatalog;
import io.ikanos.embedded.ToolOutcome;
import io.ikanos.spec.util.IkanosMappers;
import io.modelcontextprotocol.spec.McpSchema;
import tools.jackson.core.type.TypeReference;

/**
 * Runs the conformance cases against a plain-Java bridge over {@link EmbeddedToolCatalog}, the
 * smallest a framework could write, so the engine's own build proves the cases hold for the shared
 * layer before any framework runs them.
 */
class ReferenceBridgeConformanceTest extends EmbeddedBridgeConformanceTest {

    @Override
    protected EmbeddedBridge bridge(List<Capability> capabilities, Set<String> exposeNamespaces,
            String toolNamePrefix) {
        EmbeddedToolCatalog catalog = EmbeddedToolCatalog.builder()
                .capabilities(capabilities)
                .exposeNamespaces(exposeNamespaces)
                .toolNamePrefix(toolNamePrefix)
                .build();
        return over(catalog.tools());
    }

    @Override
    protected EmbeddedBridge codeModeBridge(List<EmbeddedTool> tools) {
        return over(tools);
    }

    private static EmbeddedBridge over(List<EmbeddedTool> tools) {
        return new EmbeddedBridge() {

            @Override
            public List<String> toolNames() {
                return tools.stream().map(EmbeddedTool::exposedName).toList();
            }

            @Override
            public String description(String exposedName) {
                return tool(exposedName).mcpTool().description();
            }

            @Override
            public ToolHints hints(String exposedName) {
                return tool(exposedName).hints();
            }

            @Override
            public BridgeResult call(String exposedName, String jsonArguments) {
                Map<String, Object> arguments = IkanosMappers.json().readValue(jsonArguments,
                        new TypeReference<Map<String, Object>>() {});
                ToolOutcome outcome = tool(exposedName).call(arguments);
                return switch (outcome) {
                    case ToolOutcome.Success success ->
                        new BridgeResult.Text(text(success.result()));
                    case ToolOutcome.VisibleError error ->
                        new BridgeResult.VisibleError(text(error.result()));
                    case ToolOutcome.Failure failure -> new BridgeResult.Failure(failure.message());
                };
            }

            private EmbeddedTool tool(String exposedName) {
                return tools.stream().filter(t -> t.exposedName().equals(exposedName)).findFirst()
                        .orElseThrow();
            }
        };
    }

    private static String text(McpSchema.CallToolResult result) {
        StringBuilder text = new StringBuilder();
        for (McpSchema.Content content : result.content()) {
            if (content instanceof McpSchema.TextContent textContent) {
                text.append(textContent.text());
            }
        }
        return text.toString();
    }
}
