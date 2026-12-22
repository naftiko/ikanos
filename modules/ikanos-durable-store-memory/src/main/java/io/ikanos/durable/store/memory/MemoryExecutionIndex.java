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
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.store.ExecutionIndex;
import io.ikanos.durable.store.ExecutionRecord;
import io.ikanos.durable.store.ExecutionStatus;

/** Execution index in process memory. */
final class MemoryExecutionIndex implements ExecutionIndex {

    private final Map<ExecutionId, ExecutionRecord> records = new ConcurrentHashMap<>();

    @Override
    public boolean create(ExecutionRecord record) {
        return records.putIfAbsent(record.executionId(), record) == null;
    }

    @Override
    public Optional<ExecutionRecord> find(ExecutionId executionId) {
        return Optional.ofNullable(records.get(executionId));
    }

    @Override
    public void updateStatus(ExecutionId executionId, ExecutionStatus status) {
        records.computeIfPresent(executionId,
                (id, r) -> new ExecutionRecord(r.executionId(), r.specDigest(), r.entry(), status,
                        r.createdAt(), r.deadline(), r.labels()));
    }

    @Override
    public boolean compareAndSetStatus(ExecutionId executionId, ExecutionStatus expected,
            ExecutionStatus status) {
        boolean[] set = new boolean[1];
        records.computeIfPresent(executionId, (id, r) -> {
            if (r.status() != expected) {
                return r;
            }
            set[0] = true;
            return new ExecutionRecord(r.executionId(), r.specDigest(), r.entry(), status,
                    r.createdAt(), r.deadline(), r.labels());
        });
        return set[0];
    }

    @Override
    public List<ExecutionRecord> list(ExecutionStatus status, int limit) {
        return records.values().stream().filter(r -> r.status() == status)
                .sorted(Comparator.comparing(ExecutionRecord::createdAt)).limit(limit).toList();
    }

    @Override
    public List<ExecutionRecord> listUnder(String prefix, ExecutionStatus status) {
        return records.values().stream().filter(r -> r.status() == status)
                .filter(r -> r.executionId().value().startsWith(prefix))
                .sorted(Comparator.comparing(ExecutionRecord::createdAt)).toList();
    }

    @Override
    public List<ExecutionRecord> listLabelled(ExecutionStatus status, String key, String value,
            Instant createdBefore, int limit) {
        return records.values().stream().filter(r -> r.status() == status)
                .filter(r -> value == null ? r.labels().containsKey(key)
                        : value.equals(r.labels().get(key)))
                .filter(r -> createdBefore == null || r.createdAt().isBefore(createdBefore))
                .sorted(Comparator.comparing(ExecutionRecord::createdAt)).limit(limit).toList();
    }

    @Override
    public List<ExecutionRecord> findByLabel(String key, String value) {
        return records.values().stream().filter(r -> value.equals(r.labels().get(key)))
                .sorted(Comparator.comparing(ExecutionRecord::createdAt)).toList();
    }

    @Override
    public boolean deletes() {
        return true;
    }

    @Override
    public boolean delete(ExecutionId executionId) {
        return records.remove(executionId) != null;
    }
}
