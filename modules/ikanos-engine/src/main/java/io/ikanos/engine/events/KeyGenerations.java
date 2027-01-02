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
package io.ikanos.engine.events;

import java.time.Clock;
import java.time.Instant;

import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.NodePath;
import io.ikanos.durable.store.SignalInbox;

/**
 * The latest generation each key started, so that a start finds it without looking at the ones
 * before, and so that the count goes on once retention removed them.
 *
 * <p>Each is an entry of the store's {@link SignalInbox} under {@code again:<base ID>}, whose
 * path is the number: delivered once the generation is recorded, the lower ones acknowledged
 * after it. The latest is the greatest pending number, whatever order replicas write theirs in.
 * It is a lower bound, never ahead of what started: a process that stops between recording an
 * execution and its number leaves it one behind, and the next start looks at the one after it,
 * then records it before it starts another. A key that started one generation only has no
 * entry.</p>
 */
final class KeyGenerations {

    /**
     * What the inbox entries of a key's generations start with, before its base ID. It sorts
     * before {@link StatefulTriggers#BUFFER_PREFIX}: the gauges list the buffers every minute
     * from that prefix on, and the entries kept here never lie in their way.
     */
    static final String PREFIX = "again:";

    /**
     * Every how many generations a key removes its replaced numbers itself, so that one that
     * comes back often between two purges does not gather more, which each start would read.
     */
    static final int OWN_PURGE = 1_000;

    private final SignalInbox inbox;
    private final Clock clock;

    KeyGenerations(SignalInbox inbox, Clock clock) {
        this.inbox = inbox;
        this.clock = clock;
    }

    /** The latest generation recorded for a key, or 0 when none is. */
    long latest(String base) {
        return inbox.pending(entries(base)).keySet().stream().mapToLong(KeyGenerations::number)
                .max().orElse(0);
    }

    /** Records that {@code generation} of a key started, which must be in the store already. */
    void record(String base, long generation) {
        ExecutionId entries = entries(base);
        inbox.deliver(entries, NodePath.of(Long.toString(generation)), new byte[0]);
        for (NodePath path : inbox.pending(entries).keySet()) {
            if (number(path) < generation) {
                inbox.acknowledge(entries, path);
            }
        }
        if (generation % OWN_PURGE == 0) {
            inbox.purgeAcknowledged(entries.value(), clock.instant());
        }
    }

    /**
     * Removes the numbers a later one replaced, recorded before {@code before}; the latest of
     * each key stays.
     *
     * @return how many were removed
     */
    long purge(Instant before) {
        return inbox.purgeAcknowledged(PREFIX, before);
    }

    private static ExecutionId entries(String base) {
        return new ExecutionId(PREFIX + base);
    }

    private static long number(NodePath path) {
        return Long.parseLong(path.value());
    }
}
