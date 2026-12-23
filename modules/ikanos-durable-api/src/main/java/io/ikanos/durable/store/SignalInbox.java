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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.NodePath;

/** Signals and updates, each delivered exactly once to its execution. */
public interface SignalInbox {

    /**
     * Delivers an update addressed to {@code path}. Returns {@code false}, and changes nothing,
     * when an update for that path was already delivered.
     */
    boolean deliver(ExecutionId executionId, NodePath path, byte[] payload);

    /** Updates delivered but not yet acknowledged, by path. */
    Map<NodePath, byte[]> pending(ExecutionId executionId);

    /** Marks the update for {@code path} as journaled by the execution. */
    void acknowledge(ExecutionId executionId, NodePath path);

    /**
     * The updates of one execution, counted, as an operator lists them.
     *
     * @param pending the updates not yet acknowledged
     * @param acknowledged the updates acknowledged and still kept, which refuse a second delivery
     *        to their path
     * @param oldestPending when the oldest pending update was delivered, in store time, or
     *        {@code null} when none is pending
     * @param lastDelivered when the latest update was delivered, in store time
     */
    record Summary(ExecutionId executionId, long pending, long acknowledged,
            Instant oldestPending, Instant lastDelivered) {

        public Summary {
            Objects.requireNonNull(executionId, "executionId");
            Objects.requireNonNull(lastDelivered, "lastDelivered");
        }
    }

    /**
     * Up to {@code limit} executions whose ID starts with {@code prefix} and that hold an update,
     * with their counts, ordered by ID, after {@code after} (exclusive) to read them a page at a
     * time. The default lists none: a store that cannot list its inbox keeps every update.
     *
     * @param after the last ID of the previous page, or {@code null} for the first page
     */
    default List<Summary> summaries(String prefix, String after, int limit) {
        return List.of();
    }

    /**
     * Removes the acknowledged updates of the executions whose ID starts with {@code prefix},
     * delivered strictly before {@code before} in store time: a path removed this way can be
     * delivered again. The default removes none.
     *
     * @return how many were removed
     */
    default long purgeAcknowledged(String prefix, Instant before) {
        return 0;
    }

    /**
     * Removes every update of an execution, pending or acknowledged. The default removes none.
     *
     * @return how many were removed
     */
    default long clear(ExecutionId executionId) {
        return 0;
    }
}
