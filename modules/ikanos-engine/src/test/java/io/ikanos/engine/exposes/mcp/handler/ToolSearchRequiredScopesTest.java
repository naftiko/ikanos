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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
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
import io.ikanos.spec.exposes.AuthorizationSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Each search result names the scopes a call of the tool requires (#1296), taken from the
 * requirement the HTTP transport enforces on that call: the tool's {@code authorization}, else
 * the adapter's. A tool that requires no scope carries no {@code requiredScopes}.
 */
class ToolSearchRequiredScopesTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final McpRequestContext DEFERRED =
            new McpRequestContext(Set.of(), ToolSearchMode.DEFERRED);
    private static final String CATALOG = "src/test/resources/mcp/mcp-tool-catalog-capability.yaml";

    private static final String PROTECTED = """
            ikanos: "%s"
            info:
              display: Protected search
              description: Tool search under OAuth 2.1 authorization
            capability:
              exposes:
              - type: mcp
                address: localhost
                port: 9131
                namespace: records
                description: Record tools behind OAuth 2.1
                authentication:
                  type: oauth2
                  authorizationServerUri: https://idp.example.org
                  resource: https://app.example.org/mcp
                  scopes: [records.read, records.write, records.admin]
                authorization:
                  scopes: [records.read]
                tools:
                - name: update-record
                  description: Update a record
                  hints:
                    readOnly: true
                  authorization:
                    scopes: [records.write, records.admin]
                  outputParameters:
                  - type: string
                    value: updated
                - name: read-record
                  description: Read a record
                  hints:
                    readOnly: true
                  outputParameters:
                  - type: string
                    value: record
                - name: audit-record
                  description: Audit a record
                  hints:
                    readOnly: true
                  authorization:
                    claims:
                      roles: [auditor]
                  outputParameters:
                  - type: string
                    value: audited
              consumes: []
            """.formatted(VersionHelper.getSchemaVersion());

    @Test
    void searchToolsShouldListTheScopesTheToolDeclares() throws Exception {
        JsonNode tool = searchProtected("update-record");

        assertEquals("[\"records.write\",\"records.admin\"]",
                tool.path(ToolsCallHandler.REQUIRED_SCOPES).toString(), tool.toString());
    }

    @Test
    void searchToolsShouldListTheAdapterScopesForAToolWithoutItsOwnAuthorization()
            throws Exception {
        JsonNode tool = searchProtected("read-record");

        assertEquals("[\"records.read\"]", tool.path(ToolsCallHandler.REQUIRED_SCOPES).toString(),
                tool.toString());
    }

    @Test
    void searchToolsShouldLeaveRequiredScopesOutForAToolThatRequiresClaimsOnly()
            throws Exception {
        JsonNode tool = searchProtected("audit-record");

        assertFalse(tool.has(ToolsCallHandler.REQUIRED_SCOPES), tool.toString());
    }

    @Test
    void searchToolsShouldLeaveRequiredScopesOutWhenNothingRequiresAuthorization()
            throws Exception {
        IkanosSpec spec =
                IkanosMappers.lenientYaml().readValue(new File(CATALOG), IkanosSpec.class);
        McpServerAdapter adapter =
                (McpServerAdapter) new Capability(spec).getServerAdapters().getFirst();
        List<String> names = adapter.getToolSearchCatalog().searchableTools().stream()
                .map(tool -> tool.name()).toList();

        JsonNode tools = search(adapter, names);

        assertEquals(names.size(), tools.size(), tools.toString());
        for (JsonNode tool : tools) {
            assertFalse(tool.has(ToolsCallHandler.REQUIRED_SCOPES), tool.toString());
        }
    }

    @Test
    void requiredScopesShouldBeTheScopesTheCallIsCheckedAgainst() throws Exception {
        // Enforcement is unchanged: the advertised scopes are those of the requirement the HTTP
        // transport checks on a tools/call of the same tool.
        McpServerAdapter adapter = protectedAdapter();
        ToolsCallHandler handler = new ToolsCallHandler(adapter, List.of(), List.of(), List.of());

        for (String name : List.of("update-record", "read-record", "audit-record")) {
            AuthorizationSpec enforced = adapter.requirementFor(name);
            assertEquals(enforced.getScopes(), handler.requiredScopes(name), name);
        }
    }

    @Test
    void searchToolOutputSchemaShouldDescribeRequiredScopes() throws Exception {
        ToolSearchCatalog catalog = protectedAdapter().getToolSearchCatalog();

        String schema = JSON.writeValueAsString(catalog.metaTools().getFirst().outputSchema());

        assertTrue(schema.contains(ToolsCallHandler.REQUIRED_SCOPES), schema);
    }

    private JsonNode searchProtected(String name) throws Exception {
        JsonNode tools = search(protectedAdapter(), List.of(name));
        assertEquals(1, tools.size(), tools.toString());
        return tools.get(0);
    }

    private static McpServerAdapter protectedAdapter() throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(PROTECTED, IkanosSpec.class);
        return (McpServerAdapter) new Capability(spec).getServerAdapters().getFirst();
    }

    /** Runs the search meta-tool on a catalog whose index returns {@code names}. */
    private static JsonNode search(McpServerAdapter adapter, List<String> names) {
        McpServerSpec serverSpec = adapter.getMcpServerSpec();
        ToolSearchIndexFactory factory = new ToolSearchIndexFactory() {
            @Override
            public String type() {
                return "fixed";
            }

            @Override
            public ToolSearchIndex create(List<ToolSearchDocument> documents) {
                return query -> new ArrayList<>(names);
            }
        };
        ToolSearchCatalog catalog = new ToolSearchCatalog(serverSpec, adapter.getTools(),
                adapter.getToolLabels(), adapter.getToolTags(), Optional.of(factory));
        ToolsCallHandler handler = new ToolsCallHandler(adapter, List.of(), List.of(), List.of());

        JsonNode result = handler.searchTools(catalog,
                JSON.createObjectNode().put("query", "record").put("limit", 50), DEFERRED);

        assertFalse(result.path("isError").asBoolean(), result.toString());
        return result.path("structuredContent").path("tools");
    }
}
