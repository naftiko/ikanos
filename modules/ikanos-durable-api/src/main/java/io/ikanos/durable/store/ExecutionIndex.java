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
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import io.ikanos.durable.ExecutionId;

/** Index of executions: creation, status and listing. */
public interface ExecutionIndex {

    /** The order the index lists executions in: by creation time, then ID. */
    Comparator<ExecutionRecord> OLDEST_FIRST = Comparator.comparing(ExecutionRecord::createdAt)
            .thenComparing(record -> record.executionId().value());

    /**
     * Creates an execution. Returns {@code false}, and changes nothing, when one with the same ID
     * exists: a second start with the same ID is harmless.
     */
    boolean create(ExecutionRecord record);

    /** Finds an execution by ID. */
    Optional<ExecutionRecord> find(ExecutionId executionId);

    /**
     * The time of the last status change of an execution, read from the store's own clock when it
     * keeps one, so every replica sharing the store reports the same time. Empty when the store
     * does not keep it (callers fall back to the creation time).
     */
    default Optional<Instant> updatedAt(ExecutionId executionId) {
        return Optional.empty();
    }

    /** Sets the status of an execution. */
    void updateStatus(ExecutionId executionId, ExecutionStatus status);

    /**
     * Sets the status of an execution only if it is still {@code expected}, atomically. Returns
     * {@code false}, and changes nothing, when the status is another one or the execution does not
     * exist: a status read earlier cannot overwrite one written since.
     */
    boolean compareAndSetStatus(ExecutionId executionId, ExecutionStatus expected,
            ExecutionStatus status);

    /** Lists up to {@code limit} executions with {@code status}, oldest first. */
    List<ExecutionRecord> list(ExecutionStatus status, int limit);

    /**
     * Lists up to {@code limit} executions with {@code status} and a label {@code key}, oldest
     * first, filtered before the limit: executions without the label, however many, never take a
     * place.
     *
     * @param value the label's value, or {@code null} for any value
     * @param createdBefore only executions created strictly before it, or {@code null} for all
     */
    List<ExecutionRecord> listLabelled(ExecutionStatus status, String key, String value,
            Instant createdBefore, int limit);

    /**
     * Lists up to {@code limit} executions with {@code status} and a label {@code key}, oldest
     * first, leaving out before the limit those whose lease, in the store sharing this index,
     * has not expired at {@code now}: the executions no replica runs. A store whose executions
     * are never leased lists them all.
     */
    default List<ExecutionRecord> listUnleased(ExecutionStatus status, String key, Instant now,
            int limit) {
        return listLabelled(status, key, null, null, limit);
    }

    /**
     * Like {@link #listUnleased}, keeping only the executions with updates delivered to the
     * store's inbox and not yet acknowledged, filtered before the limit: the waiting executions
     * an update can move on. A store that cannot see its inbox from the index lists them by
     * lease only, and the caller checks the inbox.
     */
    default List<ExecutionRecord> listUnleasedWithUpdates(ExecutionStatus status, String key,
            Instant now, int limit) {
        return listUnleased(status, key, now, limit);
    }

    /**
     * Lists up to {@code limit} of the executions {@code query} asks for that no replica runs, as
     * {@link #listUnleased(ExecutionStatus, String, Instant, int)} does, oldest first, filtered
     * before the limit. The default filters every unleased execution with the status and the
     * label; a store should narrow it in its query.
     */
    default List<ExecutionRecord> listUnleased(UnleasedQuery query, Instant now, int limit) {
        List<ExecutionRecord> unleased = query.withUpdates()
                ? listUnleasedWithUpdates(query.status(), query.key(), now, Integer.MAX_VALUE)
                : listUnleased(query.status(), query.key(), now, Integer.MAX_VALUE);
        return unleased.stream().filter(query::keeps).sorted(OLDEST_FIRST).limit(limit)
                .toList();
    }

    /** Finds the executions labelled {@code key} = {@code value}, oldest first. */
    List<ExecutionRecord> findByLabel(String key, String value);

    /**
     * Removes an execution's entry and its labels, so that what the engine purges leaves no row
     * behind. The caller removes the execution's journal, inbox and blobs first. The default
     * removes nothing: a store that cannot delete keeps every execution.
     *
     * @return whether it was removed
     */
    default boolean delete(ExecutionId executionId) {
        return false;
    }

    /**
     * Whether {@link #delete(ExecutionId)} removes entries. A caller checks it before removing
     * anything else of an execution, so a store that cannot delete never loses a journal while
     * keeping the entry that points to it.
     */
    default boolean deletes() {
        return false;
    }

    /**
     * Lists every execution with {@code status} whose ID starts with {@code prefix}, oldest
     * first: the sub-runs of an execution, named {@code <execution>/<path>}, whatever else the
     * index holds. The default filters the whole status; a store should narrow it in its query.
     */
    default List<ExecutionRecord> listUnder(String prefix, ExecutionStatus status) {
        return list(status, Integer.MAX_VALUE).stream()
                .filter(record -> record.executionId().value().startsWith(prefix)).toList();
    }
}
