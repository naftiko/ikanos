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
package io.ikanos.engine.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.NodePath;
import io.ikanos.durable.store.BlobRef;
import io.ikanos.durable.store.ConcurrentAppendException;
import io.ikanos.durable.store.ExecutionRecord;
import io.ikanos.durable.store.ExecutionStatus;
import io.ikanos.durable.store.JournalEntry;
import io.ikanos.durable.store.Stores;
import io.ikanos.durable.store.memory.MemoryStoreProvider;

/** Unit tests of {@link RetentionSweeper} (#1189) on the memory store. */
class RetentionSweeperTest {

    private static final Instant START = Instant.parse("2026-12-22T10:00:00Z");
    private static final ExecutionId ROOT = new ExecutionId("task-1");
    private static final ExecutionId NESTED = new ExecutionId("task-1/steps");
    private static final NodePath PATH = new NodePath("steps/confirm");

    /** A clock the test moves. */
    private static final class MovableClock extends Clock {
        private volatile Instant now = START;

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private final MovableClock clock = new MovableClock();
    private final Stores stores = MemoryStoreProvider.openStores(clock);

    @AfterEach
    void closeStores() {
        stores.close();
    }

    private void create(ExecutionId id) throws ConcurrentAppendException {
        stores.index().create(new ExecutionRecord(id, "sha256:tree", "mcp:ops/launch",
                ExecutionStatus.RUNNING, START, null, Map.of("taskId", id.value())));
        stores.journal().append(id, 0, 0, List.of(new JournalEntry(1,
                JournalEntry.Kind.ACTION_SUCCEEDED, PATH, new byte[] {1})));
        stores.inbox().deliver(id, PATH, new byte[] {2});
    }

    private RetentionSweeper sweeper(Duration retention) {
        return new RetentionSweeper(stores, retention, "pod-a");
    }

    @Test
    void sweepShouldKeepAnExecutionForAMinuteWhenTheRetentionIsShorter()
            throws ConcurrentAppendException {
        create(ROOT);
        stores.index().updateStatus(ROOT, ExecutionStatus.CANCELLED);
        clock.advance(Duration.ofSeconds(30));

        assertEquals(0, sweeper(Duration.ofSeconds(1)).sweep().executions());
        assertTrue(stores.index().find(ROOT).isPresent());

        clock.advance(Duration.ofSeconds(31));
        assertEquals(1, sweeper(Duration.ofSeconds(1)).sweep().executions());
    }

    @Test
    void sweepShouldDeleteAnExecutionThatEndedBeforeTheRetentionWithWhatItKept()
            throws ConcurrentAppendException {
        create(ROOT);
        create(NESTED);
        BlobRef blob = stores.blobs().put(ROOT, new byte[] {3});
        stores.index().updateStatus(ROOT, ExecutionStatus.COMPLETED);
        clock.advance(Duration.ofHours(2));

        RetentionSweeper.Sweep sweep = sweeper(Duration.ofHours(1)).sweep();

        assertEquals(new RetentionSweeper.Sweep(true, 1, 0), sweep);
        assertTrue(stores.index().find(ROOT).isEmpty());
        assertTrue(stores.index().find(NESTED).isEmpty());
        assertTrue(stores.journal().read(ROOT).isEmpty());
        assertTrue(stores.journal().read(NESTED).isEmpty());
        assertTrue(stores.inbox().pending(ROOT).isEmpty());
        assertTrue(stores.inbox().pending(NESTED).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> stores.blobs().get(blob));
    }

    @Test
    void sweepShouldKeepExecutionsRunningOrWithinTheirRetention()
            throws ConcurrentAppendException {
        create(ROOT);
        ExecutionId recent = new ExecutionId("task-2");
        create(recent);
        clock.advance(Duration.ofHours(2));
        stores.index().updateStatus(recent, ExecutionStatus.FAILED);

        RetentionSweeper.Sweep sweep = sweeper(Duration.ofHours(1)).sweep();

        assertEquals(0, sweep.executions());
        assertTrue(stores.index().find(ROOT).isPresent());
        assertFalse(stores.journal().read(ROOT).isEmpty());
        assertTrue(stores.index().find(recent).isPresent());
    }

    @Test
    void sweepShouldKeepEveryExecutionWithoutARetention() throws ConcurrentAppendException {
        create(ROOT);
        stores.index().updateStatus(ROOT, ExecutionStatus.CANCELLED);
        clock.advance(Duration.ofDays(365));

        assertEquals(0, sweeper(null).sweep().executions());
        assertTrue(stores.index().find(ROOT).isPresent());
    }

    @Test
    void sweepShouldDeleteExpiredClientEntries() {
        stores.clients().put("crm", "token", new byte[] {1}, Duration.ofMinutes(5));
        stores.clients().put("crm", "refresh-token", new byte[] {2}, null);
        clock.advance(Duration.ofMinutes(5));

        assertEquals(1, sweeper(null).sweep().clientEntries());
        assertTrue(stores.clients().get("crm", "refresh-token").isPresent());
    }

    @Test
    void sweepShouldBeSkippedWhileAnotherReplicaSweeps() throws ConcurrentAppendException {
        create(ROOT);
        stores.index().updateStatus(ROOT, ExecutionStatus.COMPLETED);
        clock.advance(Duration.ofHours(2));
        stores.clients().lease(RetentionSweeper.LEASE_NAMESPACE, RetentionSweeper.LEASE_NAME,
                "pod-b", RetentionSweeper.LEASE_FOR).orElseThrow();

        RetentionSweeper.Sweep sweep = sweeper(Duration.ofHours(1)).sweep();

        assertFalse(sweep.ran());
        assertTrue(stores.index().find(ROOT).isPresent());
    }

    @Test
    void sweepShouldReleaseItsLeaseForTheNextReplica() {
        sweeper(Duration.ofHours(1)).sweep();

        assertTrue(new RetentionSweeper(stores, Duration.ofHours(1), "pod-b").sweep().ran());
    }

    @Test
    void intervalShouldBeATenthOfTheRetentionBetweenOneSecondAndOneMinute() {
        assertEquals(Duration.ofSeconds(1), RetentionSweeper.interval(Duration.ofSeconds(3)));
        assertEquals(Duration.ofSeconds(30), RetentionSweeper.interval(Duration.ofMinutes(5)));
        assertEquals(Duration.ofMinutes(1), RetentionSweeper.interval(Duration.ofDays(7)));
        assertEquals(Duration.ofMinutes(1), RetentionSweeper.interval(null));
    }
}
