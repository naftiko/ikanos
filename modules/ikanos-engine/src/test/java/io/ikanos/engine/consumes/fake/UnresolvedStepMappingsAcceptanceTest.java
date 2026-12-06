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
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Method;
import org.restlet.data.Status;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.rest.ResourceRestlet;
import io.ikanos.engine.exposes.rest.RestServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.modelcontextprotocol.spec.McpSchema;
import tools.jackson.databind.JsonNode;

/**
 * A unit built from steps whose output mappings all resolve to nothing, because the steps that
 * produce them were skipped by their guard: it answers its declared output shape with every
 * parameter {@code null}, as a normal result, on an MCP tool and a REST operation, with inline
 * steps or through a {@code ref} to an aggregate flow.
 */
class UnresolvedStepMappingsAcceptanceTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    /** The steps, mappings and output parameters every unit below declares. */
    private static final String STEPS = """
            steps:
              - name: ship
                type: call
                what: registry.get-ship
              - name: crew
                type: call
                what: registry.get-crew
                onlyIf: ship.found
            mappings:
              - target: name
                value: $.crew.name
              - target: details
                value: $.crew.details
            outputParameters:
              name:
                type: string
              details:
                type: object
                properties:
                  size:
                    type: number
            """;

    private static String indent(String text, int spaces) {
        return text.indent(spaces).stripTrailing();
    }

    private static final String YAML = """
            ikanos: "%s"
            capability:
              consumes:
                - type: fake
                  namespace: registry
                  operations:
                    get-ship:
                      outputParameters: []
                    get-crew:
                      outputParameters: []
                  responses:
                    get-ship: '{"found":false}'
                    get-crew: '{"name":"Northern Star","details":{"size":12}}'
              aggregates:
                - namespace: fleet
                  flows:
                    ship-status:
                      description: Status of a ship and its crew
            %s
              exposes:
                - type: mcp
                  address: localhost
                  port: 0
                  namespace: fleet-mcp
                  description: Fleet tools
                  tools:
                    inline-status:
                      description: Status of a ship and its crew
            %s
                    ref-status:
                      description: Status of a ship and its crew
                      ref: fleet.ship-status
                - type: rest
                  address: localhost
                  port: 0
                  namespace: fleet-rest
                  resources:
                    - path: /inline
                      name: inline
                      operations:
                        - method: GET
                          name: inline-status
            %s
                    - path: /ref
                      name: ref
                      operations:
                        - method: GET
                          name: ref-status
                          ref: fleet.ship-status
            """;

    private Capability capability;

    @BeforeEach
    void setUp() throws Exception {
        FakeClientAdapter.CALLS.clear();
        capability = capability(STEPS);
    }

    private static Capability capability(String steps) throws Exception {
        String yaml = YAML.formatted(IKANOS, indent(steps, 10), indent(steps, 10),
                indent(steps, 14));
        return new Capability(IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class));
    }

    private static Map<String, Object> nullShape() {
        Map<String, Object> shape = new LinkedHashMap<>();
        shape.put("name", null);
        shape.put("details", null);
        return shape;
    }

    private void assertNullShapeTool(String tool) throws Exception {
        McpServerAdapter mcp = (McpServerAdapter) capability.getServerAdapters().get(0);
        McpSchema.CallToolResult result = mcp.getToolHandler().handleToolCall(tool, Map.of());

        assertFalse(Boolean.TRUE.equals(result.isError()), String.valueOf(result));
        assertEquals(nullShape(), result.structuredContent(), String.valueOf(result));
        assertEquals(1, result.content().size(), String.valueOf(result));
        JsonNode text = IkanosMappers.json().readTree(
                ((McpSchema.TextContent) result.content().get(0)).text());
        assertEquals(IkanosMappers.json().valueToTree(nullShape()), text);
        assertEquals(1, FakeClientAdapter.CALLS.size(), "the crew step is skipped");
    }

    private void assertNullShapeOperation(String path) throws Exception {
        RestServerAdapter adapter = (RestServerAdapter) capability.getServerAdapters().get(1);
        RestServerSpec spec = (RestServerSpec) adapter.getSpec();
        ResourceRestlet restlet = new ResourceRestlet(capability, spec,
                spec.getResources().values().stream()
                        .filter(r -> path.equals(r.getPath())).findFirst().orElseThrow());
        Request request = new Request(Method.GET, "http://localhost" + path);
        Response response = new Response(request);
        restlet.handle(request, response);

        assertEquals(Status.SUCCESS_OK, response.getStatus());
        assertNotNull(response.getEntity());
        assertEquals(IkanosMappers.json().valueToTree(nullShape()),
                IkanosMappers.json().readTree(response.getEntity().getText()));
        assertEquals(1, FakeClientAdapter.CALLS.size(), "the crew step is skipped");
    }

    /**
     * The same unit, whose run ends before the crew step, no longer guarded, when the ship is
     * not found.
     */
    private static final String ENDS_BEFORE_THE_CREW = STEPS.replace("""
                onlyIf: ship.found
            """, "").replace("""
              - name: crew
            """, """
              - name: unknown
                type: end
                onlyIf: "ship.found == false"
              - name: crew
            """);

    @Test
    void aToolWhoseRunEndsBeforeAnyMappedStepShouldAnswerItsShapeWithNulls()
            throws Exception {
        capability = capability(ENDS_BEFORE_THE_CREW);

        assertNullShapeTool("inline-status");
        FakeClientAdapter.CALLS.clear();
        assertNullShapeTool("ref-status");
        FakeClientAdapter.CALLS.clear();
        assertNullShapeOperation("/inline");
        FakeClientAdapter.CALLS.clear();
        assertNullShapeOperation("/ref");
    }

    /**
     * The same unit, whose crew is read by a choice path when the ship is found, and whose other
     * path ends the flow.
     */
    private static final String CHOICE_ENDS_THE_FLOW = STEPS.replace("""
              - name: crew
                type: call
                what: registry.get-crew
                onlyIf: ship.found
            """, """
              - name: crew
                type: choice
                if: ship.found
                then:
                  type: call
                  what: registry.get-crew
                else:
                  type: end
            """);

    @Test
    void aToolWhoseChoiceEndsTheFlowBeforeAnyMappedStepShouldAnswerItsShapeWithNulls()
            throws Exception {
        assertFalse(CHOICE_ENDS_THE_FLOW.equals(STEPS), "the choice replaces the crew step");
        capability = capability(CHOICE_ENDS_THE_FLOW);

        assertNullShapeTool("inline-status");
        FakeClientAdapter.CALLS.clear();
        assertNullShapeTool("ref-status");
        FakeClientAdapter.CALLS.clear();
        assertNullShapeOperation("/inline");
        FakeClientAdapter.CALLS.clear();
        assertNullShapeOperation("/ref");
    }

    @Test
    void aStepsToolWhoseMappingsAllResolveToNothingShouldAnswerItsShapeWithNulls()
            throws Exception {
        assertNullShapeTool("inline-status");
    }

    @Test
    void aToolOnAFlowWhoseMappingsAllResolveToNothingShouldAnswerItsShapeWithNulls()
            throws Exception {
        assertNullShapeTool("ref-status");
    }

    @Test
    void aStepsOperationWhoseMappingsAllResolveToNothingShouldAnswerItsShapeWithNulls()
            throws Exception {
        assertNullShapeOperation("/inline");
    }

    @Test
    void anOperationOnAFlowWhoseMappingsAllResolveToNothingShouldAnswerItsShapeWithNulls()
            throws Exception {
        assertNullShapeOperation("/ref");
    }
}
