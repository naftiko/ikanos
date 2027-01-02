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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Validates the bounded JSON Schema subset allowed on MCP tool input parameters (#852).
 */
class McpToolInputSchemaValidationTest {

    private static final YAMLMapper YAML = IkanosMappers.yaml();
    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = McpToolInputSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in, "schemas/ikanos-schema.json must be on the test classpath");
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(JSON.readTree(in));
        }
    }

    private static List<Error> validateTool(String inputParameters) throws Exception {
        String yaml = """
                ikanos: "%s"
                info:
                  title: "Nested inputs"
                  description: "Nested MCP tool input schema test"
                capability:
                  consumes:
                    - type: "http"
                      namespace: "billing"
                      baseUri: "https://api.billing.test"
                      resources:
                        invoices:
                          path: "/invoices"
                          operations:
                            create-invoice:
                              method: "POST"
                  exposes:
                    - type: "mcp"
                      namespace: "billing-mcp"
                      port: 3001
                      tools:
                        create-invoice:
                          description: "Create an invoice."
                          call: "billing.create-invoice"
                          inputParameters:
                %s
                """.formatted(IKANOS, indent(inputParameters, 12));
        JsonNode data = YAML.readTree(yaml);
        return schema.validate(data);
    }

    private static String indent(String block, int spaces) {
        String pad = " ".repeat(spaces);
        StringBuilder out = new StringBuilder();
        for (String line : block.strip().split("\n")) {
            out.append(pad).append(line).append('\n');
        }
        return out.toString().stripTrailing();
    }

    @Test
    void schemaShouldAcceptLengthsAndPatternAtEveryLevel() throws Exception {
        List<Error> errors = validateTool("""
                key:
                  description: "Variable name."
                  minLength: 1
                  maxLength: 255
                  pattern: "^[A-Za-z0-9_]+$"
                labels:
                  type: "array"
                  description: "Labels."
                  items: { type: "string", minLength: 1, maxLength: 25, pattern: "^[a-z]+$" }
                """);
        assertTrue(errors.isEmpty(), "Expected no errors, got: " + errors);
    }

    @Test
    void schemaShouldRejectALengthThatIsNotAWholeNumberOfAtLeastZero() throws Exception {
        assertFalse(validateTool("""
                key: { description: "Variable name.", maxLength: -1 }
                """).isEmpty());
        assertFalse(validateTool("""
                key: { description: "Variable name.", minLength: "1" }
                """).isEmpty());
    }

    @Test
    void schemaShouldAcceptArrayOfObjectsWithRequiredProperties() throws Exception {
        List<Error> errors = validateTool("""
                fees:
                  type: "array"
                  description: "Fees to bill."
                  items:
                    type: "object"
                    properties:
                      add_on_code: { type: "string", description: "Add-on code." }
                      units: { type: "number", minimum: 0 }
                      tags: { type: "array", items: { type: "string" } }
                    required: ["add_on_code", "units"]
                    additionalProperties: false
                """);
        assertTrue(errors.isEmpty(), "Expected no errors, got: " + errors);
    }

    @Test
    void schemaShouldAcceptObjectWithPropertiesAndRequiredProperties() throws Exception {
        List<Error> errors = validateTool("""
                customer:
                  type: "object"
                  description: "Customer."
                  required: false
                  properties:
                    external_id: { type: "string" }
                    country: { type: "string", enum: ["FR", "US"] }
                  requiredProperties: ["external_id"]
                  additionalProperties: true
                """);
        assertTrue(errors.isEmpty(), "Expected no errors, got: " + errors);
    }

    @Test
    void schemaShouldAcceptEnumFormatMinimumAndMaximum() throws Exception {
        List<Error> errors = validateTool("""
                status:
                  type: "string"
                  description: "Status."
                  enum: ["draft", "finalized"]
                issued_after:
                  type: "string"
                  description: "Date."
                  format: "date"
                page_size:
                  type: "integer"
                  description: "Page size."
                  minimum: 1
                  maximum: 100
                """);
        assertTrue(errors.isEmpty(), "Expected no errors, got: " + errors);
    }

    @Test
    void schemaShouldAcceptExamplesOnParametersAndNestedProperties() throws Exception {
        List<Error> errors = validateTool("""
                severity:
                  type: "string"
                  description: "Severity."
                  enum: ["sev1", "sev2"]
                  examples: ["sev2"]
                page_size:
                  type: "integer"
                  description: "Page size."
                  examples: [25]
                labels:
                  type: "object"
                  description: "Labels."
                  properties:
                    team: { type: "string", examples: ["payments"] }
                    urgent: { type: "boolean", examples: [true] }
                """);
        assertTrue(errors.isEmpty(), "Expected no errors, got: " + errors);
    }

    @Test
    @DisplayName("The shipped example capability-mcp-tool-input-examples.yml validates")
    void schemaShouldAcceptTheShippedInputExamplesCapability() throws Exception {
        JsonNode document;
        try (InputStream in = getClass().getClassLoader()
                .getResourceAsStream("schemas/examples/capability-mcp-tool-input-examples.yml")) {
            assertNotNull(in, "the shipped example must be on the classpath");
            document = YAML.readTree(in);
        }
        List<Error> errors = schema.validate(document);
        assertTrue(errors.isEmpty(), "Expected no errors, got: " + errors);
    }

    @Test
    void schemaShouldAcceptExamplesBesideADefault() throws Exception {
        List<Error> errors = validateTool("""
                limit:
                  type: "integer"
                  description: "Page size."
                  default: 20
                  examples: [50]
                """);
        assertTrue(errors.isEmpty(), "Expected no errors, got: " + errors);
    }

    @Test
    void schemaShouldRejectAnObjectExample() throws Exception {
        List<Error> errors = validateTool("""
                labels:
                  type: "object"
                  description: "Labels."
                  examples:
                    - team: "payments"
                """);
        assertFalse(errors.isEmpty(), "Examples are scalar values; object examples go on properties");
    }

    @Test
    void schemaShouldRejectAnEmptyExamplesList() throws Exception {
        List<Error> errors = validateTool("""
                severity:
                  type: "string"
                  description: "Severity."
                  examples: []
                """);
        assertFalse(errors.isEmpty(), "An examples list holds at least one value");
    }

    @Test
    void schemaShouldRejectRequiredArrayAtParameterLevel() throws Exception {
        List<Error> errors = validateTool("""
                customer:
                  type: "object"
                  description: "Customer."
                  properties:
                    external_id: { type: "string" }
                  required: ["external_id"]
                """);
        assertFalse(errors.isEmpty(),
                "Parameter-level required is a boolean; requiredProperties lists properties");
    }

    @Test
    void schemaShouldRejectBooleanRequiredInsideNestedSchema() throws Exception {
        List<Error> errors = validateTool("""
                fees:
                  type: "array"
                  description: "Fees."
                  items:
                    type: "object"
                    properties:
                      code: { type: "string", required: true }
                """);
        assertFalse(errors.isEmpty(), "Nested required must be an array of property names");
    }

    @Test
    void schemaShouldRejectUnknownKeywordInsideNestedSchema() throws Exception {
        List<Error> errors = validateTool("""
                fees:
                  type: "array"
                  description: "Fees."
                  items:
                    type: "object"
                    $ref: "https://evil.test/schema.json"
                """);
        assertFalse(errors.isEmpty(), "Only the bounded subset is allowed in nested schemas");
    }

    @Test
    void schemaShouldAcceptDefaultOfEveryJsonTypeOnToolParameter() throws Exception {
        List<Error> errors = validateTool("""
                period:
                  type: "string"
                  description: "Period."
                  required: false
                  default: "LAST_90DAYS"
                size:
                  type: "integer"
                  description: "Page size."
                  required: false
                  default: 200
                ratio:
                  type: "number"
                  description: "Ratio."
                  required: false
                  default: 0.5
                draft:
                  type: "boolean"
                  description: "Draft."
                  required: false
                  default: false
                tags:
                  type: "array"
                  description: "Tags."
                  required: false
                  items: { type: "string" }
                  default: ["a", "b"]
                filter:
                  type: "object"
                  description: "Filter."
                  required: false
                  default: { status: "open" }
                """);
        assertTrue(errors.isEmpty(), "#979: expected no errors, got: " + errors);
    }

    @Test
    void schemaShouldRejectDefaultInsideNestedSchema() throws Exception {
        List<Error> errors = validateTool("""
                filter:
                  type: "object"
                  description: "Filter."
                  properties:
                    status: { type: "string", default: "open" }
                """);
        assertFalse(errors.isEmpty(),
                "#979: default applies to a whole tool argument only, not to a nested property");
    }

    @Test
    void schemaShouldRejectItemsWrittenAsList() throws Exception {
        List<Error> errors = validateTool("""
                tags:
                  type: "array"
                  description: "Tags."
                  items:
                    - type: "string"
                """);
        assertFalse(errors.isEmpty(), "items is a single schema object");
    }

    @Test
    void schemaShouldAcceptNestedInputsOnAggregateFlow() throws Exception {
        String yaml = """
                ikanos: "%s"
                info:
                  title: "Nested inputs"
                  description: "Nested inputs on an aggregate flow"
                capability:
                  aggregates:
                    - title: "Billing"
                      namespace: "billing-domain"
                      flows:
                        create-invoice:
                          description: "Create an invoice."
                          call: "billing.create-invoice"
                          inputParameters:
                            fees:
                              type: "array"
                              description: "Fees."
                              items:
                                type: "object"
                                properties:
                                  code: { type: "string" }
                                required: ["code"]
                  consumes:
                    - type: "http"
                      namespace: "billing"
                      baseUri: "https://api.billing.test"
                      resources:
                        invoices:
                          path: "/invoices"
                          operations:
                            create-invoice:
                              method: "POST"
                  exposes:
                    - type: "mcp"
                      namespace: "billing-mcp"
                      port: 3001
                      tools:
                        create-invoice:
                          ref: "billing-domain.create-invoice"
                """.formatted(IKANOS);
        List<Error> errors = schema.validate(YAML.readTree(yaml));
        assertTrue(errors.isEmpty(), "Expected no errors, got: " + errors);
    }

    @Test
    void schemaShouldAcceptToolInputWithoutType() throws Exception {
        List<Error> errors = validateTool("""
                owner:
                  description: "Repository owner."
                """);
        assertTrue(errors.isEmpty(), "type defaults to string (#986), got: " + errors);
    }

    @Test
    void schemaShouldDeclareStringAsDefaultToolInputType() throws Exception {
        try (InputStream in = McpToolInputSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            JsonNode parameter = JSON.readTree(in).path("$defs").path("McpToolInputParameterBase");
            assertEquals("string", parameter.path("properties").path("type").path("default")
                    .asString());
        }
    }

    @Test
    void schemaShouldStillRequireDescriptionOnToolInputWithoutType() throws Exception {
        List<Error> errors = validateTool("""
                owner:
                  required: false
                """);
        assertFalse(errors.isEmpty(), "description stays required");
    }

    @Test
    void schemaShouldStillRequireTypeInsideNestedSchema() throws Exception {
        List<Error> errors = validateTool("""
                fees:
                  type: "array"
                  description: "Fees."
                  items:
                    description: "A fee."
                """);
        assertFalse(errors.isEmpty(), "A nested schema is copied as written and keeps its type");
    }

    @Test
    void schemaShouldAcceptUntypedInputsOnAggregateFlowAndConsumedMcpTool() throws Exception {
        String yaml = """
                ikanos: "%s"
                info:
                  title: "Untyped inputs"
                  description: "Inputs without type on a flow and a consumed MCP tool"
                capability:
                  aggregates:
                    - title: "Search"
                      namespace: "search-domain"
                      flows:
                        search:
                          description: "Search upstream."
                          call: "upstream.search"
                          inputParameters:
                            query:
                              description: "Search text."
                  consumes:
                    - type: "mcp"
                      namespace: "upstream"
                      endpoint: "https://mcp.upstream.test/mcp"
                      tools:
                        search:
                          description: "Search upstream."
                          inputParameters:
                            query:
                              description: "Search text."
                  exposes:
                    - type: "mcp"
                      namespace: "search-mcp"
                      port: 3001
                      tools:
                        search:
                          ref: "search-domain.search"
                """.formatted(IKANOS);
        List<Error> errors = schema.validate(YAML.readTree(yaml));
        assertTrue(errors.isEmpty(), "Expected no errors, got: " + errors);
    }
}
