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
package io.ikanos.engine.consumes.fake;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.util.JsonPathLimits;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.modelcontextprotocol.spec.McpSchema;
import tools.jackson.databind.JsonNode;

/**
 * The JSONPath limits of a capability, its control port's {@code management.jsonPath} (#1462),
 * through a whole capability: an MCP tool maps the ids of a list with a deep scan, and a flow
 * reads them from a step.
 */
class JsonPathLimitsAcceptanceTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    /** A tool and a flow that both read the three ids of the list, with a deep scan. */
    private static String yaml(String management) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: fake
                      namespace: shop
                      operations:
                        list-items:
                          outputParameters: []
                        list-projected:
                          outputParameters:
                            - name: ids
                              type: array
                              mapping: $..id
                      responses:
                        list-items: '{"items":[{"id":1},{"id":2},{"id":3}]}'
                        list-projected: '{"items":[{"id":1},{"id":2},{"id":3}]}'
                  aggregates:
                    - namespace: catalog
                      flows:
                        ids:
                          description: The ids of the items
                          steps:
                            - name: list
                              type: call
                              what: shop.list-items
                          mappings:
                            - target: ids
                              value: $.list..id
                          outputParameters:
                            ids:
                              type: array
                              items:
                                type: number
                        projected:
                          description: The ids of the items, projected by the operation
                          steps:
                            - name: list
                              type: call
                              what: shop.list-projected
                          mappings:
                            - target: ids
                              value: $.list.ids
                          outputParameters:
                            ids:
                              type: array
                              items:
                                type: number
                  exposes:
                    - type: mcp
                      address: localhost
                      port: 0
                      namespace: shop-mcp
                      description: Shop tools
                      tools:
                        item-ids:
                          description: The ids of the items
                          call: shop.list-items
                          outputParameters:
                            - type: array
                              mapping: $..id
                              items:
                                type: number
                        flow-ids:
                          description: The ids of the items, through a flow
                          ref: catalog.ids
                        projected-ids:
                          description: The ids of the items, projected by the operation
                          ref: catalog.projected
                """.formatted(IKANOS) + management;
    }

    private static String control(String jsonPath) {
        return """
                    - type: control
                      address: localhost
                      port: 0
                      management:
                        jsonPath:
                %s
                """.formatted(jsonPath);
    }

    private static Capability capability(String yaml) throws Exception {
        return new Capability(IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class));
    }

    private static McpSchema.CallToolResult call(Capability capability, String tool)
            throws Exception {
        McpServerAdapter mcp = (McpServerAdapter) capability.getServerAdapters().get(0);
        return mcp.getToolHandler().handleToolCall(tool, Map.of());
    }

    private static String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    @BeforeEach
    void setUp() {
        FakeClientAdapter.CALLS.clear();
    }

    @Test
    void aCapabilityWithoutJsonPathSettingsShouldRunWithinTheDefaults() throws Exception {
        Capability capability = capability(yaml(""));
        assertEquals(JsonPathLimits.DEFAULT, capability.getJsonPathLimits());

        McpSchema.CallToolResult result = call(capability, "item-ids");
        assertFalse(Boolean.TRUE.equals(result.isError()), String.valueOf(result));
        JsonNode ids = IkanosMappers.json().readTree(text(result));
        assertEquals(3, ids.size(), ids.toString());
    }

    @Test
    void aToolMappingShouldFailPastTheControlPortResultLimit() throws Exception {
        Capability capability = capability(yaml(control("          maxResults: 2")));
        assertEquals(new JsonPathLimits(JsonPathLimits.DEFAULT.maxNodes(), 2),
                capability.getJsonPathLimits());

        McpSchema.CallToolResult result = call(capability, "item-ids");
        assertTrue(Boolean.TRUE.equals(result.isError()), String.valueOf(result));
        assertTrue(text(result).contains("more than 2 values"), text(result));
    }

    @Test
    void aToolMappingShouldFailPastTheControlPortNodeLimit() throws Exception {
        McpSchema.CallToolResult result = call(capability(yaml(control(
                "          maxNodes: 3"))), "item-ids");
        assertTrue(Boolean.TRUE.equals(result.isError()), String.valueOf(result));
        assertTrue(text(result).contains("more than 3 nodes"), text(result));
    }

    @Test
    void aFlowStepMappingShouldFailPastTheControlPortResultLimit() throws Exception {
        McpSchema.CallToolResult result = call(capability(yaml(control(
                "          maxResults: 2"))), "flow-ids");
        assertTrue(Boolean.TRUE.equals(result.isError()), String.valueOf(result));
    }

    @Test
    void aFlowStepMappingShouldRunWithinRaisedLimits() throws Exception {
        McpSchema.CallToolResult result = call(capability(yaml(control(
                "          maxResults: 3"))), "flow-ids");
        assertFalse(Boolean.TRUE.equals(result.isError()), String.valueOf(result));
    }

    @Test
    void aConsumedOutputProjectionShouldRunWithinTheDefaultsAndFailPastTheResultLimit()
            throws Exception {
        McpSchema.CallToolResult within = call(capability(yaml("")), "projected-ids");
        assertFalse(Boolean.TRUE.equals(within.isError()), String.valueOf(within));
        assertTrue(text(within).contains("3"), text(within));

        McpSchema.CallToolResult past = call(capability(yaml(control(
                "          maxResults: 2"))), "projected-ids");
        assertTrue(Boolean.TRUE.equals(past.isError()), String.valueOf(past));
    }

    @Test
    void aCapabilityShouldFailToLoadALimitThatIsNotPositive() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> capability(yaml(control("          maxNodes: 0"))));
        assertTrue(error.getMessage().contains("management.jsonPath"), error.getMessage());
    }
}
