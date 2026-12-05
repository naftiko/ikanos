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
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Validates the content of inline MCP prompt messages (issue #1212): a message carries exactly
 * one of text ({@code content}), an image ({@code image}: base64 {@code data} and an
 * {@code image/*} {@code mimeType}) or an embedded resource ({@code resource}: a URI).
 */
class McpPromptContentSchemaValidationTest {

    private static final YAMLMapper YAML = IkanosMappers.yaml();
    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = McpPromptContentSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in, "schemas/ikanos-schema.json must be on the test classpath");
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(JSON.readTree(in));
        }
    }

    /** A capability whose one MCP prompt has the single message {@code message} (YAML). */
    private static String capability(String message) {
        String indented = message.stripIndent().strip().indent(12).stripTrailing();
        return """
                ikanos: "%s"
                info:
                  title: "Prompt content"
                  description: "MCP prompt message content schema test"
                capability:
                  consumes:
                    - type: "http"
                      namespace: "docs"
                      baseUri: "https://docs.example.test"
                      resources:
                        pages:
                          path: "/pages"
                          operations:
                            list-pages:
                              method: "GET"
                  exposes:
                    - type: "mcp"
                      namespace: "architecture"
                      port: 3001
                      tools:
                        list-pages:
                          description: "List pages."
                          call: "docs.list-pages"
                      prompts:
                        review:
                          title: "Review"
                          description: "Review an architecture."
                          template:
                %s
                """.formatted(IKANOS, indented);
    }

    private static List<Error> validate(String message) throws Exception {
        return schema.validate(YAML.readTree(capability(message)));
    }

    @Test
    void schemaShouldAcceptTextMessage() throws Exception {
        List<Error> errors = validate("""
                - role: "user"
                  content: "Review this architecture."
                """);
        assertTrue(errors.isEmpty(), "Text messages stay valid, got: " + errors);
    }

    @Test
    void schemaShouldAcceptImageMessage() throws Exception {
        List<Error> errors = validate("""
                - role: "user"
                  image:
                    mimeType: "image/png"
                    data: "iVBORw0KGgo="
                """);
        assertTrue(errors.isEmpty(), "#1212: image messages are valid, got: " + errors);
    }

    @Test
    void schemaShouldAcceptImageDataFromArgument() throws Exception {
        List<Error> errors = validate("""
                - role: "user"
                  image:
                    mimeType: "image/jpeg"
                    data: "{{diagram}}"
                """);
        assertTrue(errors.isEmpty(), "#1212: image data may be a placeholder, got: " + errors);
    }

    @Test
    void schemaShouldAcceptResourceMessage() throws Exception {
        List<Error> errors = validate("""
                - role: "assistant"
                  resource: "docs://guidelines/architecture.md"
                """);
        assertTrue(errors.isEmpty(), "#1212: embedded-resource messages are valid, got: " + errors);
    }

    @Test
    void schemaShouldRejectImageWithoutMimeType() throws Exception {
        assertFalse(validate("""
                - role: "user"
                  image:
                    data: "iVBORw0KGgo="
                """).isEmpty(), "An image must declare its mimeType");
    }

    @Test
    void schemaShouldRejectImageWithNonImageMimeType() throws Exception {
        assertFalse(validate("""
                - role: "user"
                  image:
                    mimeType: "audio/wav"
                    data: "UklGRg=="
                """).isEmpty(), "An image mimeType must be an image/* type");
    }

    @Test
    void schemaShouldRejectImageWithoutData() throws Exception {
        assertFalse(validate("""
                - role: "user"
                  image:
                    mimeType: "image/png"
                """).isEmpty(), "An image must carry data");
    }

    @Test
    void schemaShouldRejectMessageWithTwoKindsOfContent() throws Exception {
        assertFalse(validate("""
                - role: "user"
                  content: "Review this."
                  resource: "docs://guidelines/architecture.md"
                """).isEmpty(), "A message carries exactly one kind of content");
    }

    @Test
    void schemaShouldRejectMessageWithoutContent() throws Exception {
        assertFalse(validate("""
                - role: "user"
                """).isEmpty(), "A message must carry content, an image or a resource");
    }

    @Test
    void specShouldDeserializeImageAndResourceMessages() throws Exception {
        IkanosSpec spec = YAML.readValue(capability("""
                - role: "user"
                  image:
                    mimeType: "image/png"
                    data: "iVBORw0KGgo="
                - role: "user"
                  resource: "docs://guidelines/architecture.md"
                """), IkanosSpec.class);
        McpServerSpec server = (McpServerSpec) spec.getCapability().getExposes().get(0);
        List<McpPromptMessageSpec> template = server.getPrompts().get("review").getTemplate();

        assertTrue(template.get(0).hasImage());
        assertEquals("image/png", template.get(0).getImage().getMimeType());
        assertEquals("iVBORw0KGgo=", template.get(0).getImage().getData());
        assertTrue(template.get(1).hasResource());
        assertEquals("docs://guidelines/architecture.md", template.get(1).getResource());
    }

    @Test
    void schemaShouldAcceptMcpPromptContentFixture() throws Exception {
        try (InputStream in = McpPromptContentSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("rules/polychro-mcp-prompt-content-compliant.yaml")) {
            assertNotNull(in, "rules/polychro-mcp-prompt-content-compliant.yaml must exist");
            List<Error> errors = schema.validate(YAML.readTree(in));
            assertTrue(errors.isEmpty(),
                    "The ruleset fixture for #1212 must also pass the schema, got: " + errors);
        }
    }
}
