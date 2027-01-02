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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SpecificationVersion;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.IkanosMetaSchemaFactory;
import io.ikanos.spec.util.VersionHelper;

/** {@code errorWhen} on an MCP tool, in the Ikanos schema and the spec model (#1546). */
class McpToolErrorWhenSchemaValidationTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static final YAMLMapper YAML_MAPPER = IkanosMappers.yaml();
    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        InputStream schemaStream = McpToolErrorWhenSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json");
        JsonNode schemaNode = IkanosMappers.json().readTree(schemaStream);
        schema = IkanosMetaSchemaFactory.getInstance(SpecificationVersion.DRAFT_2020_12)
                .getSchema(schemaNode);
    }

    static String capability(String tool) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: http
                      namespace: rules
                      baseUri: "https://rules.example.com"
                      resources:
                        commands:
                          path: "/commands"
                          operations:
                            apply-command:
                              method: POST
                  exposes:
                    - type: mcp
                      port: 8080
                      namespace: rules-mcp
                      description: "Rules tools"
                      tools:
                        apply-command:
                          description: "Apply a command"
                %s
                """.formatted(IKANOS, tool.indent(10).stripTrailing());
    }

    @Test
    void schemaShouldAcceptErrorWhenOnACallTool() throws Exception {
        assertValid(capability("""
                call: rules.apply-command
                errorWhen: "output.ok == false"
                outputParameters:
                  - type: object
                    mapping: "$.body"
                """));
    }

    @Test
    void schemaShouldAcceptErrorWhenOnAStepsTool() throws Exception {
        assertValid(capability("""
                steps:
                  - name: apply
                    type: call
                    what: rules.apply-command
                errorWhen: "outcome.apply == 'success' && apply.ok == false"
                mappings:
                  - target: result
                    value: "$.apply"
                outputParameters:
                  result:
                    type: object
                """));
    }

    @Test
    void schemaShouldRejectAnEmptyErrorWhen() throws Exception {
        assertInvalid(capability("""
                call: rules.apply-command
                errorWhen: ""
                """));
    }

    @Test
    void schemaShouldRejectAnErrorWhenThatIsNotAString() throws Exception {
        assertInvalid(capability("""
                call: rules.apply-command
                errorWhen: true
                """));
    }

    @Test
    void specShouldReadAndWriteErrorWhen() throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(capability("""
                call: rules.apply-command
                errorWhen: "output.ok == false"
                """), IkanosSpec.class);
        McpServerSpec mcp = (McpServerSpec) spec.getCapability().getExposes().get(0);
        McpServerToolSpec tool = mcp.getTools().values().iterator().next();

        assertEquals("output.ok == false", tool.getErrorWhen());
        assertEquals("output.ok == false",
                IkanosMappers.json().valueToTree(tool).get("errorWhen").asString());
    }

    static void assertValid(String yaml) throws Exception {
        List<Error> errors = schema.validate(YAML_MAPPER.readTree(yaml));
        assertTrue(errors.isEmpty(), "Expected valid capability, got:\n" + errors + "\n" + yaml);
    }

    static void assertInvalid(String yaml) throws Exception {
        List<Error> errors = schema.validate(YAML_MAPPER.readTree(yaml));
        assertFalse(errors.isEmpty(), "Expected schema errors for:\n" + yaml);
    }
}
