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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.NodePath;
import io.ikanos.durable.store.SignalInbox;

/**
 * Signal inbox in process memory: one update per path, kept once acknowledged so a second
 * delivery is still refused, until purged.
 */
final class MemorySignalInbox implements SignalInbox {

    /** One delivered update: when, whether acknowledged, and its payload while pending. */
    private static final class Delivered {
        final Instant at;
        byte[] payload;
        boolean acknowledged;

        Delivered(Instant at, byte[] payload) {
            this.at = at;
            this.payload = payload;
        }
    }

    private final Clock clock;
    private final Map<ExecutionId, Map<NodePath, Delivered>> updates = new HashMap<>();

    MemorySignalInbox(Clock clock) {
        this.clock = clock;
    }

    @Override
    public synchronized boolean deliver(ExecutionId executionId, NodePath path, byte[] payload) {
        Map<NodePath, Delivered> paths = updates.computeIfAbsent(executionId,
                id -> new LinkedHashMap<>());
        if (paths.containsKey(path)) {
            return false;
        }
        paths.put(path, new Delivered(clock.instant(), payload.clone()));
        return true;
    }

    @Override
    public synchronized Map<NodePath, byte[]> pending(ExecutionId executionId) {
        Map<NodePath, byte[]> copy = new LinkedHashMap<>();
        updates.getOrDefault(executionId, Map.of()).forEach((path, update) -> {
            if (!update.acknowledged) {
                copy.put(path, update.payload.clone());
            }
        });
        return copy;
    }

    @Override
    public synchronized void acknowledge(ExecutionId executionId, NodePath path) {
        Delivered update = updates.getOrDefault(executionId, Map.of()).get(path);
        if (update != null) {
            update.acknowledged = true;
            update.payload = null;
        }
    }

    @Override
    public synchronized List<Summary> summaries(String prefix, String after, int limit) {
        TreeMap<String, Map<NodePath, Delivered>> sorted = new TreeMap<>();
        updates.forEach((id, paths) -> {
            if (id.value().startsWith(prefix) && !paths.isEmpty()
                    && (after == null || id.value().compareTo(after) > 0)) {
                sorted.put(id.value(), paths);
            }
        });
        List<Summary> summaries = new ArrayList<>();
        for (Map.Entry<String, Map<NodePath, Delivered>> entry : sorted.entrySet()) {
            if (summaries.size() >= limit) {
                break;
            }
            long pending = 0;
            long acknowledged = 0;
            Instant oldestPending = null;
            Instant last = null;
            for (Delivered update : entry.getValue().values()) {
                if (update.acknowledged) {
                    acknowledged++;
                } else {
                    pending++;
                    if (oldestPending == null || update.at.isBefore(oldestPending)) {
                        oldestPending = update.at;
                    }
                }
                if (last == null || update.at.isAfter(last)) {
                    last = update.at;
                }
            }
            summaries.add(new Summary(new ExecutionId(entry.getKey()), pending, acknowledged,
                    oldestPending, last));
        }
        return summaries;
    }

    @Override
    public synchronized long purgeAcknowledged(String prefix, Instant before) {
        long removed = 0;
        for (Map.Entry<ExecutionId, Map<NodePath, Delivered>> entry : updates.entrySet()) {
            if (entry.getKey().value().startsWith(prefix)) {
                int size = entry.getValue().size();
                entry.getValue().values()
                        .removeIf(update -> update.acknowledged && update.at.isBefore(before));
                removed += size - entry.getValue().size();
            }
        }
        updates.values().removeIf(Map::isEmpty);
        return removed;
    }

    @Override
    public synchronized long clear(ExecutionId executionId) {
        Map<NodePath, Delivered> removed = updates.remove(executionId);
        return removed == null ? 0 : removed.size();
    }
}
