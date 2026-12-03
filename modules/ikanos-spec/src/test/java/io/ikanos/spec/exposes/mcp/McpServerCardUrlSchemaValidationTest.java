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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Validates the {@code card.url} pattern of an MCP adapter (#1165): only an http(s) URL or a
 * plain {@code {{NAME}}} placeholder, with plain placeholders inside, as the engine accepts.
 */
class McpServerCardUrlSchemaValidationTest {

    private static final YAMLMapper YAML = IkanosMappers.yaml();
    private static final ObjectMapper JSON = IkanosMappers.json();
    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = McpServerCardUrlSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in, "schemas/ikanos-schema.json must be on the test classpath");
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(JSON.readTree(in));
        }
    }

    private static List<Error> validate(String url) throws Exception {
        String yaml = """
                ikanos: "%s"
                info:
                  description: "card url pattern test"
                  version: "1.0.0"
                  publisher: "io.example"
                capability:
                  exposes:
                    - type: "mcp"
                      namespace: "fleet"
                      description: "Fleet tools."
                      port: 3001
                      card:
                        url: '%s'
                      tools:
                        ping:
                          description: "Answer ok."
                          outputParameters:
                            msg:
                              type: "string"
                              value: "ok"
                """.formatted(VersionHelper.getSchemaVersion(), url);
        return schema.validate(YAML.readTree(yaml));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://fleet.example.com/mcp",
            "{{PUBLIC_MCP_URL}}",
            "{{ deploy.PUBLIC_MCP_URL }}",
            "https://{{PUBLIC_HOST}}/mcp",
            "https://{{PUBLIC_HOST}}:{{PUBLIC_PORT}}/mcp"})
    void cardUrlShouldAcceptAUrlWithPlainPlaceholders(String url) throws Exception {
        List<Error> errors = validate(url);

        assertTrue(errors.stream().noneMatch(e -> e.toString().contains("card")),
                errors.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://h/{{#secrets}}{{.}}{{/secrets}}",
            "https://h/{{{PUBLIC_HOST}}}",
            "https://h/{{&PUBLIC_HOST}}",
            "https://h/{{.}}",
            "https://h/{{PUBLIC_HOST",
            "{{PUBLIC_MCP_URL}}/mcp",
            "ftp://fleet.example.com/mcp"})
    void cardUrlShouldRefuseAnythingButPlainPlaceholders(String url) throws Exception {
        List<Error> errors = validate(url);

        assertFalse(errors.isEmpty(), "expected " + url + " to be refused");
    }
}
