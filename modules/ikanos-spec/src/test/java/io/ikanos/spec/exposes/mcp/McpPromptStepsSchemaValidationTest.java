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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.OperationStepElicitSpec;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * The {@code steps} of an MCP prompt (#1307): run before its messages are rendered, an
 * {@code elicit} step among them makes {@code prompts/get} ask for input.
 */
class McpPromptStepsSchemaValidationTest {

    private static final YAMLMapper YAML = IkanosMappers.yaml();
    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = McpPromptStepsSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in, "schemas/ikanos-schema.json must be on the test classpath");
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(JSON.readTree(in));
        }
    }

    /** A capability exposing one MCP prompt with the given steps, indented under it. */
    private static String capability(String steps) {
        return """
                ikanos: "%s"
                info:
                  title: "Prompt steps"
                  description: "MCP prompt steps schema test"
                capability:
                  consumes:
                    - type: "http"
                      namespace: "hub"
                      baseUri: "https://hub.example.test"
                      resources:
                        repos:
                          path: "/repos"
                          operations:
                            list-repos:
                              method: "GET"
                  exposes:
                    - type: "mcp"
                      namespace: "briefing"
                      port: 3001
                      tools:
                        list-repos:
                          description: "List repositories."
                          call: "hub.list-repos"
                      prompts:
                        ask_context:
                          title: "Ask context"
                          description: "Ask for the context, then render it."
                          steps:
                %s
                          template:
                            - role: "user"
                              content: "On {{user-context.context}}."
                """.formatted(IKANOS, steps);
    }

    private static final String ELICIT = """
                            - name: user-context
                              type: "elicit"
                              requestKey: "user_context"
                              message: "What context should the prompt use?"
                              fields:
                                context:
                                  type: "string"
            """;

    private static List<Error> validate(String yaml) throws Exception {
        return schema.validate(JSON.valueToTree(YAML.readTree(yaml)));
    }

    @Test
    void schemaShouldAcceptAPromptWithAnElicitStep() throws Exception {
        List<Error> errors = validate(capability(ELICIT));

        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void schemaShouldRefuseAStepNameThatIsNotKebabCase() throws Exception {
        List<Error> errors = validate(capability(ELICIT.replace("name: user-context",
                "name: user_context")));

        assertFalse(errors.isEmpty(), "A snake_case step name must be refused");
    }

    @Test
    void schemaShouldRefuseEmptySteps() throws Exception {
        List<Error> errors = validate(capability("                {}"));

        assertFalse(errors.isEmpty(), "A prompt's steps, when declared, are not empty");
    }

    @Test
    void specShouldReadThePromptStepsInOrder() throws Exception {
        IkanosSpec spec = YAML.readValue(capability(ELICIT), IkanosSpec.class);
        McpServerSpec mcp = (McpServerSpec) spec.getCapability().getExposes().get(0);
        McpServerPromptSpec prompt = mcp.getPrompts().get("ask_context");

        assertEquals(List.of("user-context"), List.copyOf(prompt.getSteps().keySet()));
        assertInstanceOf(OperationStepElicitSpec.class, prompt.getSteps().get("user-context"));
    }
}
