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

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SpecificationVersion;

import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.IkanosMetaSchemaFactory;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;

/**
 * The schedule of a flow trigger ({@code on.schedule}): what the schema accepts, the one form it
 * requires, the options it refuses beside it, and how it reads.
 */
class ScheduleTriggerSchemaValidationTest {

    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        InputStream schemaStream = ScheduleTriggerSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json");
        JsonNode schemaNode = IkanosMappers.json().readTree(schemaStream);
        schema = IkanosMetaSchemaFactory.getInstance(SpecificationVersion.DRAFT_2020_12)
                .getSchema(schemaNode);
    }

    private static String capability(String on) {
        return """
                ikanos: "%s"
                capability:
                  aggregates:
                    - title: Finance
                      namespace: finance
                      events:
                        reconciliation-done:
                          description: A day was reconciled
                          outputParameters:
                            day: { type: string }
                      flows:
                        nightly-reconcile:
                          description: Reconciles the day's ledger
                          on:
                %s
                          inputParameters:
                            day: { type: string, description: The day }
                          steps:
                            - name: report
                              type: emit
                              event: finance.reconciliation-done
                              with: { day: "{{day}}" }
                  exposes:
                    - type: control
                      port: 9090
                """.formatted(VersionHelper.getSchemaVersion(), on);
    }

    private static List<Error> validate(String on) throws Exception {
        return schema.validate(IkanosMappers.yaml().readTree(capability(on)));
    }

    private static FlowTriggerSpec read(String on) {
        IkanosSpec spec = IkanosMappers.yaml().readValue(capability(on), IkanosSpec.class);
        return spec.getCapability().getAggregates().values().iterator().next().getFlows()
                .values().iterator().next().getOn();
    }

    private static final String CRON = """
                            schedule:
                              cron: "0 2 * * *"
                              timezone: Europe/Paris
                              startAt: "2027-01-01T00:00:00+01:00"
                              endAt: "2028-01-01T00:00:00Z"
                              overlap: queue
                              catchUp: all
                              maxCatchUp: 7
                              jitterMs: 30000
                            when: "!data.manual"
                            key: "data.scheduledAt"
                            with: { day: "$.data.scheduledAt" }
            """;

    private static final String EVERY = """
                            schedule:
                              everyMs: 60000
                            with: { day: "$.data.scheduledAt" }
            """;

    @Test
    void schemaShouldAcceptACronScheduleAndReadIt() throws Exception {
        assertEquals(List.of(), validate(CRON));
        FlowTriggerSpec on = read(CRON);
        assertTrue(on.getEventNames().isEmpty());
        ScheduleSpec schedule = on.getSchedule();
        assertEquals("0 2 * * *", schedule.getCron());
        assertNull(schedule.getEveryMs());
        assertEquals("Europe/Paris", schedule.zone());
        assertEquals("2027-01-01T00:00:00+01:00", schedule.getStartAt());
        assertEquals("2028-01-01T00:00:00Z", schedule.getEndAt());
        assertEquals(ScheduleSpec.OVERLAP_QUEUE, schedule.overlapPolicy());
        assertEquals(ScheduleSpec.CATCH_UP_ALL, schedule.catchUpPolicy());
        assertEquals(7, schedule.catchUpLimit());
        assertEquals(30000L, schedule.getJitterMs());
    }

    @Test
    void schemaShouldAcceptAPeriodScheduleAndReadItsDefaults() throws Exception {
        assertEquals(List.of(), validate(EVERY));
        ScheduleSpec schedule = read(EVERY).getSchedule();
        assertEquals(60000L, schedule.getEveryMs());
        assertNull(schedule.getCron());
        assertEquals("UTC", schedule.zone());
        assertEquals(ScheduleSpec.OVERLAP_SKIP, schedule.overlapPolicy());
        assertEquals(ScheduleSpec.CATCH_UP_ONE, schedule.catchUpPolicy());
        assertEquals(100, schedule.catchUpLimit());
    }

    @Test
    void schemaShouldRequireExactlyOneFormOfSchedule() throws Exception {
        assertFalse(validate(EVERY.replace("everyMs: 60000", "overlap: skip")).isEmpty());
        assertFalse(validate(EVERY.replace("everyMs: 60000",
                "everyMs: 60000\n                  cron: \"0 2 * * *\"")).isEmpty());
    }

    @Test
    void schemaShouldRefuseAScheduleBesideAnEvent() throws Exception {
        assertFalse(validate(EVERY + "                event: finance.reconciliation-done\n")
                .isEmpty());
        assertFalse(validate(EVERY + "                events: [finance.reconciliation-done,"
                + " finance.other-done]\n").isEmpty());
    }

    @Test
    void schemaShouldRefuseTheOptionsOnlyEventsReadBesideASchedule() throws Exception {
        for (String option : List.of("debounce: 1000", "throttle: 1000", "keyTtlMs: 60000",
                "ordered: key", "groupBy: \"$.data.scheduledAt\"", "maxEvents: 10",
                "window: { kind: tumbling, sizeMs: 60000 }")) {
            assertFalse(validate(EVERY + "                " + option + "\n").isEmpty(), option);
        }
    }

    @Test
    void schemaShouldRefuseAPeriodUnderAMinuteAndACronThatHasNotFiveFields() throws Exception {
        assertFalse(validate(EVERY.replace("60000", "59999")).isEmpty());
        assertFalse(validate(CRON.replace("0 2 * * *", "0 2 * *")).isEmpty());
        assertFalse(validate(CRON.replace("0 2 * * *", "0 0 2 * * *")).isEmpty());
        assertFalse(validate(CRON.replace("0 2 * * *", "@daily")).isEmpty());
    }

    @Test
    void schemaShouldRefuseUnknownPoliciesAndFields() throws Exception {
        assertFalse(validate(CRON.replace("overlap: queue", "overlap: cancel")).isEmpty());
        assertFalse(validate(CRON.replace("catchUp: all", "catchUp: some")).isEmpty());
        assertFalse(validate(CRON.replace("maxCatchUp: 7", "maxCatchUp: 0")).isEmpty());
        assertFalse(validate(CRON.replace("jitterMs: 30000", "jitterMs: -1")).isEmpty());
        assertFalse(validate(CRON.replace("jitterMs: 30000", "intervalMs: 30000")).isEmpty());
    }
}
