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
 * Validates the declared content of an MCP tool result (issue #1214): an ordered list of items,
 * each exactly one of text ({@code text}), an image ({@code image}), audio ({@code audio}) or an
 * embedded resource ({@code resource}), image and resource taking the shapes of a prompt
 * message's.
 */
class McpToolContentSchemaValidationTest {

    private static final YAMLMapper YAML = IkanosMappers.yaml();
    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = McpToolContentSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in, "schemas/ikanos-schema.json must be on the test classpath");
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(JSON.readTree(in));
        }
    }

    /** A capability whose one MCP tool, a mock, declares the content {@code content} (YAML). */
    private static String capability(String content) {
        String indented = content.stripIndent().strip().indent(14).stripTrailing();
        return """
                ikanos: "%s"
                info:
                  title: "Tool content"
                  description: "MCP tool result content schema test"
                capability:
                  exposes:
                    - type: "mcp"
                      namespace: "reports"
                      port: 3001
                      tools:
                        report:
                          description: "Build a report."
                          outputParameters:
                            summary:
                              type: "string"
                              value: "Report"
                          content:
                %s
                """.formatted(IKANOS, indented);
    }

    private static List<Error> validate(String content) throws Exception {
        return schema.validate(YAML.readTree(capability(content)));
    }

    @Test
    void schemaShouldAcceptTextImageAudioAndResourceItems() throws Exception {
        List<Error> errors = validate("""
                - text: "{{summary}}"
                - image:
                    mimeType: "image/png"
                    data: "iVBORw0KGgo="
                - audio:
                    mimeType: "audio/wav"
                    data: "{{tone}}"
                - resource: "reports://ships/{{ship-id}}"
                """);
        assertTrue(errors.isEmpty(), "#1214: mixed content items are valid, got: " + errors);
    }

    @Test
    void schemaShouldRejectEmptyContent() throws Exception {
        assertFalse(validate("[]").isEmpty(), "A declared content list has at least one item");
    }

    @Test
    void schemaShouldRejectItemWithTwoKindsOfContent() throws Exception {
        assertFalse(validate("""
                - text: "Report"
                  resource: "reports://latest"
                """).isEmpty(), "An item carries exactly one kind of content");
    }

    @Test
    void schemaShouldRejectItemWithoutContent() throws Exception {
        assertFalse(validate("""
                - {}
                """).isEmpty(), "An item must carry text, an image, audio or a resource");
    }

    @Test
    void schemaShouldRejectAudioWithNonAudioMimeType() throws Exception {
        assertFalse(validate("""
                - audio:
                    mimeType: "image/png"
                    data: "iVBORw0KGgo="
                """).isEmpty(), "An audio mimeType must be an audio/* type");
    }

    @Test
    void schemaShouldRejectAudioWithoutData() throws Exception {
        assertFalse(validate("""
                - audio:
                    mimeType: "audio/wav"
                """).isEmpty(), "Audio must carry data");
    }

    @Test
    void schemaShouldRejectImageWithNonImageMimeType() throws Exception {
        assertFalse(validate("""
                - image:
                    mimeType: "audio/wav"
                    data: "UklGRg=="
                """).isEmpty(), "An image mimeType must be an image/* type");
    }

    @Test
    void schemaShouldRejectUnknownItemProperty() throws Exception {
        assertFalse(validate("""
                - video: "reports://latest.mp4"
                """).isEmpty(), "Only text, image, audio and resource are content items");
    }

    @Test
    void specShouldDeserializeContentItemsInOrder() throws Exception {
        IkanosSpec spec = YAML.readValue(capability("""
                - text: "{{summary}}"
                - image:
                    mimeType: "image/png"
                    data: "iVBORw0KGgo="
                - audio:
                    mimeType: "audio/wav"
                    data: "UklGRg=="
                - resource: "reports://latest"
                """), IkanosSpec.class);
        McpServerSpec server = (McpServerSpec) spec.getCapability().getExposes().get(0);
        List<McpToolContentSpec> content = server.getTools().get("report").getContent();

        assertEquals(4, content.size());
        assertEquals("{{summary}}", content.get(0).getText());
        assertNull(content.get(0).getImage());
        assertEquals("image/png", content.get(1).getImage().getMimeType());
        assertEquals("audio/wav", content.get(2).getAudio().getMimeType());
        assertEquals("UklGRg==", content.get(2).getAudio().getData());
        assertEquals("reports://latest", content.get(3).getResource());
    }

    @Test
    void specShouldKeepContentWhenWrittenBackToYaml() throws Exception {
        IkanosSpec spec = YAML.readValue(capability("""
                - text: "Report"
                - resource: "reports://latest"
                """), IkanosSpec.class);

        IkanosSpec copy = YAML.readValue(YAML.writeValueAsString(spec), IkanosSpec.class);

        McpServerSpec server = (McpServerSpec) copy.getCapability().getExposes().get(0);
        List<McpToolContentSpec> content = server.getTools().get("report").getContent();
        assertEquals(2, content.size(), "An import deep-copies a tool through YAML");
        assertEquals("Report", content.get(0).getText());
        assertEquals("reports://latest", content.get(1).getResource());
    }

    @Test
    void schemaShouldAcceptMcpToolContentFixture() throws Exception {
        try (InputStream in = McpToolContentSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("rules/polychro-mcp-tool-content-compliant.yaml")) {
            assertNotNull(in, "rules/polychro-mcp-tool-content-compliant.yaml must exist");
            List<Error> errors = schema.validate(YAML.readTree(in));
            assertTrue(errors.isEmpty(),
                    "The ruleset fixture for #1214 must also pass the schema, got: " + errors);
        }
    }
}
