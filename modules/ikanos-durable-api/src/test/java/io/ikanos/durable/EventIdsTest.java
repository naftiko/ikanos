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
package io.ikanos.durable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class EventIdsTest {

    private static final String ID = EventIds.emitted("voyages.record-departure", "evt-42",
            "steps/publish", null);

    @Test
    void emittedShouldGiveTheSameIdForTheSameInputs() {
        assertEquals(ID, EventIds.emitted("voyages.record-departure", "evt-42", "steps/publish",
                null));
    }

    @Test
    void emittedShouldStartWithThePrefixAndHold32HexDigits() {
        assertTrue(ID.matches("evt_[0-9a-f]{32}"), ID);
    }

    @Test
    void emittedShouldChangeWithTheFlow() {
        assertNotEquals(ID, EventIds.emitted("voyages.other", "evt-42", "steps/publish", null));
    }

    @Test
    void emittedShouldChangeWithTheIdempotencyKey() {
        assertNotEquals(ID, EventIds.emitted("voyages.record-departure", "evt-43",
                "steps/publish", null));
    }

    @Test
    void emittedShouldChangeWithTheStep() {
        assertNotEquals(ID, EventIds.emitted("voyages.record-departure", "evt-42",
                "steps/notify", null));
    }

    @Test
    void emittedShouldTellEachItemOfALoopApartAndFromNoLoop() {
        String first = EventIds.emitted("voyages.record-departure", "evt-42", "steps/publish", 0);
        String second = EventIds.emitted("voyages.record-departure", "evt-42", "steps/publish", 1);

        assertNotEquals(first, second);
        assertNotEquals(ID, first);
    }

    @Test
    void emittedShouldNotConfuseInputsThatConcatenateAlike() {
        assertNotEquals(EventIds.emitted("a.b", "cd", "e", null),
                EventIds.emitted("a.bc", "d", "e", null));
    }

    @Test
    void collectedShouldChangeWithTheKeyAndTheStart() {
        String id = EventIds.collected("voyages.clear-departure", "IMO9321483", 1_000L);

        assertEquals(id, EventIds.collected("voyages.clear-departure", "IMO9321483", 1_000L));
        assertNotEquals(id, EventIds.collected("voyages.clear-departure", "IMO9321484", 1_000L));
        assertNotEquals(id, EventIds.collected("voyages.clear-departure", "IMO9321483", 2_000L));
    }

    @Test
    void collectedShouldNeverEqualAnEmittedIdOfTheSameText() {
        assertNotEquals(EventIds.emitted("f", "k", "s", null), EventIds.collected("f", "k", 0));
    }

    @Test
    void emittedShouldRefuseANullInput() {
        assertThrows(NullPointerException.class,
                () -> EventIds.emitted(null, "evt-42", "steps/publish", null));
    }
}
