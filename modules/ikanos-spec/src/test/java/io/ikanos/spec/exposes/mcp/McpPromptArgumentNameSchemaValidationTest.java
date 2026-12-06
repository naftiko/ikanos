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
 * Validates the names of MCP prompt arguments (issue #1347): each name is a {@code {{name}}}
 * placeholder in the prompt's messages, so it takes the characters a placeholder name takes:
 * letters, digits, underscores and hyphens, and no wildcard.
 */
class McpPromptArgumentNameSchemaValidationTest {

    private static final YAMLMapper YAML = IkanosMappers.yaml();
    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = McpPromptArgumentNameSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in, "schemas/ikanos-schema.json must be on the test classpath");
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(JSON.readTree(in));
        }
    }

    /** A capability exposing one MCP prompt with one argument named {@code argumentName}. */
    private static List<Error> validate(String argumentName) throws Exception {
        String yaml = """
                ikanos: "%s"
                info:
                  title: "Prompt argument names"
                  description: "MCP prompt argument name schema test"
                capability:
                  consumes:
                    - type: "http"
                      namespace: "fleet"
                      baseUri: "https://fleet.example.test"
                      resources:
                        ships:
                          path: "/ships"
                          operations:
                            list-ships:
                              method: "GET"
                  exposes:
                    - type: "mcp"
                      namespace: "fleet-mcp"
                      port: 3001
                      tools:
                        list-ships:
                          description: "List ships."
                          call: "fleet.list-ships"
                      prompts:
                        ship-brief:
                          title: "Ship brief"
                          description: "Summarize a ship."
                          arguments:
                            "%s":
                              description: "IMO number of the ship"
                          template:
                            - role: "user"
                              content: "Summarize ship {{%s}}."
                """.formatted(IKANOS, argumentName, argumentName);
        return schema.validate(YAML.readTree(yaml));
    }

    @Test
    void schemaShouldAcceptKebabCaseArgumentName() throws Exception {
        List<Error> errors = validate("ship-id");
        assertTrue(errors.isEmpty(), "#1347: hyphenated argument names are valid, got: " + errors);
    }

    @Test
    void schemaShouldAcceptSnakeCaseArgumentName() throws Exception {
        List<Error> errors = validate("ship_id");
        assertTrue(errors.isEmpty(), "snake_case argument names stay valid, got: " + errors);
    }

    @Test
    void schemaShouldRejectArgumentNameWithWildcard() throws Exception {
        assertFalse(validate("ship*").isEmpty(),
                "#1347: a wildcard can't be a placeholder name, so it isn't an argument name");
    }

    @Test
    void schemaShouldRejectArgumentNameWithDot() throws Exception {
        assertFalse(validate("ship.id").isEmpty(), "A dot is not an argument name character");
    }
}
