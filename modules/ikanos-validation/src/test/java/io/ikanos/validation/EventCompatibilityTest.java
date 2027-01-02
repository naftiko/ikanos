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
import io.ikanos.spec.events.McpExposedEventSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.ikanos.validation.EventCompatibility.Change;
import io.ikanos.validation.EventCompatibility.Direction;
import io.ikanos.validation.EventCompatibility.Findings;
import tools.jackson.databind.JsonNode;

/** Whether an event type changed compatibly (plan items 26 and 32). */
class EventCompatibilityTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private static JsonNode schema(String json) {
        return IkanosMappers.json().readTree(json);
    }

    private static List<Change> payload(String before, String after) {
        return EventCompatibility.breaking(schema(before), schema(after), Direction.PAYLOAD);
    }

    private static List<Change> input(String before, String after) {
        return EventCompatibility.breaking(schema(before), schema(after), Direction.INPUT);
    }

    private static final String IMO_REQUIRED = """
            {"type":"object","properties":{"imo":{"type":"string"}},"required":["imo"]}""";
    private static final String IMO_OPTIONAL = """
            {"type":"object","properties":{"imo":{"type":"string"}}}""";
    private static final String IMO_NUMBER = """
            {"type":"object","properties":{"imo":{"type":"number"}},"required":["imo"]}""";
    private static final String EMPTY = """
            {"type":"object"}""";

    @Test
    void breakingShouldFindAPayloadFieldRemoved() {
        List<Change> changes = payload(IMO_REQUIRED, EMPTY);

        assertEquals(1, changes.size(), changes.toString());
        assertEquals("$.imo", changes.get(0).path());
    }

    @Test
    void breakingShouldAcceptAPayloadFieldAddedOrMadeRequired() {
        assertTrue(payload(EMPTY, IMO_REQUIRED).isEmpty());
        assertTrue(payload(IMO_OPTIONAL, IMO_REQUIRED).isEmpty());
    }

    @Test
    void breakingShouldFindAPayloadFieldMadeOptionalOrRetyped() {
        assertEquals(1, payload(IMO_REQUIRED, IMO_OPTIONAL).size());
        assertEquals(1, payload(IMO_REQUIRED, IMO_NUMBER).size());
    }

    @Test
    void breakingShouldFindANestedItemRetyped() {
        String before = """
                {"type":"object","properties":{"crew":{"type":"array",
                 "items":{"type":"object","properties":{"name":{"type":"string"}}}}}}""";
        String after = """
                {"type":"object","properties":{"crew":{"type":"array",
                 "items":{"type":"object","properties":{"name":{"type":"number"}}}}}}""";

        List<Change> changes = payload(before, after);

        assertEquals("$.crew[].name", changes.get(0).path());
    }

    @Test
    void breakingShouldFindAnInputRequiredOrAddedAsRequired() {
        assertEquals(1, input(IMO_OPTIONAL, IMO_REQUIRED).size());
        assertEquals(1, input(EMPTY, IMO_REQUIRED).size());
    }

    @Test
    void breakingShouldAcceptAnOptionalInputAddedOrARequiredOneMadeOptional() {
        assertTrue(input(EMPTY, IMO_OPTIONAL).isEmpty());
        assertTrue(input(IMO_REQUIRED, IMO_OPTIONAL).isEmpty());
    }

    @Test
    void breakingShouldFindAnInputEnumNarrowedAndAPayloadEnumWidened() {
        String ab = """
                {"type":"object","properties":{"flag":{"type":"string","enum":["a","b"]}}}""";
        String a = """
                {"type":"object","properties":{"flag":{"type":"string","enum":["a"]}}}""";

        assertEquals(1, input(ab, a).size());
        assertTrue(input(a, ab).isEmpty());
        assertEquals(1, payload(a, ab).size());
        assertTrue(payload(ab, a).isEmpty());
    }

    /** The {@code inputSchema} of an exposed event's {@code inputParameters}. */
    private static JsonNode inputs(String yaml) {
        McpExposedEventSpec event = IkanosMappers.yaml().readValue(
                "ref: a.b\ninputParameters:\n" + yaml.indent(2), McpExposedEventSpec.class);
        return EventCompatibility.inputSchema(event.getInputParameters());
    }

    private static List<Change> inputChange(String before, String after) {
        return EventCompatibility.breaking(inputs(before), inputs(after), Direction.INPUT);
    }

    @Test
    void inputSchemaShouldCompareTheItemsOfAnArrayInput() {
        List<Change> changes = inputChange("crew: { type: array, items: { type: string } }",
                "crew: { type: array, items: { type: number } }");

        assertEquals(1, changes.size(), changes.toString());
        assertEquals("$.crew[]", changes.get(0).path());
    }

    @Test
    void inputSchemaShouldFindANestedPropertyMadeRequired() {
        List<Change> changes = inputChange("""
                ship: { type: object, properties: { imo: { type: string } } }""", """
                ship: { type: object, properties: { imo: { type: string } },
                        requiredProperties: [imo] }""");

        assertEquals(1, changes.size(), changes.toString());
        assertEquals("$.ship.imo", changes.get(0).path());
    }

    @Test
    void inputSchemaShouldTakeAnUntypedInputAsTheStringItIsAdvertisedAs() {
        assertTrue(inputChange("imo: { description: The ship }",
                "imo: { type: string, description: The ship }").isEmpty());
    }

    private static IkanosSpec capability(String version, String fields) {
        return capability(version, fields, true);
    }

    private static IkanosSpec capability(String version, String fields, boolean exposed) {
        String versionLine = version == null ? "" : "          version: \"" + version + "\"\n";
        return IkanosMappers.yaml().readValue("""
                ikanos: "%s"
                info:
                  title: Voyages
                  description: Voyages
                capability:
                  aggregates:
                    - title: Voyages
                      namespace: voyages
                      events:
                        ship-departed:
                          description: A ship left
                %s          outputParameters:
                %s
                  exposes:
                    - type: mcp
                      namespace: shipyard
                      port: 3000
                %s""".formatted(IKANOS, versionLine, fields, exposed ? """
                      events:
                        departures:
                          ref: voyages.ship-departed
                """ : ""), IkanosSpec.class);
    }

    private static final String IMO = "            imo: { type: string, required: true }";
    private static final String IMO_AND_BERTH = IMO
            + "\n            berth: { type: string }";

    @Test
    void lintShouldAcceptAnAdditiveChangeWithoutVersions() {
        Findings findings = EventCompatibility.lint(capability(null, IMO),
                capability(null, IMO_AND_BERTH));

        assertTrue(findings.errors().isEmpty(), findings.toString());
        assertTrue(findings.warnings().isEmpty(), findings.toString());
    }

    @Test
    void lintShouldRefuseABreakingChangeWithoutAMajorVersion() {
        Findings findings = EventCompatibility.lint(capability("1.2", IMO_AND_BERTH),
                capability("1.3", IMO));

        // The contract and the exposed event that serves it
        assertEquals(2, findings.errors().size(), findings.toString());
        assertTrue(findings.errors().get(0).startsWith("[" + EventCompatibility.RULE + "]"));
        assertTrue(findings.errors().get(0).contains("$.berth"), findings.toString());
    }

    @Test
    void lintShouldWarnOfABreakingChangeUnderANewMajorVersion() {
        Findings findings = EventCompatibility.lint(capability("1.2", IMO_AND_BERTH),
                capability("2.0", IMO));

        assertTrue(findings.errors().isEmpty(), findings.toString());
        assertEquals(2, findings.warnings().size(), findings.toString());
    }

    @Test
    void lintShouldRefuseALoweredVersion() {
        Findings findings = EventCompatibility.lint(capability("2.0", IMO),
                capability("1.9", IMO));

        assertEquals(2, findings.errors().size(), findings.toString());
        assertTrue(findings.errors().get(0).contains("lowered"), findings.toString());
    }

    @Test
    void lintShouldWarnOfARemovedExposedEvent() {
        IkanosSpec current = capability(null, IMO, false);

        Findings findings = EventCompatibility.lint(capability(null, IMO), current);

        assertTrue(findings.errors().isEmpty(), findings.toString());
        assertEquals(1, findings.warnings().size(), findings.toString());
    }

    private static IkanosSpec importing(String ref) {
        return IkanosMappers.yaml().readValue("""
                ikanos: "%s"
                info:
                  title: Voyages
                  description: Voyages
                capability:
                  exposes:
                    - type: mcp
                      namespace: shipyard
                      port: 3000
                      events:
                        departures:
                          ref: %s
                """.formatted(IKANOS, ref), IkanosSpec.class);
    }

    @Test
    void lintShouldWarnThatAnImportedContractsPayloadWasNotChecked() {
        IkanosSpec spec = importing("imported.ship-departed");

        Findings findings = EventCompatibility.lint(spec, spec);

        assertTrue(findings.errors().isEmpty(), findings.toString());
        assertEquals(1, findings.warnings().size(), findings.toString());
        assertTrue(findings.warnings().get(0).contains("not checked"), findings.toString());
    }

    @Test
    void lintShouldNotCompareThePayloadWhenAContractMovesIntoAnImportedAggregate() {
        Findings findings = EventCompatibility.lint(capability(null, IMO),
                importing("voyages.ship-departed"));

        assertTrue(findings.errors().isEmpty(), findings.toString());
        assertTrue(findings.warnings().stream().anyMatch(w -> w.contains("not checked")),
                findings.toString());
    }

    @Test
    void majorOfShouldReadTheFirstPartAndZeroWithoutVersion() {
        assertEquals(2, EventCompatibility.majorOf("2.1.3"));
        assertEquals(0, EventCompatibility.majorOf(null));
        assertTrue(EventCompatibility.compareVersions("1.10", "1.9") > 0);
        assertEquals(0, EventCompatibility.compareVersions("1", "1.0.0"));
    }
}
