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
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * Wave 3 of {@code consumes: type: mcp}: {@code discovery: search}, the experimental {@code files}
 * block and the {@code maySample} and {@code mayListRoots} opt-ins of a consumed tool, as the
 * schema accepts them and the runtime reads them.
 */
class McpClientWave3SchemaTest {

    private static final YAMLMapper YAML = IkanosMappers.yaml();
    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = McpClientWave3SchemaTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in, "schemas/ikanos-schema.json must be on the test classpath");
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(JSON.readTree(in));
        }
    }

    /** A capability whose consumed adapter is {@code consumed}, at the indent of its keys. */
    private static String capability(String consumed) {
        return """
                ikanos: "%s"
                info:
                  title: "MCP client"
                  description: "MCP client schema test"
                capability:
                  consumes:
                    - type: mcp
                      namespace: catalog
                %s
                  exposes:
                    - type: mcp
                      namespace: catalog-mcp
                      port: 3001
                      tools:
                        ping:
                          description: "Answers pong"
                          outputParameters:
                            answer: { type: string, value: pong }
                """.formatted(IKANOS, consumed.indent(6).stripTrailing());
    }

    private static final String TOOL = """
            tools:
              draft:
                description: "Drafts with the caller's model"
                maySample: true
                mayListRoots: true
            """;

    private static List<Error> validate(String yaml) throws Exception {
        return schema.validate(YAML.readTree(yaml));
    }

    private static McpClientSpec consumed(String yaml) throws Exception {
        return (McpClientSpec) YAML.readValue(yaml, IkanosSpec.class).getCapability()
                .getConsumes().get(0);
    }

    @Test
    void schemaShouldAcceptSearchDiscovery() throws Exception {
        String yaml = capability("endpoint: \"https://catalog.example.com/mcp\"\n"
                + "discovery: search\n" + TOOL);

        List<Error> errors = validate(yaml);
        assertTrue(errors.isEmpty(), errors::toString);
    }

    @Test
    void schemaShouldAcceptASearchToolWithoutACard() throws Exception {
        String yaml = capability("endpoint: \"https://catalog.example.com/mcp\"\n"
                + "discovery: { mode: search, searchTool: search_tools }\n" + TOOL);

        List<Error> errors = validate(yaml);
        assertTrue(errors.isEmpty(), errors::toString);
    }

    @Test
    void schemaShouldRefuseASearchToolWithoutTheSearchMode() throws Exception {
        String verify = capability("endpoint: \"https://catalog.example.com/mcp\"\n"
                + "discovery: { mode: verify, searchTool: search_tools }\n" + TOOL);
        String noMode = capability("endpoint: \"https://catalog.example.com/mcp\"\n"
                + "discovery: { searchTool: search_tools }\n" + TOOL);

        assertFalse(validate(verify).isEmpty(), "verify calls no search tool");
        assertFalse(validate(noMode).isEmpty(), "The mode defaults to verify");
    }

    @Test
    void schemaShouldRequireAnEndpointWhenTheDiscoveryObjectNamesNoCard() throws Exception {
        String yaml = capability("discovery: { mode: search, searchTool: search_tools }\n"
                + TOOL);

        assertFalse(validate(yaml).isEmpty(), "No card gives an endpoint");
    }

    @Test
    void schemaShouldRefuseADiscoveryObjectWithNeitherCardNorSearchTool() throws Exception {
        String yaml = capability("endpoint: \"https://catalog.example.com/mcp\"\n"
                + "discovery: { mode: search }\n" + TOOL);

        assertFalse(validate(yaml).isEmpty(), "Use the string form for the mode alone");
    }

    @Test
    void schemaShouldAcceptAnEmptyFilesBlockAndRefuseAnUnknownSetting() throws Exception {
        String accepted = capability("endpoint: \"https://catalog.example.com/mcp\"\n"
                + "files: {}\n" + TOOL);
        String refused = capability("endpoint: \"https://catalog.example.com/mcp\"\n"
                + "files: { upload: true }\n" + TOOL);

        List<Error> errors = validate(accepted);
        assertTrue(errors.isEmpty(), errors::toString);
        assertFalse(validate(refused).isEmpty(), "Out-of-band uploads are not declared");
    }

    @Test
    void runtimeShouldReadSearchDiscoveryAndItsSearchTool() throws Exception {
        McpClientSpec spec = consumed(capability("endpoint: \"https://catalog.example.com/mcp\"\n"
                + "discovery: { mode: search, searchTool: search_tools }\n" + TOOL));

        assertTrue(spec.isDiscoverySearch());
        assertTrue(spec.isDiscoveryVerify(), "A search verifies the declared tools too");
        assertEquals("search_tools", spec.searchTool());
        assertNull(spec.getDiscoveryCard());
    }

    @Test
    void runtimeShouldDefaultTheSearchToolToIkanosOwn() throws Exception {
        McpClientSpec spec = consumed(capability("endpoint: \"https://catalog.example.com/mcp\"\n"
                + "discovery: search\n" + TOOL));

        assertEquals(McpClientSpec.DEFAULT_SEARCH_TOOL, spec.searchTool());
    }

    @Test
    void runtimeShouldReadTheFilesSwitchAndTheToolOptIns() throws Exception {
        McpClientSpec spec = consumed(capability("endpoint: \"https://catalog.example.com/mcp\"\n"
                + "files: {}\n" + TOOL));

        assertNotNull(spec.getFiles());
        McpClientToolSpec tool = spec.getTools().get("draft");
        assertTrue(tool.maySample());
        assertTrue(tool.mayListRoots());
        assertFalse(tool.mayElicit());
        assertTrue(tool.mayAskCaller());
    }

    @Test
    void runtimeShouldWriteASearchToolBackInTheDiscoveryObject() throws Exception {
        McpClientSpec spec = consumed(capability("endpoint: \"https://catalog.example.com/mcp\"\n"
                + "discovery: { mode: search, searchTool: search_tools }\n" + TOOL));

        String written = JSON.writeValueAsString(spec);

        assertTrue(written.contains("\"searchTool\":\"search_tools\""), written);
        assertFalse(written.contains("\"card\""), written);
    }

    @Test
    void runtimeShouldWriteTheFilesSwitchBackAsAnEmptyObject() throws Exception {
        IkanosSpec spec = YAML.readValue(capability(
                "endpoint: \"https://catalog.example.com/mcp\"\nfiles: {}\n" + TOOL),
                IkanosSpec.class);

        String written = JSON.writeValueAsString(spec);

        assertTrue(written.contains("\"files\":{}"), written);
        assertEquals(written, JSON.writeValueAsString(
                JSON.readValue(written, IkanosSpec.class)), "The spec writes back as it reads");
    }
}
