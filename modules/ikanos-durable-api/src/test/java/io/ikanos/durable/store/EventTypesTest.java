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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import io.ikanos.durable.ExecutionId;

/** The value types of the event log, and the defaults that keep stores without one working. */
class EventTypesTest {

    private static final Instant NOW = Instant.parse("2026-12-20T10:00:00Z");

    @Test
    void eventRecordShouldCopyItsData() {
        byte[] data = {1, 2};
        EventRecord event = new EventRecord("e1", "a", NOW, data);
        data[0] = 9;
        event.data()[1] = 9;

        assertArrayEquals(new byte[] {1, 2}, event.data());
    }

    @Test
    void eventRecordShouldReadNoDataAsEmpty() {
        assertEquals(0, new EventRecord("e1", "a", NOW, null).data().length);
    }

    @Test
    void eventRecordsShouldBeEqualByValue() {
        EventRecord event = new EventRecord("e1", "a", NOW, new byte[] {1});

        assertEquals(event, new EventRecord("e1", "a", NOW, new byte[] {1}));
        assertEquals(event.hashCode(), new EventRecord("e1", "a", NOW, new byte[] {1}).hashCode());
        assertNotEquals(event, new EventRecord("e1", "a", NOW, new byte[] {2}));
        assertNotEquals(event, new EventRecord("e2", "a", NOW, new byte[] {1}));
        assertNotEquals(event, new EventRecord("e1", "b", NOW, new byte[] {1}));
        assertNotEquals(event, new EventRecord("e1", "a", NOW.plusSeconds(1), new byte[] {1}));
        assertTrue(event.toString().contains("1 bytes"));
    }

    @Test
    void eventRecordShouldRefuseABlankIdOrName() {
        assertThrows(IllegalArgumentException.class, () -> new EventRecord(" ", "a", NOW, null));
        assertThrows(IllegalArgumentException.class, () -> new EventRecord("e1", "", NOW, null));
    }

    @Test
    void eventRecordShouldRefuseAnIdLongerThanTheStoresKeep() {
        String longId = "e".repeat(EventRecord.MAX_KEY_LENGTH + 1);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new EventRecord(longId, "a", NOW, null));

        assertTrue(error.getMessage().startsWith("The ID of event 'a' is longer than"),
                error.getMessage());
    }

    @Test
    void eventRecordShouldNameTheNameWhenTheNameIsTooLong() {
        String longName = "n".repeat(EventRecord.MAX_KEY_LENGTH + 1);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new EventRecord("e1", longName, NOW, null));

        assertTrue(error.getMessage().startsWith("An event name is longer than"),
                error.getMessage());
        assertTrue(error.getMessage().endsWith("n".repeat(64) + "..."), error.getMessage());
    }

    @Test
    void loggedEventShouldRefuseASequenceBelowOne() {
        EventRecord event = new EventRecord("e1", "a", NOW, null);

        assertThrows(IllegalArgumentException.class, () -> new LoggedEvent(0, NOW, event));
    }

    @Test
    void pageShouldKeepACopyOfItsEvents() {
        List<LoggedEvent> events = new ArrayList<>();
        events.add(new LoggedEvent(1, NOW, new EventRecord("e1", "a", NOW, null)));
        EventLog.Page page = new EventLog.Page(events, 1, false, false);
        events.clear();

        assertEquals(1, page.events().size());
    }

    @Test
    void storesOpenedWithoutAnEventLogShouldRefuseEvents() {
        Stores stores = new Stores(new NoEventsJournal(), unused(ExecutionIndex.class),
                unused(WorkQueue.class), unused(SignalInbox.class), unused(BlobStore.class));

        assertTrue(stores.events().features().isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> stores.events().head());
        assertThrows(UnsupportedOperationException.class,
                () -> stores.events().prune(NOW, name -> null));
    }

    @Test
    void journalShouldRefuseEventsItCannotAppendWithItsEntries() {
        NoEventsJournal journal = new NoEventsJournal();
        ExecutionId id = new ExecutionId("exec-1");

        assertThrows(UnsupportedOperationException.class, () -> journal.append(id, 0, 0,
                List.of(), List.of(new EventRecord("e1", "a", NOW, null))));
    }

    @Test
    void journalShouldAppendWithoutEventsThroughTheDefault() throws ConcurrentAppendException {
        NoEventsJournal journal = new NoEventsJournal();

        journal.append(new ExecutionId("exec-1"), 0, 0, List.of(), null);

        assertEquals(1, journal.appends);
    }

    /** A store the test never calls. */
    private static <T> T unused(Class<T> type) {
        return type.cast(java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),
                new Class<?>[] {type}, (proxy, method, args) -> {
                    throw new UnsupportedOperationException(method.getName());
                }));
    }

    /** A journal that keeps no event log: only the four-argument append. */
    private static final class NoEventsJournal implements JournalStore {
        int appends;

        @Override
        public Set<StoreFeature> features() {
            return Set.of();
        }

        @Override
        public void append(ExecutionId executionId, long expectedSequence, long fencingToken,
                List<JournalEntry> entries) {
            appends++;
        }

        @Override
        public List<JournalEntry> read(ExecutionId executionId) {
            return List.of();
        }

        @Override
        public void truncate(ExecutionId executionId) {
        }
    }
}
