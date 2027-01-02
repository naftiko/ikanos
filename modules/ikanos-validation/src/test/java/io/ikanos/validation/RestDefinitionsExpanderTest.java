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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.exposes.rest.RestServerOperationSpec;
import io.ikanos.spec.exposes.rest.RestServerResourceSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.StructureSpec;
import io.ikanos.spec.util.VersionHelper;

/**
 * Unit tests for {@link DefinitionsExpander} on REST adapters (#1000): input parameter sets on
 * resources and operations, schemas in orchestrated outputs, and the errors and warnings it
 * reports for them.
 */
class RestDefinitionsExpanderTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    @Test
    void expandAllShouldApplyOperationSetsInOrderThenOwnInputs() throws Exception {
        IkanosSpec spec = rest("""
                definitions:
                  inputParameterSets:
                    paging:
                      limit: { in: query, type: integer, description: "Maximum items." }
                      offset: { in: query, type: integer, description: "Items to skip." }
                    tracing:
                      trace-id: { in: header, type: string, description: "Trace." }
                """, """
                ships:
                  path: "/ships"
                  operations:
                    list-ships:
                      method: GET
                      inputParameterSets: [paging, tracing]
                      inputParameters:
                        status: { in: query, type: string, description: "Status." }
                      call: registry.list-ships
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertTrue(result.errors().isEmpty(), result.errors().toString());
        RestServerOperationSpec operation = operation(spec, "ships", "list-ships");
        assertEquals(List.of("limit", "offset", "trace-id", "status"),
                names(operation.getInputParameters()));
        assertEquals("query", operation.getInputParameters().get(0).getIn());
        assertTrue(operation.getInputParameterSets().isEmpty(), "Sets are merged once expanded");
    }

    @Test
    void expandAllShouldGiveAResourceTheInputsOfItsSets() throws Exception {
        IkanosSpec spec = rest("""
                definitions:
                  inputParameterSets:
                    ship-key:
                      imo: { in: path, type: string, description: "IMO number." }
                """, """
                ship:
                  path: "/ships/{{imo}}"
                  inputParameterSets: [ship-key]
                  operations:
                    get-ship:
                      method: GET
                      call: registry.get-ship
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertTrue(result.errors().isEmpty(), result.errors().toString());
        RestServerResourceSpec resource = resource(spec, "ship");
        assertEquals(List.of("imo"), names(resource.getInputParameters()));
        assertEquals("IMO number.", resource.getInputParameters().get(0).getDescription());
        assertTrue(resource.getInputParameterSets().isEmpty(), "Sets are merged once expanded");
    }

    @Test
    void expandAllShouldReplaceSetEntryWholeWhenOperationRedeclaresIt() throws Exception {
        IkanosSpec spec = rest("""
                definitions:
                  inputParameterSets:
                    filter:
                      status: { in: query, type: string, value: "active", description: "Status." }
                """, """
                ships:
                  path: "/ships"
                  operations:
                    list-ships:
                      method: GET
                      inputParameterSets: [filter]
                      inputParameters:
                        status: { in: header, type: string, description: "Status header." }
                      call: registry.list-ships
                """);

        DefinitionsExpander.expandAll(spec);

        InputParameterSpec status =
                operation(spec, "ships", "list-ships").getInputParameters().get(0);
        assertEquals("header", status.getIn());
        assertNull(status.getValue(), "No partial override: the set's entry is replaced whole");
    }

    @Test
    void expandAllShouldGiveEveryOperationItsOwnCopyOfASetEntry() throws Exception {
        IkanosSpec spec = rest("""
                definitions:
                  inputParameterSets:
                    filter:
                      status: { in: query, type: string, description: "Status." }
                """, """
                ships:
                  path: "/ships"
                  operations:
                    list-ships:
                      method: GET
                      inputParameterSets: [filter]
                      call: registry.list-ships
                vessels:
                  path: "/vessels"
                  operations:
                    list-vessels:
                      method: GET
                      inputParameterSets: [filter]
                      call: legacy.list-vessels
                """);

        DefinitionsExpander.expandAll(spec);
        operation(spec, "ships", "list-ships").getInputParameters().get(0)
                .setDescription("Changed.");

        assertEquals("Status.", operation(spec, "vessels", "list-vessels")
                .getInputParameters().get(0).getDescription());
    }

    @Test
    void expandAllShouldShapeOrchestratedOutputItemsWithASchema() throws Exception {
        IkanosSpec spec = rest("""
                definitions:
                  schemas:
                    crew-member:
                      type: object
                      properties:
                        fullName: { type: string }
                        age: { type: integer }
                """, """
                crew:
                  path: "/crew"
                  operations:
                    list-crew:
                      method: GET
                      steps:
                        - name: list
                          type: call
                          what: registry.list-crew
                      mappings:
                        - target: crew
                          value: "$.list"
                      outputParameters:
                        crew:
                          type: array
                          items:
                            schema: crew-member
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertTrue(result.errors().isEmpty(), result.errors().toString());
        OutputParameterSpec crew = operation(spec, "crew", "list-crew").getOutputParameters()
                .get(0);
        OutputParameterSpec items = crew.getItems();
        assertNull(items.getSchema());
        assertEquals(List.of("fullName", "age"), names(items.getProperties()));
        assertEquals("number", items.getProperties().get(1).getType(),
                "Orchestrated outputs have no integer");
    }

    @Test
    void expandAllShouldRejectASchemaOnARestInput() throws Exception {
        IkanosSpec spec = rest("""
                definitions:
                  schemas:
                    date-range:
                      type: object
                      properties:
                        from: { type: string }
                """, """
                calls:
                  path: "/calls"
                  operations:
                    list-calls:
                      method: GET
                      inputParameters:
                        period: { schema: date-range, description: "Period." }
                      call: registry.list-calls
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertEquals(1, result.errors().size(), result.errors().toString());
        assertTrue(result.errors().get(0).contains("REST adapter 'api', resource 'calls',"
                + " operation 'list-calls', input 'period'"), result.errors().get(0));
        assertTrue(result.errors().get(0).contains("not supported on a REST input"));
        assertTrue(result.warnings().isEmpty(),
                "A schema named by a rejected input is not also reported unused");
    }

    @Test
    void expandAllShouldRejectASchemaInARestSetEntry() throws Exception {
        IkanosSpec spec = rest("""
                definitions:
                  inputParameterSets:
                    period:
                      period: { schema: date-range, description: "Period." }
                  schemas:
                    date-range:
                      type: object
                      properties:
                        from: { type: string }
                """, """
                calls:
                  path: "/calls"
                  operations:
                    list-calls:
                      method: GET
                      inputParameterSets: [period]
                      call: registry.list-calls
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertTrue(result.errors().stream().anyMatch(error -> error.contains(
                "input parameter set 'period', input 'period'")
                && error.contains("not supported on a REST input")),
                result.errors().toString());
    }

    @Test
    void expandAllShouldReportAnUnknownSetOfARestOperation() throws Exception {
        IkanosSpec spec = rest("""
                definitions:
                  inputParameterSets:
                    paging:
                      limit: { in: query, type: integer, description: "Maximum items." }
                """, """
                ships:
                  path: "/ships"
                  operations:
                    list-ships:
                      method: GET
                      inputParameterSets: [pagin]
                      call: registry.list-ships
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertTrue(result.errors().contains("REST adapter 'api', resource 'ships', operation"
                + " 'list-ships': unknown input parameter set 'pagin'. REST adapter 'api'"
                + " declares paging."), result.errors().toString());
    }

    @Test
    void expandAllShouldReportTheSameInputFromTwoSetsOfOneResource() throws Exception {
        IkanosSpec spec = rest("""
                definitions:
                  inputParameterSets:
                    ship-key:
                      imo: { in: path, type: string, description: "IMO." }
                    legacy-key:
                      imo: { in: path, type: string, description: "Legacy IMO." }
                """, """
                ship:
                  path: "/ships/{{imo}}"
                  inputParameterSets: [ship-key, legacy-key]
                  operations:
                    get-ship:
                      method: GET
                      call: registry.get-ship
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertTrue(result.errors().contains("REST adapter 'api', resource 'ship': input 'imo'"
                + " comes from both input parameter sets 'ship-key' and 'legacy-key'. Keep it in"
                + " one set, or declare it on the resource or operation."),
                result.errors().toString());
    }

    @Test
    void expandAllShouldRequireMappingsBesideASchemaInAMappedRestOutput() throws Exception {
        IkanosSpec spec = rest("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                """, """
                ship:
                  path: "/ship"
                  operations:
                    get-ship:
                      method: GET
                      call: registry.get-ship
                      outputParameters:
                        - schema: ship
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertTrue(result.errors().stream().anyMatch(error -> error.startsWith(
                "REST adapter 'api', resource 'ship', operation 'get-ship', output")
                && error.contains("'schema: ship' in a mapped (call-mode) output needs"
                        + " 'mappings'")),
                result.errors().toString());
    }

    @Test
    void expandAllShouldRejectAKeyBesideASchemaInAnOrchestratedRestOutput() throws Exception {
        IkanosSpec spec = rest("""
                definitions:
                  schemas:
                    crew-member:
                      type: object
                      properties:
                        fullName: { type: string }
                """, """
                crew:
                  path: "/crew"
                  operations:
                    get-lead:
                      method: GET
                      steps:
                        - name: lead
                          type: call
                          what: registry.get-lead
                      mappings:
                        - target: lead
                          value: "$.lead"
                      outputParameters:
                        lead: { schema: crew-member, type: object }
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertTrue(result.errors().contains("REST adapter 'api', resource 'crew', operation"
                + " 'get-lead', output 'lead': 'schema: crew-member' takes no other key in an"
                + " output, found [type]."), result.errors().toString());
    }

    @Test
    void expandAllShouldRejectEveryDeclaredKeyBesideASchemaInAnOrchestratedRestOutput()
            throws Exception {
        // `format` is not a field of an output, and an `enum` that is not a list is ignored:
        // the deserializer used to drop both, so the output was accepted. Every key declared
        // beside `schema:` is kept as declared now, and rejected.
        IkanosSpec spec = rest("""
                definitions:
                  schemas:
                    crew-member:
                      type: object
                      properties:
                        fullName: { type: string }
                """, """
                crew:
                  path: "/crew"
                  operations:
                    get-lead:
                      method: GET
                      steps:
                        - name: lead
                          type: call
                          what: registry.get-lead
                      mappings:
                        - target: lead
                          value: "$.lead"
                      outputParameters:
                        lead: { schema: crew-member, format: date }
                        crew:
                          type: array
                          items: { schema: crew-member, pattern: "^x" }
                        deputy: { schema: crew-member, enum: lead, required: yes, items: [] }
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertTrue(result.errors().contains("REST adapter 'api', resource 'crew', operation"
                + " 'get-lead', output 'lead': 'schema: crew-member' takes no other key in an"
                + " output, found [format]."), result.errors().toString());
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("found [pattern]")),
                result.errors().toString());
        // Modeled keys whose values the deserializer ignores are rejected too
        assertTrue(result.errors().stream().anyMatch(e -> e.contains("output 'deputy'")
                && e.contains("found [enum, required, items]")), result.errors().toString());
    }

    @Test
    void expandAllShouldWarnAboutADefinitionNoResourceOrOperationUses() throws Exception {
        IkanosSpec spec = rest("""
                definitions:
                  inputParameterSets:
                    paging:
                      limit: { in: query, type: integer, description: "Maximum items." }
                """, """
                ships:
                  path: "/ships"
                  operations:
                    list-ships:
                      method: GET
                      call: registry.list-ships
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertTrue(result.errors().isEmpty(), result.errors().toString());
        assertEquals(List.of("REST adapter 'api' declares the input parameter set 'paging',"
                + " which no resource or operation uses."), result.warnings());
    }

    @Test
    void expandAllShouldBindASchemaInAMappedRestOutput() throws Exception {
        IkanosSpec spec = rest("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                        tonnage: { type: integer }
                """, """
                ships:
                  path: "/ships"
                  operations:
                    list-ships:
                      method: GET
                      call: registry.list-ships
                      outputParameters:
                        - type: array
                          mapping: "$.ships"
                          items:
                            schema: ship
                            mappings:
                              imo: "$.imo_number"
                              tonnage: "$.gross_tonnage"
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertEquals(List.of(), result.errors());
        assertEquals("[{\"type\":\"array\",\"mapping\":\"$.ships\",\"items\":[{\"type\":\"object\","
                + "\"properties\":{\"imo\":{\"type\":\"string\",\"mapping\":\"$.imo_number\"},"
                + "\"tonnage\":{\"type\":\"number\",\"mapping\":\"$.gross_tonnage\"}}}]}]",
                IkanosMappers.json().writeValueAsString(
                        operation(spec, "ships", "list-ships").getOutputParameters()));
    }

    @Test
    void expandAllShouldBindASchemaInTheOutputOfARefRestOperation() throws Exception {
        // A ref operation's own outputs map its flow's result, as a call's would
        IkanosSpec spec = rest("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                """, """
                ship:
                  path: "/ship"
                  operations:
                    get-ship:
                      method: GET
                      ref: fleet.get-ship
                      outputParameters:
                        - schema: ship
                          mappings:
                            imo: "$.imo_number"
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertEquals(List.of(), result.errors());
        assertEquals("[{\"type\":\"object\",\"properties\":{\"imo\":{\"type\":\"string\","
                + "\"mapping\":\"$.imo_number\"}}}]", IkanosMappers.json().writeValueAsString(
                        operation(spec, "ship", "get-ship").getOutputParameters()));
    }

    @Test
    void expandAllShouldBindMapFormOutputsOfARefRestOperation() throws Exception {
        // Mapped whatever their form, as definitions.js decides it too
        IkanosSpec spec = rest("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                """, """
                ship:
                  path: "/ship"
                  operations:
                    get-ship:
                      method: GET
                      ref: fleet.get-ship
                      outputParameters:
                        ship:
                          schema: ship
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("REST adapter 'api', resource 'ship', operation 'get-ship', output"
                + " 'ship': 'schema: ship' in a mapped (call-mode) output needs 'mappings' or"
                + " 'mappingSets', the"
                + " mapping of each path of the schema."), errors);
    }

    @Test
    void expandAllShouldRejectASchemaInAMockRestOutput() throws Exception {
        IkanosSpec spec = rest("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                """, """
                ship:
                  path: "/ship"
                  operations:
                    get-ship:
                      method: GET
                      outputParameters:
                        - name: ship
                          schema: ship
                          mappings:
                            imo: "$.imo_number"
                """);

        List<String> errors = DefinitionsExpander.expandAll(spec).errors();

        assertEquals(List.of("REST adapter 'api', resource 'ship', operation 'get-ship', output"
                + " 'ship': 'schema:', 'mappings' and 'mappingSets' are not allowed in a mock"
                + " output, which"
                + " returns static values. Declare the output inline."), errors);
    }

    @Test
    void expandAllShouldBindAMappingSetInAMappedRestOutput() throws Exception {
        // The set binds both paths; the operation's own mappings override one of them
        IkanosSpec spec = rest("""
                definitions:
                  schemas:
                    ship:
                      type: object
                      properties:
                        imo: { type: string }
                        tonnage: { type: integer }
                  mappingSets:
                    ship-from-registry:
                      imo: "$.imo_number"
                      tonnage: "$.tonnage"
                    never-used:
                      imo: "$.imo"
                """, """
                ships:
                  path: "/ships"
                  operations:
                    list-ships:
                      method: GET
                      call: registry.list-ships
                      outputParameters:
                        - type: array
                          mapping: "$.ships"
                          items:
                            schema: ship
                            mappingSets: [ship-from-registry]
                            mappings:
                              tonnage: "$.gross_tonnage"
                """);
        IkanosSpec inline = rest("", """
                ships:
                  path: "/ships"
                  operations:
                    list-ships:
                      method: GET
                      call: registry.list-ships
                      outputParameters:
                        - type: array
                          mapping: "$.ships"
                          items:
                            type: object
                            properties:
                              imo: { type: string, mapping: "$.imo_number" }
                              tonnage: { type: number, mapping: "$.gross_tonnage" }
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);
        DefinitionsExpander.expandAll(inline);

        assertEquals(List.of(), result.errors());
        assertEquals(IkanosMappers.json().writeValueAsString(
                operation(inline, "ships", "list-ships").getOutputParameters()),
                IkanosMappers.json().writeValueAsString(
                        operation(spec, "ships", "list-ships").getOutputParameters()));
        assertEquals(List.of("REST adapter 'api' declares the mapping set 'never-used', which no"
                + " resource or operation uses."), result.warnings());
    }

    @Test
    void expandAllShouldBindASchemaInADeclaredResponseBody() throws Exception {
        IkanosSpec spec = rest("""
                definitions:
                  schemas:
                    refusal:
                      type: object
                      properties:
                        errors: { type: array }
                """, """
                commands:
                  path: "/commands"
                  operations:
                    apply:
                      method: POST
                      call: rules.apply-command
                      responses:
                        "422":
                          when: "output.ok == false"
                          outputParameters:
                            - schema: refusal
                              mappings:
                                errors: "$.rows[0].errors"
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertEquals(List.of(), result.errors());
        assertEquals("[{\"type\":\"object\",\"properties\":{\"errors\":{\"type\":\"array\","
                + "\"mapping\":\"$.rows[0].errors\"}}}]",
                IkanosMappers.json().writeValueAsString(operation(spec, "commands", "apply")
                        .getResponses().get("422").getOutputParameters()));
    }

    @Test
    void expandAllShouldShapeADeclaredResponseBodyWithASchemaInStepsMode() throws Exception {
        IkanosSpec spec = rest("""
                definitions:
                  schemas:
                    refusal:
                      type: object
                      properties:
                        errors: { type: array }
                """, """
                commands:
                  path: "/commands"
                  operations:
                    apply:
                      method: POST
                      steps:
                        - name: apply
                          type: call
                          what: rules.apply-command
                      mappings:
                        - target: result
                          value: "$.apply.result"
                      outputParameters:
                        result: { type: string }
                      responses:
                        "422":
                          when: "apply.ok == false"
                          mappings:
                            - target: refusal
                              value: "$.apply"
                          outputParameters:
                            refusal:
                              schema: refusal
                """);

        DefinitionsExpander.Result result = DefinitionsExpander.expandAll(spec);

        assertEquals(List.of(), result.errors());
        OutputParameterSpec refusal = operation(spec, "commands", "apply").getResponses()
                .get("422").getOutputParameters().get(0);
        assertNull(refusal.getSchema());
        assertEquals(List.of("errors"), names(refusal.getProperties()));
    }

    private static IkanosSpec rest(String definitions, String resources) throws Exception {
        return IkanosMappers.yaml().readValue("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: rest
                      port: 3002
                      namespace: api
                %s      resources:
                %s""".formatted(IKANOS, definitions.indent(6), resources.indent(8)),
                IkanosSpec.class);
    }

    private static RestServerResourceSpec resource(IkanosSpec spec, String name) {
        return ((RestServerSpec) spec.getCapability().getExposes().get(0)).getResources()
                .get(name);
    }

    private static RestServerOperationSpec operation(IkanosSpec spec, String resource,
            String name) {
        return resource(spec, resource).getOperations().get(name);
    }

    private static List<String> names(List<? extends StructureSpec<?>> specs) {
        return specs.stream().map(StructureSpec::getName).toList();
    }
}
