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
package io.ikanos.spec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SpecificationVersion;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.IkanosMetaSchemaFactory;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;

/**
 * Static values (#1540): the {@code value} of an output parameter holds any JSON.
 */
class StaticValueSchemaValidationTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private static Schema schema;

    private static final String CONSUMES = """
            consumes:
              - type: "http"
                namespace: "registry"
                baseUri: "https://registry.example.test"
                resources:
                  ships:
                    path: "/ships"
                    operations:
                      get-ship:
                        method: "GET"
            """;

    private static final String MCP_REF = """
            exposes:
              - type: "mcp"
                namespace: "tools"
                port: 3001
                tools:
                  plan-voyage:
                    ref: "fleet.plan-voyage"
            """;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = StaticValueSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in, "schemas/ikanos-schema.json must be on the test classpath");
            schema = IkanosMetaSchemaFactory.getInstance(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(IkanosMappers.json().readTree(in));
        }
    }

    @Test
    void validateShouldAcceptTypedMockOutputsOnMcpTool() throws Exception {
        assertAccepted("""
                exposes:
                  - type: "mcp"
                    namespace: "tools"
                    port: 3001
                    tools:
                      get-ship:
                        description: "Get a ship."
                        outputParameters:
                          ship:
                            type: "object"
                            value: { imo: "{{imo}}", status: "active" }
                          tonnage: { type: "number", value: 51200 }
                          active: { type: "boolean", value: true }
                          ports:
                            type: "array"
                            value: ["NOOSL", "NLRTM"]
                """);
    }

    @Test
    void validateShouldAcceptTypedMockOutputsOnAggregateFlow() throws Exception {
        assertAccepted(MCP_REF + """
                aggregates:
                  - namespace: "fleet"
                    title: "Fleet"
                    flows:
                      plan-voyage:
                        description: "Plan a voyage."
                        outputParameters:
                          days: { type: "number", value: 3 }
                          legs:
                            type: "array"
                            value:
                              - { from: "NOOSL", to: "NLRTM" }
                              - { from: "NLRTM", to: "SGSIN" }
                """);
    }

    @Test
    void validateShouldAcceptTypedMockOutputsOnRestOperation() throws Exception {
        assertAccepted("""
                exposes:
                  - type: "rest"
                    namespace: "api"
                    port: 3002
                    resources:
                      ships:
                        path: "/ships"
                        operations:
                          get-ship:
                            method: "GET"
                            outputParameters:
                              crew:
                                type: "array"
                                value: [{ name: "Ana Silva" }, { name: "Joe Park" }]
                              specs:
                                type: "object"
                                properties:
                                  length: { type: "number", value: 229 }
                """);
    }

    @Test
    void validateShouldAcceptStaticObjectAndArrayInMappedOutputs() throws Exception {
        assertAccepted(CONSUMES + """
                exposes:
                  - type: "mcp"
                    namespace: "tools"
                    port: 3001
                    tools:
                      get-ship:
                        description: "Get a ship."
                        call: "registry.get-ship"
                        outputParameters:
                          - type: "object"
                            properties:
                              source: { type: "object", value: { name: "registry" } }
                              ports: { type: "array", value: ["NOOSL", "NLRTM"] }
                """);
    }

    @Test
    void validateShouldStillRejectAnObjectMockWithoutValue() throws Exception {
        List<Error> errors = schema.validate(document(MCP_REF + """
                aggregates:
                  - namespace: "fleet"
                    title: "Fleet"
                    flows:
                      plan-voyage:
                        description: "Plan a voyage."
                        outputParameters:
                          ship: { type: "object" }
                """));
        assertTrue(errors.stream().anyMatch(e -> String.valueOf(e.getInstanceLocation())
                .startsWith("$.capability.aggregates[0].flows.plan-voyage")),
                "a mock output needs its value; got: " + errors);
    }

    @Test
    void validateShouldAcceptAMockMcpResource() throws Exception {
        assertAccepted(mcpResource(""));
    }

    @Test
    void validateShouldRejectMockOutputsOnAnMcpResourceWithACall() throws Exception {
        List<Error> errors = schema.validate(document(mcpResource(
                "call: \"registry.get-ship\"\n")));
        assertTrue(errors.stream().anyMatch(e -> String.valueOf(e.getInstanceLocation())
                .startsWith("$.capability.exposes[0].resources.fleet-status")),
                "#1542: mock outputs belong to a resource with no call; got: " + errors);
    }

    private static String mcpResource(String extra) {
        return """
                exposes:
                  - type: "mcp"
                    namespace: "tools"
                    port: 3001
                    tools:
                      ping:
                        description: "Ping."
                        outputParameters:
                          ok: { type: "boolean", value: true }
                    resources:
                      fleet-status:
                        title: "Fleet status"
                        uri: "fleet://status"
                        description: "Status of the fleet."
                        outputParameters:
                          active: { type: "number", value: 12 }
                          ports: { type: "array", value: ["NOOSL"] }
                """ + extra.indent(8);
    }

    @Test
    void validateShouldAcceptStaticConsumedOutputs() throws Exception {
        assertAccepted("""
                consumes:
                  - type: "http"
                    namespace: "registry"
                    baseUri: "https://registry.example.test"
                    resources:
                      ships:
                        path: "/ships"
                        operations:
                          get-ship:
                            method: "GET"
                            outputParameters:
                              name: { type: "string", value: "Northern Star" }
                              imo: { type: "string", value: "{{imo}}" }
                              tonnage: { type: "number", value: 51200 }
                              crew:
                                type: "array"
                                value: [{ name: "Ana Silva", role: "master" }]
                exposes:
                  - type: "mcp"
                    namespace: "tools"
                    port: 3001
                    tools:
                      get-ship:
                        description: "Get a ship."
                        call: "registry.get-ship"
                """);
    }

    @Test
    void validateShouldRejectANullValueOnAConsumedOutput() throws Exception {
        // the engine reads a null value as no value: the operation would no longer be mocked
        List<Error> errors = schema.validate(document("""
                consumes:
                  - type: "http"
                    namespace: "registry"
                    baseUri: "https://registry.example.test"
                    resources:
                      ships:
                        path: "/ships"
                        operations:
                          get-ship:
                            method: "GET"
                            outputParameters:
                              name: { type: "string", value: "Northern Star" }
                              flag: { type: "string", value: null }
                exposes:
                  - type: "mcp"
                    namespace: "tools"
                    port: 3001
                    tools:
                      get-ship:
                        description: "Get a ship."
                        call: "registry.get-ship"
                """));
        assertTrue(errors.stream().anyMatch(e -> String.valueOf(e.getInstanceLocation())
                .startsWith("$.capability.consumes[0].resources.ships.operations.get-ship")),
                "a null value is no value; got: " + errors);
    }

    @Test
    void validateShouldRejectANullValueOnAMockOutput() throws Exception {
        List<Error> errors = schema.validate(document("""
                exposes:
                  - type: "mcp"
                    namespace: "tools"
                    port: 3001
                    tools:
                      get-ship:
                        description: "Get a ship."
                        outputParameters:
                          name: { type: "string", value: null }
                """));
        assertTrue(errors.stream().anyMatch(e -> String.valueOf(e.getInstanceLocation())
                .startsWith("$.capability.exposes[0].tools.get-ship")),
                "a null value is no value; got: " + errors);
    }

    @Test
    void deserializationShouldKeepTypedValuesThroughARoundTrip() throws Exception {
        OutputParameterSpec spec = IkanosMappers.yaml().readValue("""
                name: "legs"
                type: "array"
                value:
                  - { from: "NOOSL", days: 2, eu: true }
                """, OutputParameterSpec.class);
        String written = IkanosMappers.yaml().writeValueAsString(spec);
        OutputParameterSpec copy = IkanosMappers.yaml().readValue(written,
                OutputParameterSpec.class);

        assertEquals(IkanosMappers.json().readTree("[{\"from\":\"NOOSL\",\"days\":2,\"eu\":true}]"),
                copy.getValueNode(), "an import deep-copies through YAML and keeps the types");
    }

    static JsonNode document(String capabilityFields) throws Exception {
        return IkanosMappers.yaml().readTree("""
                ikanos: "%s"
                capability:
                %s""".formatted(IKANOS, capabilityFields.indent(2)));
    }

    static void assertAccepted(String capabilityFields) throws Exception {
        List<Error> errors = schema.validate(document(capabilityFields));
        assertTrue(errors.isEmpty(), "Expected the document to be valid, got:\n" + errors);
    }
}
