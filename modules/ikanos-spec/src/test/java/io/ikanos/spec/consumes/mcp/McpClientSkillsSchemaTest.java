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
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * The skills and resource subscriptions of {@code consumes: type: mcp}, and the {@code call} of
 * an exposed MCP skill: what the schema accepts, and what the runtime reads.
 */
class McpClientSkillsSchemaTest {

    private static final YAMLMapper YAML = IkanosMappers.yaml();
    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = McpClientSkillsSchemaTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in, "schemas/ikanos-schema.json must be on the test classpath");
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(JSON.readTree(in));
        }
    }

    /**
     * A capability whose consumed adapter is {@code consumed}, and whose exposed skill
     * {@code guide} is {@code exposedSkill}, each at the indent of its keys.
     */
    private static String capability(String consumed, String exposedSkill) {
        return """
                ikanos: "%s"
                info:
                  title: "MCP client"
                  description: "MCP client schema test"
                capability:
                  consumes:
                    - type: mcp
                      namespace: docs
                      endpoint: "https://docs.example.com/mcp"
                %s
                  exposes:
                    - type: mcp
                      namespace: docs-mcp
                      port: 3001
                      skills:
                        guide:
                          description: "Our guide"
                %s
                """.formatted(IKANOS, consumed.indent(6).stripTrailing(),
                exposedSkill.indent(10).stripTrailing());
    }

    private static final String SKILLS = """
            skills:
              invoicing:
                description: "How to invoice"
                pin: "2.1.0"
              refunds:
                description: "How to refund"
                uri: "skill://acme/billing/refunds/SKILL.md"
            """;

    private static final String CALL = "call: docs.invoicing\n";

    private static List<Error> validate(String yaml) throws Exception {
        return schema.validate(YAML.readTree(yaml));
    }

    private static IkanosSpec runtime(String yaml) throws Exception {
        return YAML.readValue(yaml, IkanosSpec.class);
    }

    @Test
    void skillsWithoutToolsShouldPassAndReadAtRuntime() throws Exception {
        String yaml = capability(SKILLS, CALL);

        assertTrue(validate(yaml).isEmpty(), validate(yaml).toString());
        IkanosSpec spec = runtime(yaml);
        McpClientSpec client = (McpClientSpec) spec.getCapability().getConsumes().get(0);
        McpClientSkillSpec invoicing = client.getSkills().get("invoicing");
        assertEquals("invoicing", invoicing.getName());
        assertEquals("2.1.0", invoicing.getPin());
        assertEquals("skill://invoicing/SKILL.md", invoicing.skillUri());
        assertEquals("skill://acme/billing/refunds/SKILL.md",
                client.getSkills().get("refunds").skillUri());
        assertEquals("docs.invoicing", ((McpServerSpec) spec.getCapability().getExposes()
                .get(0)).getSkills().get("guide").getCall());
    }

    @Test
    void skillWithAnUnknownPropertyShouldFailSchemaValidation() throws Exception {
        String yaml = capability(SKILLS.replace("pin: \"2.1.0\"", "version: \"2.1.0\""), CALL);

        assertFalse(validate(yaml).isEmpty());
    }

    @Test
    void skillNameThatIsNotKebabCaseShouldFailSchemaValidation() throws Exception {
        String yaml = capability(SKILLS.replace("invoicing:", "Invoicing:"), CALL);

        assertFalse(validate(yaml).isEmpty());
    }

    @Test
    void exposedSkillWithCallAndLocationShouldFailSchemaValidation() throws Exception {
        String yaml = capability(SKILLS, CALL + "location: \"file:///skills/guide\"\n");

        assertFalse(validate(yaml).isEmpty());
    }

    @Test
    void exposedSkillWithACallThatIsNotQualifiedShouldFailSchemaValidation() throws Exception {
        String yaml = capability(SKILLS, "call: invoicing\n");

        assertFalse(validate(yaml).isEmpty());
    }

    @Test
    void subscribeShouldPassAndReadAtRuntime() throws Exception {
        String yaml = capability("""
                resources:
                  status:
                    uri: "status://now"
                    description: "The status now"
                    subscribe: true
                """ + SKILLS, CALL);

        assertTrue(validate(yaml).isEmpty(), validate(yaml).toString());
        McpClientSpec client = (McpClientSpec) runtime(yaml).getCapability().getConsumes()
                .get(0);
        assertTrue(client.getResources().get("status").isSubscribe());
    }

    @Test
    void subscribeThatIsNotABooleanShouldFailSchemaValidation() throws Exception {
        String yaml = capability("""
                resources:
                  status:
                    uri: "status://now"
                    description: "The status now"
                    subscribe: "yes"
                """ + SKILLS, CALL);

        assertFalse(validate(yaml).isEmpty());
    }

    @Test
    void subscribeOnAUriTemplateShouldFailSchemaValidation() throws Exception {
        String yaml = capability("""
                resources:
                  status:
                    uri: "status://{region}"
                    description: "The status of a region"
                    subscribe: true
                """ + SKILLS, CALL);

        assertFalse(validate(yaml).isEmpty());
    }
}
