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
package io.ikanos.durable.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

class EventLogTest {

    private static final Instant NOW = Instant.parse("2026-12-20T10:00:00Z");

    @Test
    void ageCutoffShouldNeverBeYoungerThanTheFloor() {
        EventLog.Retention retention = new EventLog.Retention(Duration.ofMinutes(1), 0,
                Duration.ofMinutes(10));

        assertEquals(NOW.minus(Duration.ofMinutes(10)), retention.ageCutoff(NOW));
    }

    @Test
    void ageCutoffShouldBeAbsentWithoutAWindow() {
        assertNull(new EventLog.Retention(null, 5, Duration.ZERO).ageCutoff(NOW));
    }

    @Test
    void retentionShouldRefuseANegativeCount() {
        assertThrows(IllegalArgumentException.class,
                () -> new EventLog.Retention(null, -1, Duration.ZERO));
    }

    @Test
    void unsupportedShouldRefuseAnAppendSayingWhy() {
        EventLog log = EventLog.unsupported("No event log here");

        UnsupportedOperationException refused = assertThrows(UnsupportedOperationException.class,
                () -> log.append(List.of(new EventRecord("e1", "a", NOW, null))));
        assertEquals("No event log here", refused.getMessage());
    }

    @Test
    void unsupportedShouldRefuseARead() {
        assertThrows(UnsupportedOperationException.class,
                () -> EventLog.unsupported("none").read(Set.of(), 0, 1));
    }
}
