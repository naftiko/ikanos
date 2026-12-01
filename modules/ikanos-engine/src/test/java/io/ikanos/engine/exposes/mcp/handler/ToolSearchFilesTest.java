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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.model.McpRequestContext;
import io.ikanos.engine.exposes.mcp.search.ToolSearchCatalog;
import io.ikanos.engine.exposes.mcp.search.ToolSearchDocument;
import io.ikanos.engine.exposes.mcp.search.ToolSearchIndex;
import io.ikanos.engine.exposes.mcp.search.ToolSearchIndexFactory;
import io.ikanos.engine.exposes.mcp.search.ToolSearchMode;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * In deferred mode, the search meta-tool leaves out the tools that take a file for a request that
 * does not declare the files extension, as {@code tools/list} does.
 */
class ToolSearchFilesTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final McpRequestContext DEFERRED =
            new McpRequestContext(Set.of(), ToolSearchMode.DEFERRED);

    private McpServerAdapter adapter;
    private ToolsCallHandler handler;
    private ToolSearchCatalog catalog;

    @BeforeEach
    void setUp() throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue("""
                ikanos: "%s"
                capability:
                  exposes:
                  - type: mcp
                    port: 0
                    namespace: documents-mcp
                    description: Documents.
                    files: {}
                    tools:
                      import-report:
                        description: Import a report.
                        hints:
                          readOnly: true
                          destructive: false
                        inputParameters:
                          report:
                            type: file
                            description: The report.
                        outputParameters:
                          status:
                            type: string
                            value: imported
                      ping:
                        description: Check that the server answers.
                        hints:
                          readOnly: true
                          destructive: false
                        outputParameters:
                          status:
                            type: string
                            value: pong
                """.formatted(VersionHelper.getSchemaVersion()), IkanosSpec.class);
        McpServerSpec serverSpec = (McpServerSpec) spec.getCapability().getExposes().getFirst();
        adapter = (McpServerAdapter) new Capability(spec).getServerAdapters().getFirst();
        handler = new ToolsCallHandler(adapter, List.of(), List.of(), List.of());
        ToolSearchIndexFactory everything = new ToolSearchIndexFactory() {
            @Override
            public String type() {
                return "everything";
            }

            @Override
            public ToolSearchIndex create(List<ToolSearchDocument> documents) {
                // Ranks the tool that takes a file first and honours the limit, as an index does
                return query -> List.of("import-report", "ping").subList(0,
                        Math.min(query.limit(), 2));
            }
        };
        catalog = new ToolSearchCatalog(serverSpec, adapter.getTools(), adapter.getToolLabels(),
                adapter.getToolTags(), Optional.of(everything));
    }

    private List<String> found(boolean files) {
        return found(files, JSON.createObjectNode().put("query", "report"));
    }

    private List<String> found(boolean files, ObjectNode arguments) {
        ObjectNode result = handler.searchTools(catalog, arguments, DEFERRED, files);
        List<String> names = new ArrayList<>();
        for (JsonNode tool : result.path("structuredContent").path("tools")) {
            names.add(tool.path("name").asString());
        }
        return names;
    }

    @Test
    void searchShouldLeaveOutAToolThatTakesAFileWhenTheRequestDoesNotDeclareFiles() {
        assertEquals(List.of("ping"), found(false));
    }

    @Test
    void searchShouldFindAToolThatTakesAFileWhenTheRequestDeclaresFiles() {
        assertEquals(List.of("import-report", "ping"), found(true));
    }

    @Test
    void searchShouldApplyTheLimitAfterLeavingOutTheToolsThatTakeAFile() {
        // The best match takes a file: a limit of 1 must still return the next tool, not nothing
        ObjectNode arguments = JSON.createObjectNode().put("query", "report").put("limit", 1);

        assertEquals(List.of("ping"), found(false, arguments));
        assertEquals(List.of("import-report"), found(true, arguments));
    }
}
