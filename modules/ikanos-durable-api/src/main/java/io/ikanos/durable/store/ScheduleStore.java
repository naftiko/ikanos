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

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The schedules callers created at run time, read by their next scheduled time.
 *
 * <p>A schedule is created under a limit per owner and flow, checked and counted in one step, so
 * that callers racing each other never hold more than the limit together. The reader of a
 * capability takes the schedules that are due ({@link #due}), starts each one's flow, and moves
 * it to its next time with {@link #advance}, which only succeeds while the schedule is still at
 * the time the reader saw: a reader that lost its turn changes nothing.</p>
 */
public interface ScheduleStore {

    /** The features this store supports. */
    Set<StoreFeature> features();

    /**
     * Creates a schedule, unless its owner already holds {@code maxPerOwner} schedules of its
     * flow, or one exists with its identifier.
     *
     * @return whether it was created
     */
    boolean create(StoredSchedule schedule, int maxPerOwner);

    /** The schedule {@code id}. */
    Optional<StoredSchedule> get(String id);

    /**
     * Removes a schedule.
     *
     * @return whether it was there
     */
    boolean delete(String id);

    /** The schedules of {@code owner} on the flows {@code flows}, oldest first. */
    List<StoredSchedule> listOwned(String owner, Collection<String> flows);

    /** The schedules of the flows {@code flows}, oldest first, {@code limit} at most. */
    List<StoredSchedule> list(Collection<String> flows, int limit);

    /**
     * The schedules of the flows {@code flows} whose next time is not after {@code upTo}, the
     * earliest first, {@code limit} at most.
     */
    List<StoredSchedule> due(Collection<String> flows, Instant upTo, int limit);

    /** The earliest next time among the schedules of the flows {@code flows}. */
    Optional<Instant> earliest(Collection<String> flows);

    /**
     * Moves a schedule to its next time and records the time just handled, only if its next time
     * is still {@code expectedNextAt}.
     *
     * @return whether it was moved; {@code false} when it is gone, or another reader moved it
     */
    boolean advance(String id, Instant expectedNextAt, Instant nextAt, Instant lastAt,
            String lastStatus);

    /** How many schedules each of the flows {@code flows} has; a flow without any is absent. */
    Map<String, Long> counts(Collection<String> flows);

    /**
     * Removes the schedules that expired before {@code before}, but those of the flows
     * {@code exceptFlows}.
     *
     * @return how many were removed
     */
    long purgeExpired(Instant before, Collection<String> exceptFlows);

    /** A store for store sets that keep no schedules: every call fails, saying why. */
    static ScheduleStore unsupported(String reason) {
        return new ScheduleStore() {
            @Override
            public Set<StoreFeature> features() {
                return Set.of();
            }

            @Override
            public boolean create(StoredSchedule schedule, int maxPerOwner) {
                throw new UnsupportedOperationException(reason);
            }

            @Override
            public Optional<StoredSchedule> get(String id) {
                throw new UnsupportedOperationException(reason);
            }

            @Override
            public boolean delete(String id) {
                throw new UnsupportedOperationException(reason);
            }

            @Override
            public List<StoredSchedule> listOwned(String owner, Collection<String> flows) {
                throw new UnsupportedOperationException(reason);
            }

            @Override
            public List<StoredSchedule> list(Collection<String> flows, int limit) {
                throw new UnsupportedOperationException(reason);
            }

            @Override
            public List<StoredSchedule> due(Collection<String> flows, Instant upTo, int limit) {
                throw new UnsupportedOperationException(reason);
            }

            @Override
            public Optional<Instant> earliest(Collection<String> flows) {
                throw new UnsupportedOperationException(reason);
            }

            @Override
            public boolean advance(String id, Instant expectedNextAt, Instant nextAt,
                    Instant lastAt, String lastStatus) {
                throw new UnsupportedOperationException(reason);
            }

            @Override
            public Map<String, Long> counts(Collection<String> flows) {
                throw new UnsupportedOperationException(reason);
            }

            @Override
            public long purgeExpired(Instant before, Collection<String> exceptFlows) {
                throw new UnsupportedOperationException(reason);
            }
        };
    }
}
