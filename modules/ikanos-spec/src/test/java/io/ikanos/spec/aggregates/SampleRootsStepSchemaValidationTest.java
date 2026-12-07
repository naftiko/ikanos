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
package io.ikanos.spec.aggregates;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.OperationStepRootsSpec;
import io.ikanos.spec.util.OperationStepSampleSpec;
import io.ikanos.spec.util.OperationStepSpec;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Validates the {@code sample} and {@code roots} steps (#1211) against the schema, and reads
 * them into the spec model.
 */
class SampleRootsStepSchemaValidationTest {

    private static final YAMLMapper YAML = IkanosMappers.yaml();
    private static final ObjectMapper JSON = IkanosMappers.json();
    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = SampleRootsStepSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in, "schemas/ikanos-schema.json must be on the test classpath");
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(JSON.readTree(in));
        }
    }

    private static String yaml(String steps) {
        return """
                ikanos: "%s"
                info:
                  title: "Sample and roots steps"
                  description: "sample and roots step test"
                capability:
                  exposes:
                  - type: mcp
                    address: localhost
                    port: 9316
                    namespace: support-desk
                    description: Support desk
                    tools:
                      draft:
                        description: Draft a reply
                        steps:
                %s
                """.formatted(VersionHelper.getSchemaVersion(),
                        list(steps).indent(10).stripTrailing());
    }

    /** The steps of a fragment written as a map keyed by name, as the ordered list. */
    private static String list(String steps) {
        return steps.replaceAll("(?m)^([\\w-]+):$", "- name: $1");
    }

    private static final String SAMPLE = """
            draft:
              type: sample
              requestKey: reply
              systemPrompt: You answer for the support team.
              messages:
              - role: user
                text: "Draft a reply to: {{ticket}}"
              - role: assistant
                text: Here is a draft.
              maxTokens: 400
              temperature: 0.3
              stopSequences: ["END"]
              modelPreferences:
                hints:
                - name: claude
                costPriority: 0.2
                speedPriority: 0.5
                intelligencePriority: 0.9
            workspace:
              type: roots
              requestKey: client_roots
            """;

    private static List<Error> validate(String steps) throws Exception {
        return schema.validate(YAML.readTree(yaml(steps)));
    }

    @Test
    void schemaShouldAcceptSampleAndRootsSteps() throws Exception {
        List<Error> errors = validate(SAMPLE);
        assertTrue(errors.isEmpty(), "Expected no errors, got: " + errors);
    }

    @Test
    void schemaShouldAcceptARootsStepWithoutARequestKey() throws Exception {
        List<Error> errors = validate("workspace:\n  type: roots\n");
        assertTrue(errors.isEmpty(), "Expected no errors, got: " + errors);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        // no messages
        "draft:\n  type: sample\n  maxTokens: 10\n",
        // empty messages
        "draft:\n  type: sample\n  messages: []\n  maxTokens: 10\n",
        // no maxTokens
        "draft:\n  type: sample\n  messages:\n  - role: user\n    text: hi\n",
        // maxTokens below 1
        "draft:\n  type: sample\n  messages:\n  - role: user\n    text: hi\n  maxTokens: 0\n",
        // a role MCP does not know
        "draft:\n  type: sample\n  messages:\n  - role: system\n    text: hi\n  maxTokens: 10\n",
        // a message without text
        "draft:\n  type: sample\n  messages:\n  - role: user\n  maxTokens: 10\n",
        // a priority above 1
        "draft:\n  type: sample\n  messages:\n  - role: user\n    text: hi\n  maxTokens: 10\n"
                + "  modelPreferences:\n    costPriority: 2\n",
        // an unknown member
        "draft:\n  type: sample\n  messages:\n  - role: user\n    text: hi\n  maxTokens: 10\n"
                + "  fields: {}\n",
        // a requestKey with '/'
        "workspace:\n  type: roots\n  requestKey: steps/roots\n",
        // a roots step takes nothing else
        "workspace:\n  type: roots\n  message: Which roots?\n"
    })
    void schemaShouldRejectAnInvalidStep(String steps) throws Exception {
        assertFalse(validate(steps).isEmpty(), steps + " must be rejected");
    }

    @Test
    void theSpecShouldReadBothSteps() throws Exception {
        IkanosSpec spec = YAML.readValue(yaml(SAMPLE), IkanosSpec.class);
        McpServerSpec mcp = (McpServerSpec) spec.getCapability().getExposes().get(0);
        var steps = mcp.getTools().get("draft").getSteps();

        OperationStepSampleSpec sample = assertInstanceOf(OperationStepSampleSpec.class,
                steps.get("draft"));
        assertEquals("reply", sample.getRequestKey());
        assertEquals(2, sample.getMessages().size());
        assertEquals("assistant", sample.getMessages().get(1).getRole());
        assertEquals(400, sample.getMaxTokens());
        assertEquals(0.3, sample.getTemperature());
        assertEquals(List.of("END"), sample.getStopSequences());
        assertEquals(0.9, ((Number) sample.getModelPreferences().get("intelligencePriority"))
                .doubleValue());
        OperationStepSpec roots = steps.get("workspace");
        assertInstanceOf(OperationStepRootsSpec.class, roots);
        assertEquals("client_roots", ((OperationStepRootsSpec) roots).getRequestKey());
    }

    @Test
    void theSpecShouldRefuseASampleStepWithoutMaxTokens() {
        String steps = "draft:\n  type: sample\n  messages:\n  - role: user\n    text: hi\n";
        Exception refused = assertThrows(Exception.class,
                () -> YAML.readValue(yaml(steps), IkanosSpec.class));

        String message = String.valueOf(refused.getMessage());
        assertTrue(message.contains("maxTokens"), message);
    }
}
