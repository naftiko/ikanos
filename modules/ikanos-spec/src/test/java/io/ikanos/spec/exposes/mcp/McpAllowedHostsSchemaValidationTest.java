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
import static org.junit.jupiter.api.Assertions.assertNull;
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
 * Schema rules and model of the MCP {@code allowedHosts} and {@code allowedOrigins} lists, the DNS
 * rebinding protection (issue #1209).
 */
class McpAllowedHostsSchemaValidationTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static final YAMLMapper YAML_MAPPER = IkanosMappers.yaml();
    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        InputStream schemaStream = McpAllowedHostsSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json");
        JsonNode schemaNode = IkanosMappers.json().readTree(schemaStream);
        schema = IkanosMetaSchemaFactory.getInstance(SpecificationVersion.DRAFT_2020_12)
                .getSchema(schemaNode);
    }

    @Test
    void schemaShouldAcceptBothListsOnTheHttpTransport() throws Exception {
        assertValid(capability("    port: 3001", """
                    allowedHosts: ["mcp.example.org", "*.tenants.example.org", "localhost:3001",
                      "127.0.0.1", "[::1]:3001", "mcp.example.org:65535", "localhost:0", "*"]
                    allowedOrigins: ["https://claude.ai", "http://localhost:6274",
                      "http://[::1]:3001", "*"]
                """));
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://mcp.example.org", "mcp.example.org/mcp", "mcp.example.org:",
        "::1", "", "mcp.example.org:70000", "mcp.example.org:65536", "[::1]:99999"})
    void schemaShouldRejectAMalformedAllowedHostsEntry(String entry) throws Exception {
        assertInvalid(capability("    port: 3001", "    allowedHosts: [\"" + entry + "\"]\n"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"claude.ai", "https://claude.ai/", "https://claude.ai/path",
        "https://*.example.org", "null", "", "https://claude.ai:70000", "http://[::1]:65536"})
    void schemaShouldRejectAMalformedAllowedOriginsEntry(String entry) throws Exception {
        assertInvalid(capability("    port: 3001", "    allowedOrigins: [\"" + entry + "\"]\n"));
    }

    @Test
    void schemaShouldRejectAnEmptyList() throws Exception {
        assertInvalid(capability("    port: 3001", "    allowedHosts: []\n"));
    }

    @Test
    void schemaShouldRejectTheListsOnTheStdioTransport() throws Exception {
        assertInvalid(capability("    transport: stdio",
                "    allowedHosts: [\"localhost\"]\n"));
        assertInvalid(capability("    transport: stdio",
                "    allowedOrigins: [\"https://claude.ai\"]\n"));
    }

    @Test
    void specShouldReadBothLists() throws Exception {
        IkanosSpec spec = YAML_MAPPER.readValue(capability("    port: 3001", """
                    allowedHosts: ["mcp.example.org"]
                    allowedOrigins: ["https://claude.ai"]
                """), IkanosSpec.class);
        McpServerSpec mcp = (McpServerSpec) spec.getCapability().getExposes().get(0);

        assertEquals(List.of("mcp.example.org"), mcp.getAllowedHosts());
        assertEquals(List.of("https://claude.ai"), mcp.getAllowedOrigins());
    }

    @Test
    void specShouldLeaveBothListsNullWhenOmitted() throws Exception {
        IkanosSpec spec = YAML_MAPPER.readValue(capability("    port: 3001", ""),
                IkanosSpec.class);
        McpServerSpec mcp = (McpServerSpec) spec.getCapability().getExposes().get(0);

        assertNull(mcp.getAllowedHosts());
        assertNull(mcp.getAllowedOrigins());
    }

    private static String capability(String transportLine, String block) {
        return """
                ikanos: "%s"
                capability:
                  exposes:
                  - type: mcp
                %s
                    namespace: demo
                    description: "Demo"
                %s    tools:
                      hello:
                        description: "Say hello"
                        outputParameters:
                          msg:
                            type: string
                            value: "hi"
                """.formatted(IKANOS, transportLine, block);
    }

    private static void assertValid(String yaml) throws Exception {
        List<Error> errors = schema.validate(YAML_MAPPER.readTree(yaml));
        assertTrue(errors.isEmpty(), "Expected valid capability, got:\n" + errors + "\n" + yaml);
    }

    private static void assertInvalid(String yaml) throws Exception {
        List<Error> errors = schema.validate(YAML_MAPPER.readTree(yaml));
        assertFalse(errors.isEmpty(), "Expected schema errors for:\n" + yaml);
    }
}
