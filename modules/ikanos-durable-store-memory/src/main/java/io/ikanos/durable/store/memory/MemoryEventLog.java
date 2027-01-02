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
package io.ikanos.durable.store.memory;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

import io.ikanos.durable.store.EventLog;
import io.ikanos.durable.store.EventRecord;
import io.ikanos.durable.store.LoggedEvent;
import io.ikanos.durable.store.StoreFeature;

/**
 * Event log in process memory, the buffer of the {@code none} and {@code memory} modes: lost when
 * the process stops. Appends and reads hold one lock, so sequence order is append order.
 */
final class MemoryEventLog implements EventLog {

    private final Clock clock;
    private final List<LoggedEvent> events = new ArrayList<>();
    /** The highest sequence a prune dropped, per name. */
    private final Map<String, Long> prunedThrough = new HashMap<>();
    private long head;

    MemoryEventLog(Clock clock) {
        this.clock = clock;
    }

    @Override
    public Set<StoreFeature> features() {
        return EnumSet.of(StoreFeature.TRANSACTIONAL);
    }

    @Override
    public synchronized List<Long> append(List<EventRecord> records) {
        List<Long> sequences = new ArrayList<>(records.size());
        Instant now = clock.instant();
        for (EventRecord record : List.copyOf(records)) {
            Objects.requireNonNull(record, "event");
            events.add(new LoggedEvent(++head, now, record));
            sequences.add(head);
        }
        return List.copyOf(sequences);
    }

    @Override
    public synchronized Page read(Set<String> names, long cursor, int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("A read returns at least one event: " + limit);
        }
        List<LoggedEvent> page = new ArrayList<>();
        boolean more = false;
        for (LoggedEvent event : events) {
            if (event.sequence() <= cursor || !(names.isEmpty()
                    || names.contains(event.event().name()))) {
                continue;
            }
            if (page.size() == limit) {
                more = true;
                break;
            }
            page.add(event);
        }
        long next = more ? page.get(page.size() - 1).sequence() : Math.max(cursor, head);
        return new Page(page, next, more, truncated(names, cursor));
    }

    private boolean truncated(Set<String> names, long cursor) {
        for (Map.Entry<String, Long> pruned : prunedThrough.entrySet()) {
            if ((names.isEmpty() || names.contains(pruned.getKey()))
                    && pruned.getValue() > cursor) {
                return true;
            }
        }
        return false;
    }

    @Override
    public synchronized long head() {
        return head;
    }

    @Override
    public synchronized long prune(Instant now, Function<String, Retention> retention) {
        Map<String, Integer> counts = new HashMap<>();
        for (LoggedEvent event : events) {
            counts.merge(event.event().name(), 1, Integer::sum);
        }
        long dropped = 0;
        // Oldest first: the count cap drops from the front of each name's events
        for (Iterator<LoggedEvent> it = events.iterator(); it.hasNext();) {
            LoggedEvent event = it.next();
            String name = event.event().name();
            Retention kept = retention.apply(name);
            if (kept == null) {
                continue;
            }
            Instant ageCutoff = kept.ageCutoff(now);
            boolean old = ageCutoff != null && event.recordedAt().isBefore(ageCutoff);
            boolean over = kept.maxEvents() > 0 && counts.get(name) > kept.maxEvents()
                    && event.recordedAt().isBefore(kept.countCutoff(now));
            if (old || over) {
                it.remove();
                counts.merge(name, -1, Integer::sum);
                prunedThrough.merge(name, event.sequence(), Math::max);
                dropped++;
            }
        }
        return dropped;
    }
}
