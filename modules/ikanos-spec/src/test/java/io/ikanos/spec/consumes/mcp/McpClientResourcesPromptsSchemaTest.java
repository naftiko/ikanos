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
package io.ikanos.spec.consumes.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpServerPromptSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * The resources, prompts, revision and server card of {@code consumes: type: mcp}, and the
 * {@code call} of an exposed MCP prompt: what the schema accepts, and what the runtime reads.
 */
class McpClientResourcesPromptsSchemaTest {

    private static final YAMLMapper YAML = IkanosMappers.yaml();
    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = McpClientResourcesPromptsSchemaTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in, "schemas/ikanos-schema.json must be on the test classpath");
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(JSON.readTree(in));
        }
    }

    /** A capability whose consumed adapter is {@code consumed}, at the indent of its keys. */
    private static String capability(String consumed, String exposedPrompt) {
        return """
                ikanos: "%s"
                info:
                  title: "MCP client"
                  description: "MCP client schema test"
                capability:
                  consumes:
                    - type: mcp
                      namespace: docs
                %s
                  exposes:
                    - type: mcp
                      namespace: docs-mcp
                      port: 3001
                      tools:
                        ping:
                          description: "Answers pong"
                          outputParameters:
                            answer: { type: string, value: pong }
                      prompts:
                        summary:
                          title: "Summary"
                          description: "Summary of a page"
                %s
                """.formatted(IKANOS, consumed.indent(6).stripTrailing(),
                exposedPrompt.indent(10).stripTrailing());
    }

    private static final String RESOURCES_AND_PROMPTS = """
            endpoint: "https://docs.example.com/mcp"
            protocolVersion: legacy
            logging:
              level: warning
            resources:
              page:
                uri: "docs://pages/{id}"
                description: "One page"
                mimeType: text/markdown
            prompts:
              summarize:
                description: "Summarize a page"
                arguments:
                  id:
                    description: "The page"
                    required: true
            """;

    private static final String CALL = "call: docs.summarize\n";

    private static List<Error> validate(String yaml) throws Exception {
        return schema.validate(YAML.readTree(yaml));
    }

    private static IkanosSpec runtime(String yaml) throws Exception {
        return YAML.readValue(yaml, IkanosSpec.class);
    }

    private static McpClientSpec consumed(IkanosSpec spec) {
        return (McpClientSpec) spec.getCapability().getConsumes().get(0);
    }

    @Test
    void resourcesAndPromptsWithoutToolsShouldPassAndReadAtRuntime() throws Exception {
        String yaml = capability(RESOURCES_AND_PROMPTS, CALL);

        assertTrue(validate(yaml).isEmpty(), validate(yaml).toString());
        IkanosSpec spec = runtime(yaml);
        McpClientSpec client = consumed(spec);
        assertEquals("docs://pages/{id}", client.getResources().get("page").getUri());
        assertTrue(client.getResources().get("page").isTemplate());
        assertTrue(client.getPrompts().get("summarize").getArguments().get("id").isRequired());
        assertEquals(McpClientSpec.PROTOCOL_LEGACY, client.protocol());
        assertEquals("warning", client.getLogging().getLevel());
        McpServerPromptSpec prompt = ((McpServerSpec) spec.getCapability().getExposes().get(0))
                .getPrompts().get("summary");
        assertEquals("docs.summarize", prompt.getCall());
    }

    @Test
    void protocolVersionShouldDefaultToAuto() throws Exception {
        String yaml = capability(RESOURCES_AND_PROMPTS.replace("protocolVersion: legacy\n", ""),
                CALL);

        assertEquals(McpClientSpec.PROTOCOL_AUTO, consumed(runtime(yaml)).protocol());
    }

    @Test
    void unknownProtocolVersionShouldFailSchemaValidation() throws Exception {
        String yaml = capability(RESOURCES_AND_PROMPTS.replace("protocolVersion: legacy",
                "protocolVersion: \"2025-06-18\""), CALL);

        assertFalse(validate(yaml).isEmpty());
    }

    @Test
    void adapterWithoutToolsResourcesOrPromptsShouldFailSchemaValidation() throws Exception {
        String yaml = capability("endpoint: \"https://docs.example.com/mcp\"\n", CALL);

        assertFalse(validate(yaml).isEmpty());
    }

    @Test
    void discoveryCardShouldStandInForTheEndpoint() throws Exception {
        String yaml = capability(RESOURCES_AND_PROMPTS.replace(
                "endpoint: \"https://docs.example.com/mcp\"\n", """
                        discovery:
                          mode: verify
                          card: "https://docs.example.com/.well-known/mcp/server-card.json"
                        """), CALL);

        assertTrue(validate(yaml).isEmpty(), validate(yaml).toString());
        McpClientSpec client = consumed(runtime(yaml));
        assertNull(client.getEndpoint());
        assertEquals("https://docs.example.com/.well-known/mcp/server-card.json",
                client.getDiscoveryCard());
        assertTrue(client.isDiscoveryVerify());
    }

    @Test
    void discoveryCardShouldBeWrittenBackAsAnObject() throws Exception {
        String yaml = capability(RESOURCES_AND_PROMPTS.replace(
                "endpoint: \"https://docs.example.com/mcp\"\n", """
                        discovery:
                          mode: "off"
                          card: "https://docs.example.com/card.json"
                        """), CALL);

        JsonNode written = JSON.valueToTree(consumed(runtime(yaml)));

        assertEquals("off", written.path("discovery").path("mode").asString(), written.toString());
        assertEquals("https://docs.example.com/card.json",
                written.path("discovery").path("card").asString());
    }

    @Test
    void missingEndpointWithoutACardShouldFailSchemaValidation() throws Exception {
        String yaml = capability(RESOURCES_AND_PROMPTS.replace(
                "endpoint: \"https://docs.example.com/mcp\"\n", ""), CALL);

        assertFalse(validate(yaml).isEmpty());
    }

    @Test
    void consumedResourceWithoutUriShouldFailSchemaValidation() throws Exception {
        String yaml = capability(RESOURCES_AND_PROMPTS.replace(
                "    uri: \"docs://pages/{id}\"\n", ""), CALL);

        assertFalse(validate(yaml).isEmpty());
    }

    @Test
    void exposedPromptWithCallAndTemplateShouldFailSchemaValidation() throws Exception {
        String yaml = capability(RESOURCES_AND_PROMPTS, CALL + """
                template:
                  - role: user
                    content: "Hello"
                """);

        assertFalse(validate(yaml).isEmpty());
    }
}
