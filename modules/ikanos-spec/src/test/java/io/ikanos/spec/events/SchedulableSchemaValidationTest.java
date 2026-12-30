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
package io.ikanos.spec.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SpecificationVersion;

import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.IkanosMetaSchemaFactory;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;

/**
 * The schedules callers create at run time: what the schema accepts of {@code schedulable} on a
 * flow, of {@code schedule} on an MCP tool and of {@code schedules} on its adapter, and how
 * they read.
 */
class SchedulableSchemaValidationTest {

    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        InputStream schemaStream = SchedulableSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json");
        JsonNode schemaNode = IkanosMappers.json().readTree(schemaStream);
        schema = IkanosMetaSchemaFactory.getInstance(SpecificationVersion.DRAFT_2020_12)
                .getSchema(schemaNode);
    }

    private static final String SCHEDULABLE = """
                      schedulable:
                        forms: [at, cron, everyMs]
                        minIntervalMs: 3600000
                        maxPerPrincipal: 20
                        maxLifetimeMs: 7776000000
                        with: { scheduleId: "$.data.scheduleId" }
            """;

    private static final String TOOL = """
                    schedule-quote-check:
                      description: Check a quote's reply later, once or on a schedule.
                      schedule: sales.check-quote-reply
            """;

    private static final String SCHEDULES = """
                  schedules:
                    list: list-schedules
                    cancel: cancel_schedule
                    adminScope: "schedules:admin"
            """;

    private static String capability(String schedulable, String tool, String schedules) {
        return """
                ikanos: "%s"
                capability:
                  aggregates:
                    - title: Sales
                      namespace: sales
                      flows:
                        check-quote-reply:
                          description: Checks whether a quote was answered
                %s
                          inputParameters:
                            quoteId: { type: string, description: The quote, required: true }
                            scheduleId: { type: string, description: The schedule }
                          outputParameters:
                            answered: { type: string, value: "yes" }
                  exposes:
                    - type: mcp
                      namespace: sales-agent
                      port: 3001
                      tools:
                %s
                %s
                    - type: control
                      port: 9090
                """.formatted(VersionHelper.getSchemaVersion(), schedulable, tool, schedules);
    }

    private static List<Error> validate(String schedulable, String tool, String schedules)
            throws Exception {
        return schema.validate(IkanosMappers.yaml().readTree(
                capability(schedulable, tool, schedules)));
    }

    @Test
    void schemaShouldAcceptASchedulableFlowItsToolAndTheSchedulesTools() throws Exception {
        List<Error> errors = validate(SCHEDULABLE, TOOL, SCHEDULES);

        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void schemaShouldRefuseASchedulableWithoutOneOfItsBounds() throws Exception {
        for (String bound : List.of("minIntervalMs", "maxPerPrincipal", "maxLifetimeMs")) {
            String without = SCHEDULABLE.lines().filter(line -> !line.contains(bound))
                    .reduce("", (all, line) -> all + line + "\n");

            assertFalse(validate(without, TOOL, SCHEDULES).isEmpty(), bound);
        }
    }

    @Test
    void schemaShouldRefuseASchedulableWithoutForms() throws Exception {
        assertFalse(validate(SCHEDULABLE.replace("forms: [at, cron, everyMs]", "forms: []"),
                TOOL, SCHEDULES).isEmpty());
    }

    @Test
    void schemaShouldRefuseAFormItDoesNotKnow() throws Exception {
        assertFalse(validate(SCHEDULABLE.replace("everyMs]", "weekly]"), TOOL, SCHEDULES)
                .isEmpty());
    }

    @Test
    void schemaShouldRefuseAnIntervalUnderAMinute() throws Exception {
        assertFalse(validate(SCHEDULABLE.replace("minIntervalMs: 3600000",
                "minIntervalMs: 59999"), TOOL, SCHEDULES).isEmpty());
    }

    @Test
    void schemaShouldRefuseASchedulableBesideATrigger() throws Exception {
        String beside = SCHEDULABLE + """
                          on:
                            schedule:
                              everyMs: 3600000
                """;

        assertFalse(validate(beside, TOOL, SCHEDULES).isEmpty());
    }

    @Test
    void schemaShouldRefuseAScheduleToolThatAlsoRunsSomething() throws Exception {
        for (String extra : List.of("ref: sales.check-quote-reply", "call: quotes.get-quote",
                "with: { quoteId: \"{{id}}\" }",
                "inputParameters: { id: { type: string, description: An id } }")) {
            assertFalse(validate(SCHEDULABLE, TOOL + "          " + extra + "\n", SCHEDULES)
                    .isEmpty(), extra);
        }
    }

    @Test
    void schemaShouldRefuseAScheduleToolWithoutDescription() throws Exception {
        String bare = TOOL.lines().filter(line -> !line.contains("description"))
                .reduce("", (all, line) -> all + line + "\n");

        assertFalse(validate(SCHEDULABLE, bare, SCHEDULES).isEmpty());
    }

    @Test
    void schemaShouldAcceptHintsAndAuthorizationOnAScheduleTool() throws Exception {
        String tool = TOOL + """
                          hints: { destructive: true }
                          tags: [scheduling]
                """;

        List<Error> errors = validate(SCHEDULABLE, tool, SCHEDULES);

        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void schemaShouldRefuseSchedulesWithoutItsCancelTool() throws Exception {
        String listOnly = SCHEDULES.lines().filter(line -> !line.contains("cancel:"))
                .reduce("", (all, line) -> all + line + "\n");

        assertFalse(validate(SCHEDULABLE, TOOL, listOnly).isEmpty());
    }

    @Test
    void schemaShouldTakeASharedOwnerThatIsABoolean() throws Exception {
        List<Error> errors = validate(SCHEDULABLE, TOOL, SCHEDULES.replace(
                "adminScope: \"schedules:admin\"", "sharedOwner: true"));

        assertTrue(errors.isEmpty(), errors.toString());
        assertFalse(validate(SCHEDULABLE, TOOL, SCHEDULES + "        sharedOwner: everyone\n")
                .isEmpty());
    }

    @Test
    void specShouldShareNoOwnerUnlessDeclared() {
        for (Map.Entry<String, Boolean> declared : Map.of("", false,
                "        sharedOwner: false\n", false, "        sharedOwner: true\n", true)
                .entrySet()) {
            IkanosSpec spec = IkanosMappers.yaml().readValue(capability(SCHEDULABLE, TOOL,
                    SCHEDULES + declared.getKey()), IkanosSpec.class);
            McpServerSpec mcp = (McpServerSpec) spec.getCapability().getExposes().get(0);

            assertEquals(declared.getValue(), mcp.getSchedules().sharesOwner());
            assertEquals(!declared.getKey().isEmpty(), IkanosMappers.json()
                    .writeValueAsString(spec).contains("sharedOwner"));
        }
    }

    @Test
    @org.junit.jupiter.api.DisplayName("the shipped capability-mcp-schedules.yml is valid")
    void schemaShouldAcceptTheShippedSchedulesExample() throws Exception {
        try (InputStream in = SchedulableSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/examples/capability-mcp-schedules.yml")) {
            List<Error> errors = schema.validate(IkanosMappers.yaml().readTree(in));

            assertTrue(errors.isEmpty(), errors.toString());
        }
    }

    @Test
    void schemaShouldRefuseAToolNameWithADotInSchedules() throws Exception {
        assertFalse(validate(SCHEDULABLE, TOOL, SCHEDULES.replace("list-schedules",
                "list.schedules")).isEmpty());
    }

    @Test
    void specShouldReadTheSchedulableBoundsAndBindings() {
        IkanosSpec spec = IkanosMappers.yaml().readValue(
                capability(SCHEDULABLE, TOOL, SCHEDULES), IkanosSpec.class);

        SchedulableSpec schedulable = spec.getCapability().getAggregates().values().iterator()
                .next().getFlows().values().iterator().next().getSchedulable();

        assertEquals(List.of("at", "cron", "everyMs"), schedulable.getForms());
        assertEquals(3_600_000L, schedulable.getMinIntervalMs());
        assertEquals(20, schedulable.getMaxPerPrincipal());
        assertEquals(7_776_000_000L, schedulable.getMaxLifetimeMs());
        assertEquals(Map.of("scheduleId", "$.data.scheduleId"), schedulable.getWith());
    }

    @Test
    void specShouldReadTheScheduleToolAndTheSchedulesTools() {
        IkanosSpec spec = IkanosMappers.yaml().readValue(
                capability(SCHEDULABLE, TOOL, SCHEDULES), IkanosSpec.class);

        McpServerSpec mcp = (McpServerSpec) spec.getCapability().getExposes().get(0);

        assertEquals("sales.check-quote-reply",
                mcp.getTools().get("schedule-quote-check").getSchedule());
        assertNull(mcp.getTools().get("schedule-quote-check").getScheduleAction());
        assertEquals("list-schedules", mcp.getSchedules().getList());
        assertEquals("cancel_schedule", mcp.getSchedules().getCancel());
        assertEquals("schedules:admin", mcp.getSchedules().getAdminScope());
    }

    @Test
    void specShouldNotWriteTheGeneratedToolMarkerBack() {
        IkanosSpec spec = IkanosMappers.yaml().readValue(
                capability(SCHEDULABLE, TOOL, SCHEDULES), IkanosSpec.class);
        McpServerSpec mcp = (McpServerSpec) spec.getCapability().getExposes().get(0);
        mcp.getTools().get("schedule-quote-check").setScheduleAction("list");

        String written = IkanosMappers.json().writeValueAsString(spec);

        assertFalse(written.contains("scheduleAction"), written);
        assertTrue(written.contains("\"schedule\":\"sales.check-quote-reply\""), written);
    }
}
