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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.aggregates.AggregateFlowSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.OperationStepCallSpec;
import io.ikanos.spec.util.OperationStepChoiceSpec;
import io.ikanos.spec.util.VersionHelper;

/**
 * Unit tests for schema references in mapped (call-mode) outputs, bound with {@code mappings}
 * by path (#1036): the expansion is the inline mapped output, and every binding mistake fails
 * the load.
 */
class MappedOutputDefinitionsExpanderTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private static final String SHIP = """
            definitions:
              schemas:
                ship-specs:
                  type: object
                  properties:
                    tonnage: { type: integer, description: "Gross tonnage." }
                ship:
                  type: object
                  properties:
                    imo: { type: string, format: imo }
                    specs: { schema: ship-specs }
                    crew:
                      type: array
                      items:
                        type: object
                        properties:
                          fullName: { type: string }
                    tags: { type: array, items: { type: string } }
            """;

    @Test
    void expandAllShouldBindASchemaToTheInlineMappedOutput() throws Exception {
        IkanosSpec bound = mcp(SHIP, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - schema: ship
                      mappings:
                        imo: "$.imo_number"
                        specs: "$.specs"
                        specs.tonnage: "$.gross_tonnage"
                        crew: "$.crew"
                        crew[].fullName: "$.name"
                        tags: "$.labels"
                """);
        IkanosSpec inline = mcp("", """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - type: object
                      properties:
                        imo: { type: string, mapping: "$.imo_number" }
                        specs:
                          type: object
                          mapping: "$.specs"
                          properties:
                            tonnage: { type: number, mapping: "$.gross_tonnage" }
                        crew:
                          type: array
                          mapping: "$.crew"
                          items:
                            type: object
                            properties:
                              fullName: { type: string, mapping: "$.name" }
                        tags:
                          type: array
                          mapping: "$.labels"
                          items: { type: string }
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(bound);
        DefinitionsExpander.expandAll(inline);

        assertEquals(List.of(), result.errors());
        assertEquals(outputs(inline, "get-ship"), outputs(bound, "get-ship"));
    }

    @Test
    void expandAllShouldBindASchemaUsedAsTheItemsOfAMappedArray() throws Exception {
        IkanosSpec bound = mcp(SHIP, """
                list-ships:
                  description: "List ships."
                  call: erp.list-ships
                  outputParameters:
                    - type: array
                      mapping: "$.ships"
                      items:
                        schema: ship
                        mappings:
                          imo: "$.imo_number"
                          specs.tonnage: "$.gross_tonnage"
                          crew: "$.crew"
                          crew[].fullName: "$.name"
                          tags: "$.labels"
                """);
        IkanosSpec inline = mcp("", """
                list-ships:
                  description: "List ships."
                  call: erp.list-ships
                  outputParameters:
                    - type: array
                      mapping: "$.ships"
                      items:
                        type: object
                        properties:
                          imo: { type: string, mapping: "$.imo_number" }
                          specs:
                            type: object
                            properties:
                              tonnage: { type: number, mapping: "$.gross_tonnage" }
                          crew:
                            type: array
                            mapping: "$.crew"
                            items:
                              type: object
                              properties:
                                fullName: { type: string, mapping: "$.name" }
                          tags:
                            type: array
                            mapping: "$.labels"
                            items: { type: string }
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(bound);
        DefinitionsExpander.expandAll(inline);

        assertEquals(List.of(), result.errors());
        assertEquals(outputs(inline, "list-ships"), outputs(bound, "list-ships"));
    }

    @Test
    void expandAllShouldBindASchemaUsedAsAPropertyWithItsOwnMapping() throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    owner:
                      type: object
                      properties:
                        name: { type: string }
                """, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - type: object
                      properties:
                        owner:
                          schema: owner
                          mapping: "$.registeredOwner"
                          mappings:
                            name: "$.legalName"
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertEquals(List.of(), result.errors());
        assertEquals("{\"type\":\"object\",\"properties\":{\"owner\":{\"type\":\"object\","
                + "\"mapping\":\"$.registeredOwner\",\"properties\":{\"name\":{\"type\":"
                + "\"string\",\"mapping\":\"$.legalName\"}}}}}", outputs(spec, "get-ship"));
    }

    @Test
    void expandAllShouldBindASchemaInACallModeFlow() throws Exception {
        IkanosSpec spec = read("""
                ikanos: "%s"
                capability:
                  aggregates:
                    - namespace: fleet
                      definitions:
                        schemas:
                          ship:
                            type: object
                            properties:
                              imo: { type: string }
                      flows:
                        get-ship:
                          description: "Get ship."
                          call: erp.get-ship
                          outputParameters:
                            - schema: ship
                              mappings:
                                imo: "$.imo_number"
                """.formatted(IKANOS));

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);
        AggregateFlowSpec flow = spec.getCapability().getAggregates().values().iterator().next()
                .getFlows().get("get-ship");

        assertEquals(List.of(), result.errors());
        assertEquals("[{\"type\":\"object\",\"properties\":{\"imo\":{\"type\":\"string\","
                + "\"mapping\":\"$.imo_number\"}}}]",
                IkanosMappers.json().writeValueAsString(flow.getOutputParameters()));
    }

    @Test
    void expandAllShouldNotWarnThatASchemaBoundInAMappedOutputIsUnused() throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                """, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - schema: ship
                      mappings:
                        imo: "$.imo_number"
                """);

        assertEquals(List.of(), DefinitionsExpander.expandAll(spec).warnings());
    }

    @Test
    void expandAllShouldRejectAnUnboundLeafOrArray() throws Exception {
        IkanosSpec spec = mcp(SHIP, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - schema: ship
                      mappings:
                        imo: "$.imo_number"
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output: 'schema: ship' leaves"
                + " paths unbound: [specs.tonnage, crew, crew[].fullName, tags]. Give each scalar,"
                + " array and object without properties a mapping in 'mappings' or"
                + " 'mappingSets'."), errors);
    }

    @Test
    void expandAllShouldRejectAPathThatTheSchemaDoesNotHave() throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                """, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - schema: ship
                      mappings:
                        imo: "$.imo_number"
                        flag: "$.flag"
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output: 'schema: ship' has no"
                + " path [flag]. Its paths are imo."), errors);
    }

    @Test
    void expandAllShouldRejectAValueThatIsNotAJsonPath() throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                """, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - schema: ship
                      mappings:
                        imo: "imo_number"
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output: 'schema: ship' binds"
                + " [imo] to a value that is not a JSONPath (starting with '$'). A static"
                + " 'value' is declared inline."), errors);
    }

    @Test
    void expandAllShouldRejectAnArraySchemaWithoutAMappingOfItsOwn() throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    tags:
                      type: array
                      items: { type: string }
                """, """
                get-tags:
                  description: "Get tags."
                  call: erp.get-tags
                  outputParameters:
                    - type: object
                      properties:
                        tags:
                          schema: tags
                          mappings:
                            "[]": "$.label"
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'get-tags', output, property 'tags':"
                + " 'schema: tags' leaves paths unbound: [(the output itself: set 'mapping'"
                + " beside 'schema:')]. Give each scalar, array and object without properties a"
                + " mapping in 'mappings' or 'mappingSets'."), errors);
    }

    @Test
    void expandAllShouldRequireABindingForAnObjectWithoutProperties() throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                        metadata: { type: object }
                """, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - schema: ship
                      mappings:
                        imo: "$.imo_number"
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output: 'schema: ship' leaves"
                + " paths unbound: [metadata]. Give each scalar, array and object without"
                + " properties a mapping in 'mappings' or 'mappingSets'."), errors);
    }

    @Test
    void expandAllShouldBindAnObjectWithoutPropertiesLikeALeaf() throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        metadata: { type: object }
                """, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - schema: ship
                      mappings:
                        metadata: "$.meta"
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertEquals(List.of(), result.errors());
        assertEquals("{\"type\":\"object\",\"properties\":{\"metadata\":{\"type\":\"object\","
                + "\"mapping\":\"$.meta\"}}}", outputs(spec, "get-ship"));
    }

    @Test
    void expandAllShouldRejectAMappingOnObjectItemsThatTheRuntimeNeverReads() throws Exception {
        IkanosSpec spec = mcp(SHIP, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - schema: ship
                      mappings:
                        imo: "$.imo_number"
                        specs.tonnage: "$.gross_tonnage"
                        crew: "$.crew"
                        crew[]: "$.member"
                        crew[].fullName: "$.name"
                        tags: "$.labels"
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output: 'schema: ship' binds"
                + " [crew[]], which the runtime never reads: object items are read from each"
                + " element, and the items of nested arrays are passed through as they are."
                + " Remove them, or bind this schema with other mappings."), errors);
    }

    @Test
    void expandAllShouldNeitherRequireNorAcceptABindingBelowNestedArrays() throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    grid:
                      type: object
                      properties:
                        rows:
                          type: array
                          items:
                            type: array
                            items:
                              type: object
                              properties:
                                value: { type: number }
                """, """
                unbound:
                  description: "Leaves the cells unbound."
                  call: erp.get-grid
                  outputParameters:
                    - schema: grid
                      mappings:
                        rows: "$.rows"
                bound:
                  description: "Binds the cells."
                  call: erp.get-grid
                  outputParameters:
                    - schema: grid
                      mappings:
                        rows: "$.rows"
                        rows[][].value: "$.v"
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'bound', output: 'schema: grid' binds"
                + " [rows[][].value], which the runtime never reads: object items are read from"
                + " each element, and the items of nested arrays are passed through as they"
                + " are. Remove them, or bind this schema with other mappings."), errors);
    }

    @Test
    void expandAllShouldRejectAMappingBesideASchemaOnAnOutputObject() throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                """, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - schema: ship
                      mapping: "$.ship"
                      mappings:
                        imo: "$.imo_number"
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output: 'mapping' beside"
                + " 'schema: ship' has no effect: an output object is read from the response"
                + " root. Remove it, or move the object under a property."), errors);
    }

    @Test
    void expandAllShouldRejectAnOutputObjectWithoutPropertiesOrMapping() throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    meta: { type: object }
                """, """
                get-meta:
                  description: "Get metadata."
                  call: erp.get-meta
                  outputParameters:
                    - schema: meta
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'get-meta', output: 'schema: meta' is an"
                + " object without properties, which as an output without a 'mapping' always"
                + " returns an empty object. Set 'mapping' beside 'schema:' to select the"
                + " object."), errors);
    }

    @Test
    void expandAllShouldBindAnOutputObjectWithoutPropertiesByItsMapping() throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    invoice: { type: object }
                """, """
                find-invoice:
                  description: "Find an invoice by its number."
                  inputParameters:
                    number: { type: string, description: "Invoice number." }
                  call: erp.list-invoices
                  outputParameters:
                    - schema: invoice
                      mapping: "$.invoices[?(@.number == {{number}})]"
                      select: single
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertEquals(List.of(), result.errors());
        OutputParameterSpec output = ((McpServerSpec) spec.getCapability().getExposes().get(0))
                .getTools().get("find-invoice").getOutputParameters().get(0);
        assertEquals("object", output.getType());
        assertEquals("$.invoices[?(@.number == {{number}})]", output.getMapping());
        assertEquals("single", output.getSelect());
    }

    @Test
    void expandAllShouldRejectSelectBesideASchemaOutsideMappedOutputs() throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                """, """
                list-ships:
                  description: "List ships."
                  steps:
                    - { name: ships, type: call, what: erp.list-ships }
                  mappings:
                    - target: flagship
                      value: "$.ships"
                  outputParameters:
                    flagship: { schema: ship, select: first }
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'list-ships', output 'flagship':"
                + " 'schema: ship' takes no other key in an output, found [select]."), errors);
    }

    @Test
    void expandAllShouldBindASchemaWithoutPathsByItsMappingAlone() throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    imo: { type: string, format: imo }
                """, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - type: object
                      properties:
                        imo:
                          schema: imo
                          mapping: "$.imo_number"
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertEquals(List.of(), result.errors());
        assertEquals("{\"type\":\"object\",\"properties\":{\"imo\":{\"type\":\"string\","
                + "\"mapping\":\"$.imo_number\"}}}", outputs(spec, "get-ship"));
    }

    @Test
    void expandAllShouldRejectASchemaBelowInlineNestedArrays() throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                """, """
                list-fleets:
                  description: "List fleets."
                  call: erp.list-fleets
                  outputParameters:
                    - type: array
                      mapping: "$.fleets"
                      items:
                        type: array
                        items:
                          schema: ship
                          mappings:
                            imo: "$.imo_number"
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'list-fleets', output, items, items:"
                + " 'schema: ship' sits in the items of a nested array, which the runtime passes"
                + " through as they are: its bindings are never read. Remove it, or bind the"
                + " outer items instead."), errors);
    }

    @Test
    void expandAllShouldRejectASchemaInAnMcpResourceOutput() throws Exception {
        IkanosSpec spec = read("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: mcp
                      port: 3000
                      namespace: tools
                      definitions:
                        schemas:
                          ship:
                            type: object
                            properties:
                              imo: { type: string }
                      resources:
                        flagship:
                          description: "The flagship."
                          uri: "data://flagship"
                          call: erp.get-ship
                          outputParameters:
                            - schema: ship
                              mappings:
                                imo: "$.imo_number"
                      tools:
                        get-ship:
                          description: "Get ship."
                          call: erp.get-ship
                """.formatted(IKANOS));

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', resource 'flagship': 'schema:', 'mappings'"
                + " and 'mappingSets' are not supported in an MCP resource output. Declare the"
                + " output"
                + " inline."), errors);
    }

    @Test
    void expandAllShouldRejectASchemaInTheStepOutputOfAnMcpResource() throws Exception {
        IkanosSpec spec = read("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: mcp
                      port: 3000
                      namespace: tools
                      definitions:
                        schemas:
                          ship:
                            type: object
                            properties:
                              imo: { type: string }
                      resources:
                        flagship:
                          description: "The flagship."
                          uri: "data://flagship"
                          steps:
                            - name: ship
                              type: call
                              what: erp.get-ship
                              outputParameters:
                                - schema: ship
                                  mappings:
                                    imo: "$.imo_number"
                      tools:
                        get-ship:
                          description: "Get ship."
                          call: erp.get-ship
                """.formatted(IKANOS));

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', resource 'flagship': 'schema:', 'mappings'"
                + " and 'mappingSets' are not supported in an MCP resource output. Declare the"
                + " output inline."), errors);
    }

    @Test
    void expandAllShouldRejectAMappingSetInTheStepOutputOfAnMcpPrompt() throws Exception {
        IkanosSpec spec = read("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: mcp
                      port: 3000
                      namespace: tools
                      definitions:
                        mappingSets:
                          ship:
                            imo: "$.imo_number"
                      prompts:
                        brief:
                          title: "Brief"
                          description: "Brief the flagship."
                          steps:
                            - name: ship
                              type: call
                              what: erp.get-ship
                              outputParameters:
                                - type: object
                                  properties:
                                    imo: { type: string }
                                  mappingSets: [ship]
                          template:
                            - role: user
                              content: "Brief {{ship.imo}}."
                      tools:
                        get-ship:
                          description: "Get ship."
                          call: erp.get-ship
                """.formatted(IKANOS));

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', prompt 'brief': 'schema:', 'mappings' and"
                + " 'mappingSets' are not supported in the output of an MCP prompt step."
                + " Declare the output inline."), errors);
    }

    @Test
    void expandAllShouldExpandASchemaInTheOutputOfANestedStep() throws Exception {
        IkanosSpec spec = read("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: mcp
                      port: 3000
                      namespace: tools
                      definitions:
                        schemas:
                          ship:
                            type: object
                            properties:
                              imo: { type: string }
                      tools:
                        get-ship:
                          description: "Get ship."
                          inputParameters:
                            kind: { type: string, description: "Kind." }
                          steps:
                            - name: pick
                              type: choice
                              if: "kind == 'ship'"
                              then:
                                name: ship
                                type: call
                                what: erp.get-ship
                                outputParameters:
                                  - schema: ship
                                    mappings:
                                      imo: "$.imo_number"
                """.formatted(IKANOS));

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertEquals(List.of(), result.errors());
        McpServerSpec mcp = (McpServerSpec) spec.getCapability().getExposes().get(0);
        OperationStepCallSpec ship = (OperationStepCallSpec) ((OperationStepChoiceSpec)
                mcp.getTools().get("get-ship").getSteps().get("pick")).getThen();
        OutputParameterSpec output = ship.getOutputParameters().get(0);
        assertEquals("object", output.getType());
        assertEquals("$.imo_number", output.getProperties().get(0).getMapping());
    }

    @Test
    void expandAllShouldBindMapFormOutputsOfARefTool() throws Exception {
        // A ref tool's own outputs map its flow's result whatever their form: not a mock
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                """, """
                get-ship:
                  ref: fleet.get-ship
                  outputParameters:
                    ship:
                      schema: ship
                      mappings:
                        imo: "$.imo_number"
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertEquals(List.of(), result.errors());
        assertEquals("{\"name\":\"ship\",\"type\":\"object\",\"properties\":{\"imo\":{\"type\":"
                + "\"string\",\"mapping\":\"$.imo_number\"}}}", outputs(spec, "get-ship"));
    }

    @Test
    void expandAllShouldRejectMappingsInAMockOutput() throws Exception {
        IkanosSpec spec = mcp("", """
                get-ship:
                  description: "Get ship."
                  outputParameters:
                    ship:
                      type: object
                      mappings:
                        imo: "$.imo_number"
                      properties:
                        imo: { type: string, value: "IMO 9321483" }
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output 'ship': 'schema:',"
                + " 'mappings'"
                + " and 'mappingSets' are not allowed in a mock output, which returns static"
                + " values."
                + " Declare the output inline."), errors);
    }

    @Test
    void expandAllShouldRejectASchemaInAMockFlow() throws Exception {
        IkanosSpec spec = read("""
                ikanos: "%s"
                capability:
                  aggregates:
                    - namespace: fleet
                      definitions:
                        schemas:
                          ship:
                            type: object
                            properties:
                              imo: { type: string }
                      flows:
                        get-ship:
                          description: "Get ship."
                          outputParameters:
                            ship:
                              schema: ship
                              mappings:
                                imo: "$.imo_number"
                """.formatted(IKANOS));

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("aggregate 'fleet', flow 'get-ship', output 'ship': 'schema:',"
                + " 'mappings'"
                + " and 'mappingSets' are not allowed in a mock output, which returns static"
                + " values."
                + " Declare the output inline."), errors);
    }

    @Test
    void expandAllShouldBindTheSameAfterAYamlRoundTrip() throws Exception {
        // Imports deep-copy adapters and aggregates through the serializers
        IkanosSpec spec = mcp(SHIP, """
                list-ships:
                  description: "List ships."
                  call: erp.list-ships
                  outputParameters:
                    - type: object
                      properties:
                        lead:
                          schema: ship
                          mapping: "$.lead"
                          mappings:
                            imo: "$.imo_number"
                            specs.tonnage: "$.gross_tonnage"
                            crew: "$.crew"
                            crew[].fullName: "$.name"
                            tags: "$.labels"
                        ships:
                          type: array
                          mapping: "$.ships"
                          items:
                            schema: ship
                            mappings:
                              imo: "$.imo_number"
                              specs.tonnage: "$.gross_tonnage"
                              crew: "$.crew"
                              crew[].fullName: "$.name"
                              tags: "$.labels"
                """);
        IkanosSpec copy = read(IkanosMappers.yaml().writeValueAsString(spec));

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(copy);
        DefinitionsExpander.expandAll(spec);

        assertEquals(List.of(), result.errors());
        assertEquals(outputs(spec, "list-ships"), outputs(copy, "list-ships"));
    }

    @Test
    void expandAllShouldBindANamedOutputTheSameAfterAYamlRoundTrip() throws Exception {
        // A named output writes its mapping as `value` unless it references a schema
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    imo: { type: string }
                    tags: { type: array, items: { type: string } }
                """, """
                get-ship:
                  ref: fleet.get-ship
                  outputParameters:
                    imo: { schema: imo, mapping: "$.imo_number" }
                    tags: { schema: tags, mapping: "$.labels" }
                """);
        IkanosSpec copy = read(IkanosMappers.yaml().writeValueAsString(spec));

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(copy);
        DefinitionsExpander.expandAll(spec);

        assertEquals(List.of(), result.errors());
        assertEquals(outputs(spec, "get-ship"), outputs(copy, "get-ship"));
    }

    @Test
    void expandAllShouldStillRejectMappingsWithoutASchemaAfterAYamlRoundTrip() throws Exception {
        IkanosSpec spec = mcp("", """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - type: object
                      properties:
                        owner:
                          type: object
                          mappings:
                            name: "$.name"
                          properties:
                            name: { type: string, mapping: "$.name" }
                """);
        IkanosSpec copy = read(IkanosMappers.yaml().writeValueAsString(spec));

        List<String> errors = DefinitionsExpander.expandAll(copy).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output, property 'owner':"
                + " 'mappings' binds a schema, so it needs 'schema:' beside it. Name the schema,"
                + " or declare a 'mapping' on each leaf inline."), errors);
    }

    @Test
    void expandAllShouldRejectAKeyBesideASchemaInAMappedOutput() throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                """, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - schema: ship
                      type: object
                      mappings:
                        imo: "$.imo_number"
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output: 'schema: ship' takes"
                + " only 'mappings', 'mappingSets', 'mapping' and 'select' in a mapped output,"
                + " found [type]."), errors);
    }

    @Test
    void expandAllShouldRejectMappingsWithoutASchema() throws Exception {
        IkanosSpec spec = mcp("", """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - type: object
                      mappings:
                        imo: "$.imo_number"
                      properties:
                        imo: { type: string, mapping: "$.imo" }
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output: 'mappings' binds a"
                + " schema, so it needs 'schema:' beside it. Name the schema, or declare a"
                + " 'mapping' on each leaf inline."), errors);
    }

    @Test
    void expandAllShouldRejectMappingsInAnOrchestratedOutput() throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                """, """
                get-ship:
                  description: "Get ship."
                  steps:
                    - { name: fetch, type: call, what: erp.get-ship }
                  mappings:
                    - target: ship
                      value: "$.fetch"
                  outputParameters:
                    ship:
                      schema: ship
                      mappings:
                        imo: "$.imo_number"
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output 'ship': 'schema: ship'"
                + " takes no other key in an output, found [mappings]."), errors);
    }

    @Test
    void expandAllShouldRejectAPropertyThatAPathCannotAddress() throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                        "call.sign": { type: string }
                """, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - schema: ship
                      mappings:
                        imo: "$.imo_number"
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output: 'schema: ship' has"
                + " properties that a path cannot address, as their name contains '.', '[' or"
                + " ']': [call.sign]. Declare the output inline."), errors);
    }

    @Test
    void expandAllShouldRejectASchemaInAMockOutput() throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                """, """
                get-ship:
                  description: "Get ship."
                  outputParameters:
                    ship:
                      schema: ship
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output 'ship': 'schema:',"
                + " 'mappings'"
                + " and 'mappingSets' are not allowed in a mock output, which returns static"
                + " values."
                + " Declare the output inline."), errors);
    }

    @Test
    void expandAllShouldNotRequireAPathForAPropertyTheRuntimeNeverReads() throws Exception {
        // Below nested arrays nothing is read, so a name no path can address is harmless
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    grid:
                      type: object
                      properties:
                        rows:
                          type: array
                          items:
                            type: array
                            items:
                              type: object
                              properties:
                                "cell.value": { type: string }
                """, """
                get-grid:
                  description: "Get grid."
                  call: erp.get-grid
                  outputParameters:
                    - schema: grid
                      mappings:
                        rows: "$.rows"
                """);

        assertEquals(List.of(), DefinitionsExpander.expandAll(spec).errors());
    }

    private static final String SHIP_SETS = """
            definitions:
              schemas:
                ship:
                  type: object
                  properties:
                    imo: { type: string }
                    flag: { type: string }
              mappingSets:
                ship-from-registry:
                  imo: "$.imo_number"
                  flag: "$.flag_state"
                ship-from-ais:
                  flag: "$.ais.flag"
            """;

    @Test
    void expandAllShouldBindAMappingSetLikeTheSameMappingsInline() throws Exception {
        IkanosSpec named = mcp(SHIP.replace("definitions:\n", """
                definitions:
                  mappingSets:
                    ship-from-erp:
                      imo: "$.imo_number"
                      specs.tonnage: "$.gross_tonnage"
                      crew: "$.crew"
                      crew[].fullName: "$.name"
                      tags: "$.labels"
                """), """
                list-ships:
                  description: "List ships."
                  call: erp.list-ships
                  outputParameters:
                    - type: array
                      mapping: "$.ships"
                      items: { schema: ship, mappingSets: [ship-from-erp] }
                """);
        IkanosSpec inline = mcp(SHIP, """
                list-ships:
                  description: "List ships."
                  call: erp.list-ships
                  outputParameters:
                    - type: array
                      mapping: "$.ships"
                      items:
                        schema: ship
                        mappings:
                          imo: "$.imo_number"
                          specs.tonnage: "$.gross_tonnage"
                          crew: "$.crew"
                          crew[].fullName: "$.name"
                          tags: "$.labels"
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(named);
        DefinitionsExpander.expandAll(inline);

        assertEquals(List.of(), result.errors());
        assertEquals(List.of(), result.warnings());
        assertEquals(outputs(inline, "list-ships"), outputs(named, "list-ships"));
    }

    @Test
    void expandAllShouldLetALaterMappingSetWinAndTheOwnMappingsWinLast() throws Exception {
        IkanosSpec spec = mcp(SHIP_SETS, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - schema: ship
                      mappingSets: [ship-from-registry, ship-from-ais]
                      mappings:
                        imo: "$.imo"
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertEquals(List.of(), result.errors());
        assertEquals("{\"type\":\"object\",\"properties\":{\"imo\":{\"type\":\"string\","
                + "\"mapping\":\"$.imo\"},\"flag\":{\"type\":\"string\",\"mapping\":"
                + "\"$.ais.flag\"}}}", outputs(spec, "get-ship"));
    }

    @Test
    void expandAllShouldBindAMappingSetInACallModeFlow() throws Exception {
        IkanosSpec spec = read("""
                ikanos: "%s"
                capability:
                  aggregates:
                    - namespace: fleet
                      definitions:
                        schemas:
                          ship:
                            type: object
                            properties:
                              imo: { type: string }
                        mappingSets:
                          ship-from-erp:
                            imo: "$.imo_number"
                      flows:
                        get-ship:
                          description: "Get ship."
                          call: erp.get-ship
                          outputParameters:
                            - schema: ship
                              mappingSets: [ship-from-erp]
                """.formatted(IKANOS));

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);
        AggregateFlowSpec flow = spec.getCapability().getAggregates().values().iterator().next()
                .getFlows().get("get-ship");

        assertEquals(List.of(), result.errors());
        assertEquals("[{\"type\":\"object\",\"properties\":{\"imo\":{\"type\":\"string\","
                + "\"mapping\":\"$.imo_number\"}}}]",
                IkanosMappers.json().writeValueAsString(flow.getOutputParameters()));
    }

    @Test
    void expandAllShouldRejectAnUnknownMappingSetWithoutReportingItsPathsUnbound()
            throws Exception {
        IkanosSpec spec = mcp(SHIP_SETS, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - schema: ship
                      mappingSets: [ship-from-crm]
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output: unknown mapping set"
                + " 'ship-from-crm'. MCP adapter 'tools' declares ship-from-registry,"
                + " ship-from-ais."), errors);
    }

    @Test
    void expandAllShouldRejectASchemaListedAsAMappingSet() throws Exception {
        IkanosSpec spec = mcp(SHIP_SETS, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - schema: ship
                      mappingSets: [ship-from-registry, ship]
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output: 'ship' is a schema,"
                + " not a mapping set. Use it with 'schema: ship'."), errors);
    }

    @Test
    void expandAllShouldNameTheMappingSetOfAPathThatTheSchemaDoesNotHave() throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                  mappingSets:
                    ship-from-registry:
                      imo: "$.imo_number"
                      flag: "$.flag_state"
                """, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - schema: ship
                      mappingSets: [ship-from-registry]
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output: 'schema: ship' has no"
                + " path [flag (mapping set 'ship-from-registry')]. Its paths are imo."), errors);
    }

    @Test
    void expandAllShouldRejectAMappingSetValueThatIsNotAJsonPathOnceWhereItIsDeclared()
            throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                  mappingSets:
                    ship-from-registry:
                      imo: "IMO 9321483"
                """, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - schema: ship
                      mappingSets: [ship-from-registry]
                list-ships:
                  description: "List ships."
                  call: erp.list-ships
                  outputParameters:
                    - type: array
                      mapping: "$.ships"
                      items: { schema: ship, mappingSets: [ship-from-registry] }
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', mapping set 'ship-from-registry' binds [imo] to"
                + " a value that is not a JSONPath (starting with '$'). A static 'value' is"
                + " declared inline."), errors);
    }

    @Test
    void expandAllShouldWarnThatAMappingSetIsUnused() throws Exception {
        IkanosSpec spec = mcp(SHIP_SETS, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - schema: ship
                      mappingSets: [ship-from-registry]
                """);

        assertEquals(List.of("MCP adapter 'tools' declares the mapping set 'ship-from-ais',"
                + " which no tool uses."), DefinitionsExpander.expandAll(spec).warnings());
    }

    @Test
    void expandAllShouldRejectMappingSetsWithoutASchema() throws Exception {
        IkanosSpec spec = mcp(SHIP_SETS, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - type: object
                      mappingSets: [ship-from-registry]
                      properties:
                        imo: { type: string, mapping: "$.imo" }
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output: 'mappingSets' binds a"
                + " schema, so it needs 'schema:' beside it. Name the schema, or declare a"
                + " 'mapping' on each leaf inline."), result.errors());
        assertTrue(result.warnings().stream().noneMatch(w -> w.contains("ship-from-registry")),
                result.warnings().toString());
    }

    @Test
    void expandAllShouldRejectMappingSetsInAMockOutput() throws Exception {
        IkanosSpec spec = mcp(SHIP_SETS, """
                get-ship:
                  description: "Get ship."
                  outputParameters:
                    ship:
                      type: object
                      mappingSets: [ship-from-registry]
                      properties:
                        imo: { type: string, value: "IMO 9321483" }
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output 'ship': 'schema:',"
                + " 'mappings' and 'mappingSets' are not allowed in a mock output, which returns"
                + " static values. Declare the output inline."), errors);
    }

    @Test
    void expandAllShouldRejectMappingSetsInAnOrchestratedOutput() throws Exception {
        IkanosSpec spec = mcp(SHIP_SETS, """
                get-ship:
                  description: "Get ship."
                  steps:
                    - { name: fetch, type: call, what: erp.get-ship }
                  mappings:
                    - target: ship
                      value: "$.fetch"
                  outputParameters:
                    ship:
                      schema: ship
                      mappingSets: [ship-from-registry]
                    owner:
                      type: object
                      mappingSets: [ship-from-ais]
                      properties:
                        name: { type: string }
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output 'ship': 'schema: ship'"
                + " takes no other key in an output, found [mappingSets].",
                "MCP adapter 'tools', tool 'get-ship', output 'owner': 'mappingSets' is only"
                + " allowed beside 'schema:' in a mapped (call-mode) output. An orchestrated"
                + " output is filled by the unit's step 'mappings'."), errors);
    }

    @Test
    void expandAllShouldBindMappingSetsTheSameAfterAYamlRoundTrip() throws Exception {
        // Imports deep-copy adapters and aggregates through the serializers
        IkanosSpec spec = mcp(SHIP_SETS, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - schema: ship
                      mappingSets: [ship-from-registry, ship-from-ais]
                      mappings:
                        imo: "$.imo"
                """);
        IkanosSpec copy = read(IkanosMappers.yaml().writeValueAsString(spec));

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(copy);
        DefinitionsExpander.expandAll(spec);

        assertEquals(List.of(), result.errors());
        assertEquals(outputs(spec, "get-ship"), outputs(copy, "get-ship"));
    }

    @Test
    void expandAllShouldReportAMappingSetValueLeftEmptyOnlyWhereTheSetIsDeclared()
            throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                  mappingSets:
                    ship-from-registry:
                      imo:
                """, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - schema: ship
                      mappingSets: [ship-from-registry]
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', mapping set 'ship-from-registry' binds [imo] to"
                + " a value that is not a JSONPath (starting with '$'). A static 'value' is"
                + " declared inline."), errors);
    }

    @Test
    void expandAllShouldReportAMappingSetThatIsNotAMapOfPaths() throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                  mappingSets:
                    empty:
                    flat: "$.imo_number"
                    nested:
                      imo: { from: "$.imo_number" }
                """, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - schema: ship
                      mappingSets: [nested]
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertEquals(List.of("MCP adapter 'tools', mapping set 'empty' declares no mapping."
                + " Declare it as a map of paths to JSONPaths.",
                "MCP adapter 'tools', mapping set 'flat' declares no mapping. Declare it as a map"
                + " of paths to JSONPaths.",
                "MCP adapter 'tools', mapping set 'nested' binds [imo] to a value that is not a"
                + " JSONPath (starting with '$'). A static 'value' is declared inline."),
                result.errors());
    }

    @Test
    void expandAllShouldNotReportAMappingSetUnusedWhereItIsRejected() throws Exception {
        IkanosSpec spec = mcp(SHIP_SETS, """
                get-ship:
                  description: "Get ship."
                  outputParameters:
                    ship:
                      type: object
                      mappingSets: [ship-from-registry]
                      properties:
                        imo: { type: string, value: "IMO 9321483" }
                """);

        List<String> warnings = DefinitionsExpander.expandAll(spec).warnings();

        assertTrue(warnings.stream().noneMatch(w -> w.contains("'ship-from-registry'")),
                warnings.toString());
    }

    @Test
    void expandAllShouldReadASingleMappingSetNameAsAList() throws Exception {
        IkanosSpec spec = mcp(SHIP_SETS, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - schema: ship
                      mappingSets: ship-from-registry
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertEquals(List.of(), result.errors());
        assertEquals("{\"type\":\"object\",\"properties\":{\"imo\":{\"type\":\"string\","
                + "\"mapping\":\"$.imo_number\"},\"flag\":{\"type\":\"string\",\"mapping\":"
                + "\"$.flag_state\"}}}", outputs(spec, "get-ship"));
    }

    @Test
    void expandAllShouldNameTheMappingSetOfABindingTheRuntimeNeverReads() throws Exception {
        IkanosSpec spec = mcp(SHIP.replace("definitions:\n", """
                definitions:
                  mappingSets:
                    ship-from-erp:
                      imo: "$.imo_number"
                      specs.tonnage: "$.gross_tonnage"
                      crew: "$.crew"
                      crew[]: "$.member"
                      crew[].fullName: "$.name"
                      tags: "$.labels"
                """), """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - { schema: ship, mappingSets: [ship-from-erp] }
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output: 'schema: ship' binds"
                + " [crew[] (mapping set 'ship-from-erp')], which the runtime never reads: object"
                + " items are read from each element, and the items of nested arrays are passed"
                + " through as they are. Remove them, or bind this schema with other mappings."),
                errors);
    }

    @Test
    void expandAllShouldRejectAnUnknownMappingSetListedInAMockOutput() throws Exception {
        IkanosSpec spec = mcp(SHIP_SETS, """
                get-ship:
                  description: "Get ship."
                  outputParameters:
                    ship:
                      type: object
                      mappingSets: [ship-from-registry, ship-from-crm]
                      properties:
                        imo: { type: string, value: "IMO 9321483" }
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output 'ship': unknown mapping"
                + " set 'ship-from-crm'. MCP adapter 'tools' declares ship-from-registry,"
                + " ship-from-ais.",
                "MCP adapter 'tools', tool 'get-ship', output 'ship': 'schema:', 'mappings' and"
                + " 'mappingSets' are not allowed in a mock output, which returns static values."
                + " Declare the output inline."), errors);
    }

    @Test
    void expandAllShouldNotReportAMappingSetUnusedWhereAnOrchestratedOutputListsIt()
            throws Exception {
        IkanosSpec spec = mcp(SHIP_SETS, """
                get-ship:
                  description: "Get ship."
                  steps:
                    - { name: fetch, type: call, what: erp.get-ship }
                  mappings:
                    - target: owner
                      value: "$.fetch"
                  outputParameters:
                    owner:
                      type: object
                      mappingSets: [ship-from-ais]
                      properties:
                        name: { type: string }
                """);

        List<String> warnings = DefinitionsExpander.expandAll(spec).warnings();

        assertTrue(warnings.stream().noneMatch(w -> w.contains("'ship-from-ais'")),
                warnings.toString());
    }

    @Test
    void expandAllShouldNotReportAMappingSetUnusedWhereAnMcpResourceListsIt() throws Exception {
        IkanosSpec spec = read("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: mcp
                      port: 3000
                      namespace: tools
                      definitions:
                        mappingSets:
                          ship-from-ais:
                            flag: "$.ais.flag"
                      resources:
                        flagship:
                          title: "Flagship"
                          description: "The flagship."
                          uri: "data://flagship"
                          call: erp.get-ship
                          outputParameters:
                            - type: object
                              mappingSets: [ship-from-ais]
                              properties:
                                flag: { type: string, mapping: "$.flag" }
                      tools:
                        get-ship:
                          description: "Get ship."
                          call: erp.get-ship
                """.formatted(IKANOS));

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertEquals(1, result.errors().size(), result.errors().toString());
        assertTrue(result.warnings().stream().noneMatch(w -> w.contains("'ship-from-ais'")),
                result.warnings().toString());
    }

    @Test
    void expandAllShouldReadAnEmptyMappingSetListAsNoList() throws Exception {
        IkanosSpec spec = mcp(SHIP_SETS, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - schema: ship
                      mappingSets:
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output: 'schema: ship' in a"
                + " mapped (call-mode) output needs 'mappings' or 'mappingSets', the mapping of"
                + " each path of the schema."), errors);
    }

    @Test
    void expandAllShouldResolveTheMappingSetsOfChildrenRejectedBesideASchema() throws Exception {
        IkanosSpec spec = mcp(SHIP_SETS, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - schema: ship
                      mappingSets: [ship-from-registry]
                      properties:
                        x: { type: string, mappingSets: [ship-from-crm, ship-from-ais] }
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output: 'schema: ship' takes"
                + " only 'mappings', 'mappingSets', 'mapping' and 'select' in a mapped output,"
                + " found [properties].",
                "MCP adapter 'tools', tool 'get-ship', output: unknown mapping set 'ship-from-crm'."
                + " MCP adapter 'tools' declares ship-from-registry, ship-from-ais."),
                result.errors());
        assertTrue(result.warnings().stream().noneMatch(w -> w.contains("'ship-from-ais'")),
                result.warnings().toString());
    }

    @Test
    void expandAllShouldResolveTheSchemasOfChildrenRejectedBesideASchema() throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                    crew:
                      type: object
                      properties:
                        name: { type: string }
                """, """
                get-ship:
                  description: "Get ship."
                  call: erp.get-ship
                  outputParameters:
                    - schema: ship
                      mappings:
                        imo: "$.imo"
                      properties:
                        x: { schema: crew }
                        z: { schema: nope }
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output: 'schema: ship' takes"
                + " only 'mappings', 'mappingSets', 'mapping' and 'select' in a mapped output,"
                + " found [properties].",
                "MCP adapter 'tools', tool 'get-ship', output: unknown schema 'nope'. MCP adapter"
                + " 'tools' declares ship, crew."), result.errors());
        assertTrue(result.warnings().stream().noneMatch(w -> w.contains("'crew'")),
                result.warnings().toString());
    }

    @Test
    void expandAllShouldResolveTheSchemasOfAMockOutput() throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                """, """
                get-ship:
                  description: "Get ship."
                  outputParameters:
                    ship:
                      type: object
                      properties:
                        imo: { schema: ship }
                        flag: { schema: nope }
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertEquals(List.of("MCP adapter 'tools', tool 'get-ship', output 'ship': 'schema:',"
                + " 'mappings' and 'mappingSets' are not allowed in a mock output, which returns"
                + " static values. Declare the output inline.",
                "MCP adapter 'tools', tool 'get-ship', output 'ship': unknown schema 'nope'. MCP"
                + " adapter 'tools' declares ship."), result.errors());
        assertEquals(List.of(), result.warnings());
    }

    @Test
    void expandAllShouldResolveTheSchemasUnderValuesOfAnOrchestratedOutput() throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    coded: { type: string, enum: [a, b] }
                """, """
                get-codes:
                  description: "Get codes."
                  steps:
                    - { name: fetch, type: call, what: erp.get-codes }
                  mappings:
                    - target: codes
                      value: "$.fetch"
                  outputParameters:
                    codes:
                      type: object
                      values: { schema: coded }
                    others:
                      type: object
                      values: { schema: nope }
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertEquals(List.of("MCP adapter 'tools', tool 'get-codes', output 'others', values:"
                + " unknown schema 'nope'. MCP adapter 'tools' declares coded."), result.errors());
        assertEquals(List.of(), result.warnings());
    }

    @Test
    void expandAllShouldResolveTheSchemasOfChildrenRejectedBesideAnOrchestratedSchema()
            throws Exception {
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    obj:
                      type: object
                      properties:
                        id: { type: string }
                    only: { type: string, enum: [a, b] }
                """, """
                get-codes:
                  description: "Get codes."
                  steps:
                    - { name: fetch, type: call, what: erp.get-codes }
                  mappings:
                    - target: o
                      value: "$.fetch"
                  outputParameters:
                    o:
                      schema: obj
                      values: { schema: only }
                    list:
                      type: array
                      items:
                        schema: obj
                        values: { schema: nope }
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertEquals(List.of("MCP adapter 'tools', tool 'get-codes', output 'o': 'schema: obj'"
                + " takes no other key in an output, found [values].",
                "MCP adapter 'tools', tool 'get-codes', output 'list', items: 'schema: obj' takes"
                + " no other key in an output, found [values].",
                "MCP adapter 'tools', tool 'get-codes', output 'list', items: unknown schema"
                + " 'nope'. MCP adapter 'tools' declares obj, only."), result.errors());
        assertEquals(List.of(), result.warnings());
    }

    @Test
    void expandAllShouldChargeTheEntriesOfAMappingSetOnEachUse() throws Exception {
        // A set of 5,000 paths the schema mostly lacks, listed by 30 outputs: each use is charged
        // its schema (3) and the set's entries (5,000), so the budget stops the expansion before
        // the "has no path" errors multiply
        StringBuilder set = new StringBuilder("imo: \"$.imo\"\n");
        for (int i = 1; i < 5000; i++) {
            set.append("p").append(i).append(": \"$.p").append(i).append("\"\n");
        }
        StringBuilder tools = new StringBuilder();
        for (int i = 0; i < 30; i++) {
            tools.append("""
                    get-ship-%d:
                      description: "Get a ship."
                      call: registry.get-ship
                      outputParameters:
                        - schema: ship
                          mappingSets: [wide]
                          mappings:
                            flag: "$.flag"
                    """.formatted(i));
        }
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                        flag: { type: string }
                  mappingSets:
                    wide:
                %s""".formatted(set.toString().indent(6)), tools.toString());

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        long noPath = errors.stream().filter(error -> error.contains("has no path")).count();
        assertEquals(DefinitionsExpander.MAX_EXPANDED_NODES / 5003, noPath);
        assertEquals(1, errors.stream().filter(error -> error.equals("MCP adapter 'tools': its"
                + " definitions expand to more than " + DefinitionsExpander.MAX_EXPANDED_NODES
                + " parameter declarations. Expansion is bounded, so that a document cannot"
                + " multiply itself without limit.")).count(), errors.toString().substring(0,
                        Math.min(2000, errors.toString().length())));
    }

    @Test
    void expandAllShouldBoundTheNamesAnUnknownMappingSetQuotes() throws Exception {
        // 13 declared sets: an unknown reference quotes 10 names, then "and 3 more"
        StringBuilder sets = new StringBuilder();
        for (int i = 0; i < 13; i++) {
            sets.append("s").append(i).append(":\n  imo: \"$.imo\"\n");
        }
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                  mappingSets:
                %s""".formatted(sets.toString().indent(6)), """
                get-ship:
                  description: "Get a ship."
                  call: registry.get-ship
                  outputParameters:
                    - schema: ship
                      mappingSets: [typo]
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertTrue(errors.stream().anyMatch(error -> error.contains("unknown mapping set 'typo'.")
                && error.contains("declares s0, s1, s2, s3, s4, s5, s6, s7, s8, s9 and 3 more.")),
                errors.toString());
    }

    @Test
    void expandAllShouldBoundTheTextQuotedFromLongMappingSetPaths() throws Exception {
        // A path of 1,000 characters (under the 1,024 limit) listed by 100 outputs, beside 30
        // other entries the schema lacks: each "has no path" error quotes at most 10 entries cut
        // at 100 characters, not the set, so the errors stay small however long the paths are
        String longPath = "p".repeat(1_000);
        // An explicit key, since YAML limits an implicit one to 1,024 characters
        StringBuilder set = new StringBuilder("imo: \"$.imo\"\n? " + longPath + "\n: \"$.long\"\n");
        for (int i = 0; i < 30; i++) {
            set.append("q").append(i).append(": \"$.q").append(i).append("\"\n");
        }
        StringBuilder tools = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            tools.append("""
                    get-ship-%d:
                      description: "Get a ship."
                      call: registry.get-ship
                      outputParameters:
                        - schema: ship
                          mappingSets: [wide]
                          mappings:
                            flag: "$.flag"
                    """.formatted(i));
        }
        IkanosSpec spec = mcp("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                        flag: { type: string }
                  mappingSets:
                    wide:
                %s""".formatted(set.toString().indent(6)), tools.toString());

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        List<String> noPath = errors.stream().filter(error -> error.contains("has no path"))
                .toList();
        assertEquals(100, noPath.size());
        for (String error : noPath) {
            assertTrue(error.length() < 2_000, "an error of " + error.length() + " characters");
            assertTrue(error.contains("p".repeat(100) + "..."), error);
            assertTrue(error.contains(" and 21 more"), error);
        }
    }

    @Test
    void quotedShouldBoundTheEntriesAndTheirLength() {
        List<String> paths = new java.util.ArrayList<>();
        for (int i = 0; i < 12; i++) {
            paths.add("a" + i);
        }
        assertEquals("[a0, a1, a2, a3, a4, a5, a6, a7, a8, a9 and 2 more]",
                DefinitionsExpander.Quoted.of(paths));
        assertEquals("[a0, a1]", DefinitionsExpander.Quoted.of(paths.subList(0, 2)));
        assertEquals("a0, a1", DefinitionsExpander.Quoted.joined(paths.subList(0, 2)));
        assertEquals("[" + "x".repeat(100) + "...]",
                DefinitionsExpander.Quoted.of(List.of("x".repeat(101))));
        assertEquals("[" + "x".repeat(100) + "]",
                DefinitionsExpander.Quoted.of(List.of("x".repeat(100))));
    }

    private static String outputs(IkanosSpec spec, String tool) throws Exception {
        McpServerToolSpec unit = ((McpServerSpec) spec.getCapability().getExposes().get(0))
                .getTools().get(tool);
        String json = IkanosMappers.json().writeValueAsString(unit.getOutputParameters());
        // One output: compare it without the list brackets
        return json.substring(1, json.length() - 1);
    }

    private static IkanosSpec mcp(String definitions, String tools) throws Exception {
        return read("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: mcp
                      port: 3000
                      namespace: tools
                %s      tools:
                %s""".formatted(IKANOS, definitions.indent(6), tools.indent(8)));
    }

    private static IkanosSpec read(String yaml) throws Exception {
        return IkanosMappers.yaml().readValue(yaml, IkanosSpec.class);
    }
}
