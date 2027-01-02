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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

public class StoredScheduleTest {

    private static final Instant CREATED = Instant.parse("2026-07-28T08:00:00Z");
    private static final Instant NEXT = CREATED.plusSeconds(60);
    private static final Instant EXPIRES = CREATED.plusSeconds(3600);

    private static StoredSchedule schedule(String owner, byte[] data) {
        return new StoredSchedule("sch-1", "voyages.report", owner, "alice", "bridge-app",
                "everyMs", "60000", null, NEXT, EXPIRES, CREATED, null, null, data);
    }

    @Test
    void scheduleShouldNotExposeItsDataArray() {
        byte[] bytes = {1, 2, 3};
        StoredSchedule schedule = schedule("owner-1", bytes);
        bytes[0] = 9;
        schedule.data()[1] = 9;

        assertArrayEquals(new byte[] {1, 2, 3}, schedule.data());
    }

    @Test
    void schedulesShouldCompareTheirDataByContent() {
        StoredSchedule one = schedule("owner-1", new byte[] {1});
        StoredSchedule same = schedule("owner-1", new byte[] {1});

        assertEquals(one, same);
        assertEquals(one.hashCode(), same.hashCode());
        assertNotEquals(one, schedule("owner-1", new byte[] {2}));
        assertNotEquals(one, schedule("owner-2", new byte[] {1}));
    }

    @Test
    void advancedToShouldChangeOnlyTheNextTimeAndWhatBecameOfTheLastOne() {
        StoredSchedule schedule = schedule("owner-1", new byte[] {1});
        Instant after = NEXT.plusSeconds(60);

        assertEquals(new StoredSchedule("sch-1", "voyages.report", "owner-1", "alice",
                "bridge-app", "everyMs", "60000", null, after, EXPIRES, CREATED, NEXT, "started",
                new byte[] {1}), schedule.advancedTo(after, NEXT, "started"));
    }

    @Test
    void scheduleTextShouldShowNeitherItsDataNorWhoOwnsIt() {
        String text = schedule("owner-1", new byte[] {42}).toString();

        assertTrue(text.contains("sch-1"), text);
        for (String hidden : List.of("owner-1", "alice", "bridge-app", "42")) {
            assertFalse(text.contains(hidden), hidden + " in " + text);
        }
    }

    @Test
    void unsupportedStoreShouldRefuseEveryCallSayingWhy() {
        ScheduleStore store = ScheduleStore.unsupported("no schedules here");
        List<String> flows = List.of("voyages.report");

        assertTrue(store.features().isEmpty());
        for (Executable call : List.<Executable>of(
                () -> store.create(schedule("owner-1", new byte[0]), 5),
                () -> store.get("sch-1"),
                () -> store.delete("sch-1"),
                () -> store.listOwned("owner-1", flows),
                () -> store.list(flows, 10),
                () -> store.due(flows, NEXT, 10),
                () -> store.earliest(flows),
                () -> store.advance("sch-1", NEXT, EXPIRES, NEXT, "started"),
                () -> store.counts(flows),
                () -> store.purgeExpired(EXPIRES, flows))) {
            assertEquals("no schedules here",
                    assertThrows(UnsupportedOperationException.class, call).getMessage());
        }
    }
}
