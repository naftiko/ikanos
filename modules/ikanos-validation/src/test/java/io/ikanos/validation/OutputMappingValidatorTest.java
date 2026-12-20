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
package io.ikanos.validation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.List;
import org.junit.jupiter.api.Test;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * Unit tests for the load-time checks of output mappings (#1104).
 */
class OutputMappingValidatorTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    @Test
    void findErrorsShouldAcceptAnInputPlaceholderInAFilter() throws Exception {
        IkanosSpec spec = tool("""
                inputParameters:
                  number: { type: string, description: "Invoice number." }
                outputParameters:
                  - type: object
                    mapping: "$.invoices[?(@.number == {{number}})]"
                    select: single
                """, "");

        assertEquals(List.of(), OutputMappingValidator.findErrors(spec));
        assertEquals(List.of(), OutputMappingValidator.findWarnings(spec));
    }

    @Test
    void findErrorsShouldRejectAMappingThatDoesNotCompile() throws Exception {
        IkanosSpec spec = tool("""
                outputParameters:
                  - type: string
                    mapping: "$.invoices[?(@.number == )]"
                """, "");

        List<String> errors = OutputMappingValidator.findErrors(spec);

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.get(0).startsWith("MCP adapter 'billing', tool 'find-invoice': mapping"
                + " '$.invoices[?(@.number == )]' is not a valid JSONPath: "), errors::toString);
    }

    @Test
    void findErrorsShouldRejectAPlaceholderOutsideAFilterInANestedOutput() throws Exception {
        IkanosSpec spec = tool("""
                inputParameters:
                  key: { type: string, description: "Key." }
                outputParameters:
                  - type: object
                    properties:
                      value: { type: string, mapping: "$.values.{{key}}" }
                """, "");

        List<String> errors = OutputMappingValidator.findErrors(spec);

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.get(0).contains("is outside a filter"), errors::toString);
    }

    @Test
    void findWarningsShouldReportAPlaceholderThatNamesNoInput() throws Exception {
        IkanosSpec spec = tool("""
                inputParameters:
                  number: { type: string, description: "Invoice number." }
                outputParameters:
                  - type: object
                    mapping: "$.invoices[?(@.number == {{numbr}})]"
                """, "");

        assertEquals(List.of("MCP adapter 'billing', tool 'find-invoice': placeholder {{numbr}}"
                + " in mapping '$.invoices[?(@.number == {{numbr}})]' names no declared input, so"
                + " it reads null unless one is passed."),
                OutputMappingValidator.findWarnings(spec));
    }

    @Test
    void findErrorsShouldRejectAPlaceholderInAConsumedOutput() throws Exception {
        IkanosSpec spec = tool("""
                outputParameters:
                  - type: object
                    mapping: "$"
                """, """
                              outputParameters:
                                - name: first
                                  type: string
                                  value: "$.invoices[?(@.number == {{number}})].id"
                """);

        List<String> errors = OutputMappingValidator.findErrors(spec);

        assertEquals(List.of("Consumed adapter 'lago', operation 'list-invoices': mapping"
                + " '$.invoices[?(@.number == {{number}})].id' reads an input, which only the"
                + " outputs of an MCP tool, MCP resource, REST operation or aggregate flow can"
                + " do."), errors);
    }

    @Test
    void validateShouldFailTheLoadWithTheErrors() throws Exception {
        IkanosSpec spec = tool("""
                outputParameters:
                  - type: string
                    mapping: "$.a[?(@[{{x}}] == 1)]"
                """, "");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> OutputMappingValidator.validate(spec));

        assertTrue(e.getMessage().contains("is where a property name goes"), e::getMessage);
    }

    @Test
    void findErrorsShouldRequireBracketNotationInAMappingThatReadsAnInput() throws Exception {
        IkanosSpec spec = tool("""
                inputParameters:
                  sku: { type: string, description: "SKU." }
                outputParameters:
                  - type: object
                    mapping: "$.order lines[?(@.sku=={{sku}})]"
                    select: first
                """, "");

        List<String> errors = OutputMappingValidator.findErrors(spec);

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.get(0).endsWith("Write a property name with spaces in bracket"
                + " notation, such as $['order lines'], in a mapping that reads an input."),
                errors::toString);
    }

    @Test
    void findErrorsShouldAcceptSelectingTheListOneMatchHolds() throws Exception {
        IkanosSpec spec = tool("""
                inputParameters:
                  group: { type: string, description: "Group name." }
                outputParameters:
                  - type: array
                    mapping: "$.groups[?(@.name == {{group}})].members"
                    select: single
                    items: { type: string }
                """, "");

        assertEquals(List.of(), OutputMappingValidator.findErrors(spec));
    }

    @Test
    void findErrorsShouldRejectSelectingOneElementOfAFilterForAnArrayOutput() throws Exception {
        IkanosSpec spec = tool("""
                inputParameters:
                  code: { type: string, description: "Code." }
                outputParameters:
                  - type: array
                    mapping: "$.items[?(@.code == {{code}})]"
                    select: first
                    items: { type: object }
                  - type: array
                    mapping: "$.items[*]"
                    select: single
                    items: { type: object }
                """, "");

        List<String> errors = OutputMappingValidator.findErrors(spec);

        assertEquals(2, errors.size(), errors::toString);
        assertTrue(errors.get(0).contains("'select: first' on an array output keeps one match"),
                errors::toString);
        assertTrue(errors.get(1).contains("'select: single' on an array output"),
                errors::toString);
    }

    @Test
    void findErrorsShouldAcceptSelectingAllOfAFilterForAnArrayOutput() throws Exception {
        IkanosSpec spec = tool("""
                inputParameters:
                  code: { type: string, description: "Code." }
                outputParameters:
                  - type: array
                    mapping: "$.items[?(@.code == {{code}})]"
                    select: all
                    items: { type: object }
                """, "");

        assertEquals(List.of(), OutputMappingValidator.findErrors(spec));
    }

    @Test
    void findErrorsShouldRejectSelectOnAnOutputObjectWithProperties() throws Exception {
        IkanosSpec spec = tool("""
                inputParameters:
                  number: { type: string, description: "Invoice number." }
                outputParameters:
                  - type: object
                    mapping: "$.invoices[?(@.number == {{number}})]"
                    select: single
                    properties:
                      total: { type: number, mapping: "$.total" }
                """, "");

        List<String> errors = OutputMappingValidator.findErrors(spec);

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.get(0).contains("never through its mapping"), errors::toString);
    }

    @Test
    void findErrorsShouldRejectSelectOnObjectItemsWithProperties() throws Exception {
        IkanosSpec spec = tool("""
                outputParameters:
                  - type: array
                    mapping: "$.invoices"
                    items:
                      type: object
                      mapping: "$.lines"
                      select: first
                      properties:
                        total: { type: number, mapping: "$.total" }
                """, "");

        List<String> errors = OutputMappingValidator.findErrors(spec);

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.get(0).contains("never through its mapping"), errors::toString);
    }

    @Test
    void findErrorsShouldAcceptASelectedObjectUnderAProperty() throws Exception {
        IkanosSpec spec = tool("""
                inputParameters:
                  number: { type: string, description: "Invoice number." }
                outputParameters:
                  - type: object
                    properties:
                      invoice:
                        type: object
                        mapping: "$.invoices[?(@.number == {{number}})]"
                        select: single
                        properties:
                          total: { type: number, mapping: "$.total" }
                """, "");

        assertEquals(List.of(), OutputMappingValidator.findErrors(spec));
    }

    @Test
    void findWarningsShouldNotReportAFlowInputReadByARefUnitThatOnlySetsWith() throws Exception {
        String yaml = """
                ikanos: "%s"
                capability:
                  aggregates:
                    - namespace: billing
                      flows:
                        find-invoice:
                          description: "Find an invoice by its number."
                          inputParameters:
                            number: { type: string, description: "Invoice number." }
                            status: { type: string, description: "Invoice status." }
                          call: lago.list-invoices
                  exposes:
                    - type: mcp
                      port: 3000
                      namespace: billing-mcp
                      tools:
                        find-invoice:
                          description: "Find an invoice by its number."
                          ref: billing.find-invoice
                          with:
                            status: finalized
                          outputParameters:
                            - type: object
                              mapping: "$.invoices[?(@.number == {{number}})]"
                              select: single
                    - type: rest
                      address: localhost
                      port: 0
                      namespace: billing-api
                      resources:
                        invoices:
                          path: "/invoices"
                          operations:
                            find-invoice:
                              method: GET
                              ref: billing.find-invoice
                              with:
                                status: finalized
                              outputParameters:
                                - type: object
                                  mapping: "$.invoices[?(@.number == {{number}})]"
                                  select: single
                  consumes:
                    - type: http
                      namespace: lago
                      baseUri: "https://api.example.com"
                      resources:
                        invoices:
                          path: "/invoices"
                          operations:
                            list-invoices:
                              method: GET
                """.formatted(IKANOS);
        IkanosSpec spec = IkanosMappers.yaml().readValue(yaml, IkanosSpec.class);

        assertEquals(List.of(), OutputMappingValidator.findErrors(spec));
        assertEquals(List.of(), OutputMappingValidator.findWarnings(spec));
    }

    @Test
    void findErrorsShouldIgnoreStaticMockValuesThatStartWithADollar() throws Exception {
        String yaml = """
                ikanos: "%s"
                capability:
                  aggregates:
                    - namespace: shop
                      flows:
                        quote:
                          description: "Quote a price."
                          outputParameters:
                            - name: price
                              type: string
                              value: "$9.99"
                  exposes:
                    - type: mcp
                      port: 3000
                      namespace: shop-mcp
                      tools:
                        get-price:
                          description: "Get the price."
                          inputParameters:
                            amount: { type: string, description: "Amount." }
                          outputParameters:
                            price: { type: string, value: "$9.99" }
                            total: { type: string, value: "${{amount}}" }
                    - type: rest
                      address: localhost
                      port: 0
                      namespace: shop-api
                      resources:
                        prices:
                          path: "/prices"
                          operations:
                            get-price:
                              method: GET
                              outputParameters:
                                - name: price
                                  type: string
                                  value: "$USD"
                """.formatted(IKANOS);
        IkanosSpec spec = IkanosMappers.yaml().readValue(yaml, IkanosSpec.class);

        assertEquals(List.of(), OutputMappingValidator.findErrors(spec));
        assertEquals(List.of(), OutputMappingValidator.findWarnings(spec));
    }

    @Test
    void findErrorsShouldIgnoreAStaticValueThatStartsWithADollarInACallOutput()
            throws Exception {
        IkanosSpec spec = tool("""
                outputParameters:
                  - type: object
                    properties:
                      id: { type: string, mapping: "$.id" }
                      currency: { type: string, value: "$USD" }
                """, "");

        assertEquals(List.of(), OutputMappingValidator.findErrors(spec));
    }

    @Test
    void findErrorsShouldStillCheckAConsumedValueThatStartsWithADollar() throws Exception {
        IkanosSpec spec = tool("""
                outputParameters:
                  - type: object
                    mapping: "$"
                """, """
                              outputParameters:
                                - name: first
                                  type: string
                                  value: "$.invoices[?(@.number == )]"
                """);

        List<String> errors = OutputMappingValidator.findErrors(spec);

        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.get(0).contains("is not a valid JSONPath"), errors::toString);
    }

    @Test
    void findErrorsShouldRejectAStepOutputMappingThatDoesNotCompile() throws Exception {
        IkanosSpec spec = steps("""
                - name: list
                  type: call
                  what: lago.list-invoices
                  outputParameters:
                    - type: array
                      mapping: "$.invoices[?(@.number == )]"
                """);

        assertEquals(List.of("MCP adapter 'billing', tool 'find-invoice', step 'list': mapping"
                + " '$.invoices[?(@.number == )]' is not a valid JSONPath: "),
                OutputMappingValidator.findErrors(spec).stream()
                        .map(error -> error.substring(0, error.indexOf("JSONPath: ") + 10))
                        .toList());
    }

    @Test
    void findWarningsShouldAcceptAStepOutputPlaceholderThatNamesAnInputOrAStep()
            throws Exception {
        IkanosSpec spec = steps("""
                - name: list
                  type: call
                  what: lago.list-invoices
                - name: pick
                  type: call
                  what: lago.list-invoices
                  outputParameters:
                    - type: object
                      mapping: "$.invoices[?(@.number == {{number}} || @.id == {{list.id}})]"
                      select: first
                    - type: object
                      mapping: "$.invoices[?(@.number == {{numbr}})]"
                """);

        assertEquals(List.of(), OutputMappingValidator.findErrors(spec));
        assertEquals(List.of("MCP adapter 'billing', tool 'find-invoice', step 'pick':"
                + " placeholder {{numbr}} in mapping '$.invoices[?(@.number == {{numbr}})]' names"
                + " no declared input, so it reads null unless one is passed."),
                OutputMappingValidator.findWarnings(spec));
    }

    @Test
    void findWarningsShouldCheckThePlaceholdersOfAPromptStepOutput() throws Exception {
        IkanosSpec spec = IkanosMappers.yaml().readValue("""
                ikanos: "%s"
                capability:
                  consumes:
                    - type: http
                      namespace: lago
                      baseUri: "https://api.example.com"
                      resources:
                        invoices:
                          path: "/invoices"
                          operations:
                            list-invoices:
                              method: GET
                  exposes:
                    - type: mcp
                      port: 3000
                      namespace: billing
                      prompts:
                        invoice-brief:
                          title: "Invoice brief"
                          description: "Brief an invoice."
                          arguments:
                            number:
                              description: "Invoice number."
                          steps:
                            - name: invoice
                              type: call
                              what: lago.list-invoices
                              outputParameters:
                                - type: object
                                  mapping: "$.invoices[?(@.number == {{number}})]"
                                  select: first
                                - type: object
                                  mapping: "$.invoices[?(@.number == {{numbr}})]"
                          template:
                            - role: user
                              content: "Brief {{invoice.id}}."
                """.formatted(IKANOS), IkanosSpec.class);

        assertEquals(List.of(), OutputMappingValidator.findErrors(spec));
        assertEquals(List.of("MCP adapter 'billing', prompt 'invoice-brief', step 'invoice':"
                + " placeholder {{numbr}} in mapping '$.invoices[?(@.number == {{numbr}})]' names"
                + " no declared input, so it reads null unless one is passed."),
                OutputMappingValidator.findWarnings(spec));
    }

    /** A steps-mode tool with input {@code number}, running {@code steps}. */
    private static IkanosSpec steps(String steps) throws Exception {
        String yaml = """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: http
                      namespace: lago
                      baseUri: "https://api.example.com"
                      resources:
                        invoices:
                          path: "/invoices"
                          operations:
                            list-invoices:
                              method: GET
                  exposes:
                    - type: mcp
                      port: 3000
                      namespace: billing
                      tools:
                        find-invoice:
                          description: "Find an invoice by its number."
                          inputParameters:
                            number: { type: string, description: "Invoice number." }
                          steps:
                %s""".formatted(IKANOS, steps.indent(12).stripTrailing());
        return IkanosMappers.yaml().readValue(yaml, IkanosSpec.class);
    }

    private static IkanosSpec tool(String toolBody, String consumedOperationExtra)
            throws Exception {
        String yaml = """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: http
                      namespace: lago
                      baseUri: "https://api.example.com"
                      resources:
                        invoices:
                          path: "/invoices"
                          operations:
                            list-invoices:
                              method: GET
                %s
                  exposes:
                    - type: mcp
                      port: 3000
                      namespace: billing
                      tools:
                        find-invoice:
                          description: "Find an invoice by its number."
                          call: lago.list-invoices
                %s""".formatted(IKANOS, consumedOperationExtra.stripTrailing(),
                toolBody.indent(10).stripTrailing());
        return IkanosMappers.yaml().readValue(yaml, IkanosSpec.class);
    }
}
