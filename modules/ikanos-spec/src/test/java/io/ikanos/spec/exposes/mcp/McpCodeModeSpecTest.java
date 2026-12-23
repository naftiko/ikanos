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
package io.ikanos.spec.exposes.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.control.CodeModeManagementSpec;
import io.ikanos.spec.exposes.control.ControlServerSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * The {@code codeMode} blocks of an MCP adapter, an MCP tool and the control port's management:
 * schema validation and the spec model.
 */
class McpCodeModeSpecTest {

    private static final YAMLMapper YAML = IkanosMappers.yaml();
    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String EXAMPLE = "schemas/examples/capability-mcp-code-mode.yml";
    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = McpCodeModeSpecTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in, "schemas/ikanos-schema.json must be on the test classpath");
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(JSON.readTree(in));
        }
    }

    private static String example() throws Exception {
        try (InputStream in = McpCodeModeSpecTest.class.getClassLoader()
                .getResourceAsStream(EXAMPLE)) {
            assertNotNull(in, "the shipped example must be on the classpath");
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    @Test
    @DisplayName("The shipped example capability-mcp-code-mode.yml validates")
    void schemaShouldAcceptTheShippedCodeModeCapability() throws Exception {
        List<Error> errors = schema.validate(YAML.readTree(example()));
        assertTrue(errors.isEmpty(), "Expected no errors, got: " + errors);
    }

    @Test
    void schemaShouldRejectAnUnknownMode() throws Exception {
        String yaml = example().replace("mode: hybrid", "mode: lazy");
        assertFalse(schema.validate(YAML.readTree(yaml)).isEmpty());
    }

    @Test
    void schemaShouldRejectAnUnknownDataFlow() throws Exception {
        String yaml = example().replace("dataFlow: sink", "dataFlow: outbound");
        assertFalse(schema.validate(YAML.readTree(yaml)).isEmpty());
    }

    @Test
    void schemaShouldRejectAnUnknownFieldOfTheFlag() throws Exception {
        String yaml = example().replace("enabled: true", "enabled: true\n          ttl: 3");
        assertFalse(schema.validate(YAML.readTree(yaml)).isEmpty());
    }

    @Test
    void deserializationShouldReadEveryBlock() throws Exception {
        // Read as the engine reads a capability: a description the model has no field for is
        // documentation
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(example(), IkanosSpec.class);
        McpServerSpec mcp = (McpServerSpec) spec.getCapability().getExposes().getFirst();
        McpCodeModeSpec codeMode = mcp.getCodeMode();
        assertEquals("hybrid", codeMode.modeOrDefault());
        assertTrue(codeMode.isOn());
        assertEquals(20, codeMode.maxToolCallsOrDefault());
        assertEquals(50, codeMode.maxLoopItemsOrDefault());
        assertEquals(McpCodeModeSpec.DEFAULT_MAX_STEPS, codeMode.maxStepsOrDefault());
        assertEquals("source", McpToolCodeModeSpec.dataFlow(
                mcp.getTools().get("list-ships").getCodeMode()));
        ControlServerSpec control = (ControlServerSpec) spec.getCapability().getExposes().get(1);
        assertTrue(control.getManagement().getCodeMode().startsEnabled(null));
        assertEquals(50000, codeMode.maxJsonPathNodesOrDefault());
        assertEquals(5000, codeMode.maxJsonPathResultsOrDefault());
        assertEquals(500000, control.getManagement().getJsonPath().getMaxNodes());
        assertEquals(50000, control.getManagement().getJsonPath().getMaxResults());
    }

    @Test
    void schemaShouldRejectAJsonPathLimitOfCodeModeAboveTheEngineDefault() throws Exception {
        String yaml = example().replace("maxJsonPathNodes: 50000", "maxJsonPathNodes: 1000001");
        assertFalse(schema.validate(YAML.readTree(yaml)).isEmpty());
    }

    @Test
    void schemaShouldRejectAJsonPathLimitThatIsNotPositive() throws Exception {
        String yaml = example().replace("maxResults: 50000", "maxResults: 0");
        assertFalse(schema.validate(YAML.readTree(yaml)).isEmpty());
    }

    @Test
    void emptyBlocksShouldGiveTheDefaults() {
        McpCodeModeSpec codeMode = new McpCodeModeSpec();
        assertEquals("off", codeMode.modeOrDefault());
        assertFalse(codeMode.isOn());
        assertEquals("search-tools", codeMode.searchToolNameOrDefault());
        assertEquals("get-schema", codeMode.schemaToolNameOrDefault());
        assertEquals("run-flow", codeMode.runToolNameOrDefault());
        assertEquals(McpCodeModeSpec.DEFAULT_MAX_JSON_PATH_NODES,
                codeMode.maxJsonPathNodesOrDefault());
        assertEquals(McpCodeModeSpec.DEFAULT_MAX_JSON_PATH_RESULTS,
                codeMode.maxJsonPathResultsOrDefault());
        assertTrue(McpToolCodeModeSpec.callable(null));
        assertEquals("both", McpToolCodeModeSpec.dataFlow(null));
        assertEquals("auto", McpToolCodeModeSpec.approval(null));
    }

    @Test
    void flagShouldStartFromTheEnvironmentWhenTheSpecIsSilent() {
        CodeModeManagementSpec flag = new CodeModeManagementSpec();
        assertFalse(flag.startsEnabled(null));
        assertTrue(flag.startsEnabled("TRUE"));
        assertFalse(flag.startsEnabled("yes"));
        flag.setEnabled(false);
        assertFalse(flag.startsEnabled("true"));
    }

    @Test
    void serializationShouldWriteOnlyDeclaredFields() throws Exception {
        McpCodeModeSpec codeMode = new McpCodeModeSpec();
        codeMode.setMode("code");
        assertEquals("{\"mode\":\"code\"}", JSON.writeValueAsString(codeMode));
        assertNull(new McpServerSpec().getCodeMode());
    }
}
