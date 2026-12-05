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

import static org.junit.jupiter.api.Assertions.assertFalse;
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

import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Validates the names of exposed MCP prompts (issue #1305): they accept letters, digits, hyphens,
 * underscores and dots, so a capability can keep the snake_case, camelCase or dotted names of the
 * MCP server it re-implements, and serve the names the MCP conformance suite asks for.
 */
class McpPromptNameSchemaValidationTest {

    private static final YAMLMapper YAML = IkanosMappers.yaml();
    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = McpPromptNameSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in, "schemas/ikanos-schema.json must be on the test classpath");
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(JSON.readTree(in));
        }
    }

    /** A capability exposing one MCP tool and one MCP prompt named {@code promptName}. */
    private static List<Error> validate(String promptName) throws Exception {
        String yaml = """
                ikanos: "%s"
                info:
                  title: "Prompt names"
                  description: "MCP prompt name schema test"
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
                      namespace: "huggingface"
                      port: 3001
                      tools:
                        list-repos:
                          description: "List repositories."
                          call: "hub.list-repos"
                      prompts:
                        "%s":
                          title: "Summary"
                          description: "Summarize a repository."
                          template:
                            - role: "user"
                              content: "Summarize the repository."
                """.formatted(IKANOS, promptName);
        return schema.validate(YAML.readTree(yaml));
    }

    @Test
    void schemaShouldAcceptSnakeCasePromptName() throws Exception {
        List<Error> errors = validate("test_simple_prompt");
        assertTrue(errors.isEmpty(), "#1305: snake_case prompt names are valid, got: " + errors);
    }

    @Test
    void schemaShouldAcceptKebabCasePromptName() throws Exception {
        List<Error> errors = validate("summarize-repo");
        assertTrue(errors.isEmpty(), "Existing kebab-case prompt names stay valid, got: " + errors);
    }

    @Test
    void schemaShouldAcceptCamelCasePromptName() throws Exception {
        List<Error> errors = validate("summarizeRepo");
        assertTrue(errors.isEmpty(), "#1305: camelCase prompt names are valid, got: " + errors);
    }

    @Test
    void schemaShouldAcceptPromptNameWithDots() throws Exception {
        List<Error> errors = validate("repo.summary.v2");
        assertTrue(errors.isEmpty(),
                "#1305: dots are valid in prompt names, nothing references them as"
                        + " namespace.name, got: " + errors);
    }

    @Test
    void schemaShouldRejectPromptNameWithSpace() throws Exception {
        assertFalse(validate("repo summary").isEmpty(), "A space is not a prompt name character");
    }

    @Test
    void schemaShouldRejectPromptNameWithSlash() throws Exception {
        assertFalse(validate("repo/summary").isEmpty(), "A slash is not a prompt name character");
    }

    @Test
    void schemaShouldRejectPromptNameWithWildcard() throws Exception {
        assertFalse(validate("repo_*").isEmpty(), "A wildcard is not a prompt name character");
    }

    @Test
    void schemaShouldAcceptMcpPromptNamesFixture() throws Exception {
        try (InputStream in = McpPromptNameSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("rules/polychro-mcp-prompt-names-compliant.yaml")) {
            assertNotNull(in, "rules/polychro-mcp-prompt-names-compliant.yaml must exist");
            List<Error> errors = schema.validate(YAML.readTree(in));
            assertTrue(errors.isEmpty(),
                    "The ruleset fixture for #1305 must also pass the schema, got: " + errors);
        }
    }
}
