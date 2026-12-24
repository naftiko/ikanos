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
import io.ikanos.spec.util.IkanosMappers;

/**
 * The schedule of a trigger ({@code on.schedule}): one form, a cron and a zone that read, a
 * period of a minute at least, bounds in order, and none of the options only events have.
 */
class EventsValidatorScheduleTest {

    /** The trigger of flow {@code clear-departure} in {@link EventsValidatorTest#document()}. */
    private static final String TRIGGER = """
                            event: voyages.ship-departed
                            with: { imo: "$.data.imo" }
                """;

    private static EventsValidator.Findings findingsWith(String trigger) {
        String yaml = EventsValidatorTest.document();
        assertTrue(yaml.contains(TRIGGER));
        IkanosSpec spec = IkanosMappers.yaml().readValue(yaml.replace(TRIGGER, trigger),
                IkanosSpec.class);
        return EventsValidator.check(spec);
    }

    private static void assertOneError(String trigger, String part) {
        List<String> errors = findingsWith(trigger).errors();
        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains(part), errors.get(0));
    }

    @Test
    void checkShouldAcceptACronScheduleWithItsOptions() {
        assertEquals(List.of(), findingsWith("""
                            schedule:
                              cron: "0 2 * * MON-FRI"
                              timezone: Europe/Paris
                              startAt: "2027-01-01T00:00:00+01:00"
                              endAt: "2028-01-01T00:00:00Z"
                              overlap: queue
                              catchUp: all
                              maxCatchUp: 7
                              jitterMs: 30000
                            when: "data.missed == 0 && !data.manual"
                            key: "data.scheduledAt"
                            with: { imo: "$.data.scheduledAt" }
                """).errors());
    }

    @Test
    void checkShouldAcceptAPeriodSchedule() {
        EventsValidator.Findings findings = findingsWith("""
                            schedule:
                              everyMs: 60000
                              jitterMs: 59999
                            with: { imo: "$.data.scheduledAt" }
                """);
        assertEquals(List.of(), findings.errors());
        assertEquals(List.of(), findings.warnings());
    }

    @Test
    void checkShouldRefuseAScheduleBesideAnEvent() {
        assertOneError("""
                            event: voyages.ship-departed
                            schedule: { cron: "0 2 * * *" }
                            with: { imo: "$.data.imo" }
                """, "is declared beside event: a flow starts on a schedule or on events");
    }

    @Test
    void checkShouldRefuseAScheduleWithBothFormsOrNone() {
        assertOneError("""
                            schedule: { cron: "0 2 * * *", everyMs: 60000 }
                            with: { imo: "$.data.scheduledAt" }
                """, "declares both cron and everyMs");
        assertOneError("""
                            schedule: { overlap: skip }
                            with: { imo: "$.data.scheduledAt" }
                """, "declares neither cron and everyMs");
    }

    @Test
    void checkShouldRefuseACronThatDoesNotRead() {
        assertOneError("""
                            schedule: { cron: "0 0 2 * * *" }
                            with: { imo: "$.data.scheduledAt" }
                """, "is not valid: a cron expression has five fields");
        assertOneError("""
                            schedule: { cron: "0 25 * * *" }
                            with: { imo: "$.data.scheduledAt" }
                """, "(hour) is out of 0-23");
    }

    @Test
    void checkShouldRefuseAnUnknownTimeZone() {
        assertOneError("""
                            schedule: { cron: "0 2 * * *", timezone: Europe/Lutece }
                            with: { imo: "$.data.scheduledAt" }
                """, "The timezone 'Europe/Lutece'");
    }

    @Test
    void checkShouldWarnOfATimeZoneAPeriodDoesNotRead() {
        EventsValidator.Findings findings = findingsWith("""
                            schedule: { everyMs: 3600000, timezone: Europe/Paris }
                            with: { imo: "$.data.scheduledAt" }
                """);
        assertEquals(List.of(), findings.errors());
        assertEquals(1, findings.warnings().size(), findings.warnings().toString());
        assertTrue(findings.warnings().get(0).contains("is not read"),
                findings.warnings().get(0));
    }

    @Test
    void checkShouldRefuseAPeriodShorterThanAMinute() {
        assertOneError("""
                            schedule: { everyMs: 59999 }
                            with: { imo: "$.data.scheduledAt" }
                """, "fires once a minute at most");
    }

    @Test
    void checkShouldRefuseBoundsThatDoNotReadOrAreOutOfOrder() {
        assertOneError("""
                            schedule: { cron: "0 2 * * *", startAt: "tomorrow" }
                            with: { imo: "$.data.scheduledAt" }
                """, "The startAt 'tomorrow'");
        assertOneError("""
                            schedule:
                              cron: "0 2 * * *"
                              startAt: "2027-06-01T00:00:00Z"
                              endAt: "2027-01-01T00:00:00Z"
                            with: { imo: "$.data.scheduledAt" }
                """, "is not after its startAt");
    }

    @Test
    void checkShouldRefuseAJitterThatReachesThePeriod() {
        assertOneError("""
                            schedule: { everyMs: 60000, jitterMs: 60000 }
                            with: { imo: "$.data.scheduledAt" }
                """, "is not less than its everyMs");
    }

    @Test
    void checkShouldRefuseTheOptionsOnlyEventsHave() {
        List<String> errors = findingsWith("""
                            schedule: { cron: "0 2 * * *" }
                            debounce: 1000
                            keyTtlMs: 60000
                            ordered: key
                            with: { imo: "$.data.scheduledAt" }
                """).errors();
        // And a fourth: the flow's await step, which no ordered trigger takes
        assertEquals(4, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("beside debounce"), errors.get(0));
        assertTrue(errors.get(1).contains("beside keyTtlMs"), errors.get(1));
        assertTrue(errors.get(2).contains("beside ordered"), errors.get(2));
    }

    @Test
    void checkShouldRefuseAFieldOfAStatefulOptionBesideASchedule() {
        assertOneError("""
                            schedule: { cron: "0 2 * * *" }
                            maxEvents: 10
                            with: { imo: "$.data.scheduledAt" }
                """, "beside maxEvents");
        assertOneError("""
                            schedule: { cron: "0 2 * * *" }
                            groupBy: "$.data.scheduledAt"
                            with: { imo: "$.data.scheduledAt" }
                """, "beside groupBy");
    }

    @Test
    void checkShouldRefuseARequiredInputTheScheduleDoesNotBind() {
        assertOneError("""
                            schedule: { cron: "0 2 * * *" }
                """, "The required input 'imo'");
    }

    @Test
    void checkShouldRefusePoliciesAndACapOutOfRange() {
        assertOneError("""
                            schedule: { cron: "0 2 * * *", overlap: cancel }
                            with: { imo: "$.data.scheduledAt" }
                """, "declare skip, queue or allow");
        assertOneError("""
                            schedule: { cron: "0 2 * * *", catchUp: some }
                            with: { imo: "$.data.scheduledAt" }
                """, "declare none, one or all");
        assertOneError("""
                            schedule: { cron: "0 2 * * *", catchUp: all, maxCatchUp: 0 }
                            with: { imo: "$.data.scheduledAt" }
                """, "declare from 1 to 10000");
    }
}
