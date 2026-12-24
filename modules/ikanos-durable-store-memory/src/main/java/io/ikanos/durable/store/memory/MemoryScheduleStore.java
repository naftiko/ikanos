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

import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import io.ikanos.durable.store.ScheduleStore;
import io.ikanos.durable.store.StoreFeature;
import io.ikanos.durable.store.StoredSchedule;

/** The schedules callers created, in process memory. */
final class MemoryScheduleStore implements ScheduleStore {

    private static final Comparator<StoredSchedule> OLDEST_FIRST =
            Comparator.comparing(StoredSchedule::createdAt).thenComparing(StoredSchedule::id);

    private final Map<String, StoredSchedule> schedules = new LinkedHashMap<>();

    @Override
    public Set<StoreFeature> features() {
        return EnumSet.of(StoreFeature.CONDITIONAL_WRITES);
    }

    @Override
    public synchronized boolean create(StoredSchedule schedule, int maxPerOwner) {
        long held = schedules.values().stream().filter(s -> s.owner().equals(schedule.owner())
                && s.flow().equals(schedule.flow())).count();
        if (held >= maxPerOwner || schedules.containsKey(schedule.id())) {
            return false;
        }
        schedules.put(schedule.id(), schedule);
        return true;
    }

    @Override
    public synchronized Optional<StoredSchedule> get(String id) {
        return Optional.ofNullable(schedules.get(id));
    }

    @Override
    public synchronized boolean delete(String id) {
        return schedules.remove(id) != null;
    }

    @Override
    public synchronized List<StoredSchedule> listOwned(String owner, Collection<String> flows) {
        return schedules.values().stream().filter(s -> s.owner().equals(owner)
                && flows.contains(s.flow())).sorted(OLDEST_FIRST).toList();
    }

    @Override
    public synchronized List<StoredSchedule> list(Collection<String> flows, int limit) {
        return schedules.values().stream().filter(s -> flows.contains(s.flow()))
                .sorted(OLDEST_FIRST).limit(Math.max(0, limit)).toList();
    }

    @Override
    public synchronized List<StoredSchedule> due(Collection<String> flows, Instant upTo,
            int limit) {
        return schedules.values().stream().filter(s -> flows.contains(s.flow())
                && !s.nextAt().isAfter(upTo))
                .sorted(Comparator.comparing(StoredSchedule::nextAt)
                        .thenComparing(StoredSchedule::id))
                .limit(Math.max(0, limit)).toList();
    }

    @Override
    public synchronized Optional<Instant> earliest(Collection<String> flows) {
        return schedules.values().stream().filter(s -> flows.contains(s.flow()))
                .map(StoredSchedule::nextAt).min(Comparator.naturalOrder());
    }

    @Override
    public synchronized boolean advance(String id, Instant expectedNextAt, Instant nextAt,
            Instant lastAt, String lastStatus) {
        StoredSchedule schedule = schedules.get(id);
        if (schedule == null || !schedule.nextAt().equals(expectedNextAt)) {
            return false;
        }
        schedules.put(id, schedule.advancedTo(nextAt, lastAt, lastStatus));
        return true;
    }

    @Override
    public synchronized Map<String, Long> counts(Collection<String> flows) {
        return schedules.values().stream().filter(s -> flows.contains(s.flow()))
                .collect(Collectors.groupingBy(StoredSchedule::flow, LinkedHashMap::new,
                        Collectors.counting()));
    }

    @Override
    public synchronized long purgeExpired(Instant before, Collection<String> exceptFlows) {
        int size = schedules.size();
        schedules.values().removeIf(s -> s.expiresAt().isBefore(before)
                && !exceptFlows.contains(s.flow()));
        return (long) size - schedules.size();
    }
}
