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
 * The stateful options of a trigger (plan items 20 and 21): one at a time, their fields only
 * with them, and the bounds of open issue B7.
 */
class EventsValidatorStatefulTest {

    /** The trigger of flow {@code clear-departure} in {@link EventsValidatorTest#document()}. */
    private static final String TRIGGER = """
                            event: voyages.ship-departed
                            with: { imo: "$.data.imo" }
                """;

    private static List<String> errorsWith(String trigger) {
        String yaml = EventsValidatorTest.document();
        assertTrue(yaml.contains(TRIGGER));
        IkanosSpec spec = IkanosMappers.yaml().readValue(yaml.replace(TRIGGER, trigger),
                IkanosSpec.class);
        return EventsValidator.check(spec).errors();
    }

    private static void assertOneError(String trigger, String part) {
        List<String> errors = errorsWith(trigger);
        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains(part), errors.get(0));
    }

    @Test
    void checkShouldAcceptEachStatefulOptionWithItsBounds() {
        for (String option : List.of("""
                            events: [voyages.ship-departed, registry.ship-status-changed]
                            correlate: "$.data.imo"
                            complete: "correlation.count >= 2 && has(correlation.key)"
                            withinMs: 60000
                            onTimeout: start
                            maxEvents: 10
                            onOverflow: drop-oldest
                            with: { imo: "$.correlation.key" }
                """, """
                            event: voyages.ship-departed
                            correlate: "$.data.imo"
                            complete: { count: 2 }
                            withinMs: 60000
                            maxEvents: 10
                            with: { imo: "$.correlation.key" }
                """, """
                            event: voyages.ship-departed
                            window: { kind: hopping, sizeMs: 60000, advanceMs: 10000 }
                            groupBy: "$.data.imo"
                            maxEvents: 100
                            with: { imo: "$.window.key" }
                """, """
                            event: voyages.ship-departed
                            window: { kind: session, sizeMs: 60000 }
                            maxEvents: 100
                            with: { imo: "$.window.key" }
                """, """
                            event: voyages.ship-departed
                            groupBy: "$.data.imo"
                            debounce: 1000
                            with: { imo: "$.data.imo" }
                """, """
                            event: voyages.ship-departed
                            throttle: 1000
                            with: { imo: "$.data.imo" }
                """)) {
            assertEquals(List.of(), errorsWith(option), option);
        }
    }

    @Test
    void checkShouldRefuseACorrelationWithoutItsBounds() {
        List<String> errors = errorsWith("""
                            event: voyages.ship-departed
                            correlate: "$.data.imo"
                            with: { imo: "$.correlation.key" }
                """);
        assertEquals(3, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("without complete"), errors.get(0));
        assertTrue(errors.get(1).contains("without withinMs"), errors.get(1));
        assertTrue(errors.get(2).contains("without maxEvents"), errors.get(2));
    }

    @Test
    void checkShouldRefuseAWindowWithoutMaxEvents() {
        assertOneError("""
                            event: voyages.ship-departed
                            window: { kind: tumbling, sizeMs: 60000 }
                            with: { imo: "$.data.imo" }
                """, "a window without maxEvents");
    }

    @Test
    void checkShouldRefuseTwoStatefulOptions() {
        assertOneError("""
                            event: voyages.ship-departed
                            window: { kind: tumbling, sizeMs: 60000 }
                            maxEvents: 10
                            debounce: 1000
                            with: { imo: "$.data.imo" }
                """, "declares window and debounce");
    }

    @Test
    void checkShouldRefuseCorrelationFieldsWithoutCorrelate() {
        assertOneError("""
                            event: voyages.ship-departed
                            debounce: 1000
                            withinMs: 1000
                            with: { imo: "$.data.imo" }
                """, "withinMs without correlate");
        assertOneError("""
                            event: voyages.ship-departed
                            debounce: 1000
                            maxEvents: 10
                            with: { imo: "$.data.imo" }
                """, "maxEvents without correlate or window");
    }

    @Test
    void checkShouldRefuseAGroupByThatKeysNothing() {
        assertOneError("""
                            event: voyages.ship-departed
                            groupBy: "$.data.imo"
                            with: { imo: "$.data.imo" }
                """, "groupBy without window");
        assertOneError("""
                            event: voyages.ship-departed
                            correlate: "$.data.imo"
                            groupBy: "$.data.imo"
                            complete: all
                            withinMs: 1000
                            maxEvents: 10
                            with: { imo: "$.data.imo" }
                """, "groupBy with correlate");
    }

    @Test
    void checkShouldRefuseKeyTtlMsWithAStatefulOption() {
        assertOneError("""
                            event: voyages.ship-departed
                            throttle: 1000
                            keyTtlMs: 1000
                            with: { imo: "$.data.imo" }
                """, "keyTtlMs with throttle");
    }

    @Test
    void checkShouldRefuseKeyWithAStatefulOption() {
        assertOneError("""
                            event: voyages.ship-departed
                            debounce: 1000
                            groupBy: "$.data.imo"
                            key: "data.imo"
                            with: { imo: "$.data.imo" }
                """, "key with debounce");
    }

    @Test
    void checkShouldRefuseACountPastMaxEvents() {
        assertOneError("""
                            event: voyages.ship-departed
                            correlate: "$.data.imo"
                            complete: { count: 5 }
                            withinMs: 1000
                            maxEvents: 4
                            with: { imo: "$.data.imo" }
                """, "could never complete");
    }

    @Test
    void checkShouldRefuseACompleteConditionOverAnUnknownName() {
        assertOneError("""
                            event: voyages.ship-departed
                            correlate: "$.data.imo"
                            complete: "window.count > 2"
                            withinMs: 1000
                            maxEvents: 4
                            with: { imo: "$.data.imo" }
                """, "The on.complete of flow 'voyages.clear-departure'");
    }

    @Test
    void checkShouldRefuseACorrelatedNameThatIsAFieldOfTheCorrelation() {
        String yaml = EventsValidatorTest.document()
                .replace("ship-departed", "count")
                .replace(TRIGGER.replace("ship-departed", "count"), """
                            event: voyages.count
                            correlate: "$.data.imo"
                            complete: all
                            withinMs: 1000
                            maxEvents: 4
                            with: { imo: "$.data.imo" }
                """);
        List<String> errors = EventsValidator.check(IkanosMappers.yaml().readValue(yaml,
                IkanosSpec.class)).errors();
        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("is a field of $.correlation"), errors.get(0));
    }

    @Test
    void checkShouldBoundTheWindowsAHoppingEventFallsIn() {
        assertOneError("""
                            event: voyages.ship-departed
                            window: { kind: hopping, sizeMs: 1000, advanceMs: 1000 }
                            maxEvents: 10
                            with: { imo: "$.data.imo" }
                """, "use a tumbling window");
        assertOneError("""
                            event: voyages.ship-departed
                            window: { kind: hopping, sizeMs: 100000, advanceMs: 10 }
                            maxEvents: 10
                            with: { imo: "$.data.imo" }
                """, "falls in 10000 windows");
        assertOneError("""
                            event: voyages.ship-departed
                            window: { kind: tumbling, sizeMs: 1000, advanceMs: 10 }
                            maxEvents: 10
                            with: { imo: "$.data.imo" }
                """, "only a hopping window advances");
        assertOneError("""
                            event: voyages.ship-departed
                            window: { kind: session, sizeMs: 1000 }
                            maxEvents: 10
                            onOverflow: drop-oldest
                            with: { imo: "$.data.imo" }
                """, "closes when it holds maxEvents");
    }
}
