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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SpecificationVersion;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.IkanosMetaSchemaFactory;
import io.ikanos.spec.util.VersionHelper;

/**
 * Completion values ({@code completions}) on MCP prompt arguments and resource templates, served
 * by {@code completion/complete} (#1210).
 */
class McpCompletionSchemaValidationTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static final YAMLMapper YAML_MAPPER = IkanosMappers.yaml();
    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        InputStream schemaStream = McpCompletionSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json");
        JsonNode schemaNode = IkanosMappers.json().readTree(schemaStream);
        schema = IkanosMetaSchemaFactory.getInstance(SpecificationVersion.DRAFT_2020_12)
                .getSchema(schemaNode);
    }

    @Test
    void schemaShouldAcceptCompletionValuesOnAPromptArgument() throws Exception {
        assertValid(prompt("completions:\n                      values: [frigate, cruiser]"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "completions: {}",
            "completions:\n                      values: []",
            "completions:\n                      values: [frigate, frigate]",
            "completions:\n                      values: [1, 2]",
            "completions:\n                      values: [frigate]\n                      call: x.y",
            "completions: [frigate]"})
    void schemaShouldRejectInvalidCompletionsOnAPromptArgument(String block) throws Exception {
        assertInvalid(prompt(block));
    }

    @Test
    void schemaShouldAcceptCompletionValuesOnAResourceTemplate() throws Exception {
        assertValid(resource("completions:\n                  ship_class:\n                    values: [frigate]"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "completions: {}",
            "completions:\n                  ship-class:\n                    values: [frigate]",
            "completions:\n                  ship_class:\n                    values: []"})
    void schemaShouldRejectInvalidCompletionsOnAResource(String block) throws Exception {
        assertInvalid(resource(block));
    }

    @Test
    void specShouldReadCompletionsFromYaml() throws Exception {
        IkanosSpec spec = YAML_MAPPER.readValue(
                resource("completions:\n                  ship_class:\n                    values: [frigate, cruiser]"),
                IkanosSpec.class);
        McpServerSpec mcp = (McpServerSpec) spec.getCapability().getExposes().get(0);

        assertEquals(List.of("frigate", "cruiser"),
                mcp.getResources().get("ship").getCompletions().get("ship_class").getValues());
        assertEquals(List.of("frigate", "cruiser"), mcp.getPrompts().get("brief").getArguments()
                .get("ship_class").getCompletions().getValues());
    }

    static String prompt(String block) {
        return """
                ikanos: "%s"
                capability:
                  exposes:
                  - type: mcp
                    port: 8080
                    namespace: demo
                    description: "Demo"
                    tools:
                      hello:
                        description: "Say hello"
                        outputParameters:
                          msg:
                            type: string
                            value: "hi"
                    prompts:
                      brief:
                        title: "Brief"
                        description: "Brief a ship"
                        arguments:
                          ship_class:
                            description: "Ship class"
                            %s
                        template:
                          - role: user
                            content: "Brief the {{ship_class}}"
                """.formatted(IKANOS, block);
    }

    static String resource(String block) {
        return """
                ikanos: "%s"
                capability:
                  exposes:
                  - type: mcp
                    port: 8080
                    namespace: demo
                    description: "Demo"
                    tools:
                      hello:
                        description: "Say hello"
                        outputParameters:
                          msg:
                            type: string
                            value: "hi"
                    resources:
                      ship:
                        title: "Ship"
                        uri: "data://ships/{ship_class}"
                        description: "A ship class"
                        location: "file:///tmp/ships"
                        %s
                    prompts:
                      brief:
                        title: "Brief"
                        description: "Brief a ship"
                        arguments:
                          ship_class:
                            description: "Ship class"
                            completions:
                              values: [frigate, cruiser]
                        template:
                          - role: user
                            content: "Brief the {{ship_class}}"
                """.formatted(IKANOS, block);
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
