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

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * The append-only log of the events a capability publishes, read by {@code events/poll} and
 * {@code events/stream} from a client's cursor.
 *
 * <p><b>Cursor.</b> Each event gets the next store sequence, from 1, and that sequence is the
 * cursor. A reader asks for the events after a cursor and resumes after the cursor of the page it
 * got.</p>
 *
 * <p><b>Gap-safe reads.</b> Sequence order is commit order: an event is never committed with a
 * sequence lower than one a reader can already see, so a reader that advances its cursor never
 * skips an event that commits later. A shared store takes the sequences from one counter, locked
 * at the end of the appending transaction and held until it commits, so only appending
 * transactions wait for each other.</p>
 *
 * <p><b>Outbox.</b> An event that a journaled step publishes is appended with the step's journal
 * entries, in the same transaction, through
 * {@link JournalStore#append(io.ikanos.durable.ExecutionId, long, long, List, List)}: it becomes
 * visible exactly when the step commits. {@link #append(List)} is for events no journal entry
 * goes with.</p>
 *
 * <p><b>Retention.</b> {@link #prune} drops events by age and by count, per name. A reader whose
 * cursor is below an event a prune dropped gets {@link Page#truncated()}.</p>
 */
public interface EventLog {

    /** The features this log supports. */
    Set<StoreFeature> features();

    /**
     * Appends {@code events} in one transaction, in order.
     *
     * @return their sequences, in the same order
     */
    List<Long> append(List<EventRecord> events);

    /**
     * Reads the events after {@code cursor}, in sequence order.
     *
     * @param names the names to read; empty for every name
     * @param cursor the cursor to read after: 0 for the start of the log
     * @param limit the most events to return, at least 1
     * @return the page, whose cursor the next read passes
     */
    Page read(Set<String> names, long cursor, int limit);

    /** The sequence of the last event committed, 0 when none was: a cursor that reads nothing. */
    long head();

    /**
     * Drops the events that retention no longer keeps.
     *
     * @param now the time ages are measured to, on the store's clock; a store that records events
     *        at its database's time measures them to that time instead
     * @param retention the retention of each name; {@code null} keeps a name's events
     * @return how many events were dropped
     */
    long prune(Instant now, Function<String, Retention> retention);

    /**
     * A page of events.
     *
     * @param events the events read, in sequence order
     * @param cursor the cursor to resume after: the last event read, or, when nothing more is
     *        committed, the head of the log as it was when read, so events of other names are
     *        not read again
     * @param hasMore whether more events are committed after {@code cursor}
     * @param truncated whether retention dropped events of the names read after the cursor
     *        passed, so the reader missed them
     */
    record Page(List<LoggedEvent> events, long cursor, boolean hasMore, boolean truncated) {

        public Page {
            events = List.copyOf(events);
        }
    }

    /**
     * How long the events of a name are kept.
     *
     * @param window events recorded longer ago are dropped; {@code null} keeps them for any time
     * @param maxEvents the most events kept; the oldest above it are dropped; 0 keeps any number
     * @param floor no event recorded more recently is dropped, whatever the count (the
     *        {@code maxAgeMs} floor of the design: a reader that polls within it misses nothing).
     *        A window shorter than the floor is read as the floor
     */
    record Retention(Duration window, long maxEvents, Duration floor) {

        public Retention {
            Objects.requireNonNull(floor, "floor");
            if (maxEvents < 0 || floor.isNegative() || (window != null && window.isNegative())) {
                throw new IllegalArgumentException("A retention is never negative");
            }
        }

        /** The time before which an event may be dropped for its age, or {@code null}. */
        public Instant ageCutoff(Instant now) {
            return window == null ? null : now.minus(window.compareTo(floor) < 0 ? floor : window);
        }

        /** The time before which an event may be dropped for the count. */
        public Instant countCutoff(Instant now) {
            return now.minus(floor);
        }
    }

    /**
     * A log for stores that keep no events: every call fails, saying why. Store sets opened
     * without an event log carry it.
     */
    static EventLog unsupported(String reason) {
        return new EventLog() {
            @Override
            public Set<StoreFeature> features() {
                return Set.of();
            }

            @Override
            public List<Long> append(List<EventRecord> events) {
                throw new UnsupportedOperationException(reason);
            }

            @Override
            public Page read(Set<String> names, long cursor, int limit) {
                throw new UnsupportedOperationException(reason);
            }

            @Override
            public long head() {
                throw new UnsupportedOperationException(reason);
            }

            @Override
            public long prune(Instant now, Function<String, Retention> retention) {
                throw new UnsupportedOperationException(reason);
            }
        };
    }
}
