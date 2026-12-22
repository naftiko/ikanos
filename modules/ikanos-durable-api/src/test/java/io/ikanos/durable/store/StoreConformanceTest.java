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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.NodePath;

/**
 * The conformance suite every store module runs: the contract of the storage interfaces, and
 * each {@link StoreFeature} a store declares. A store module extends this class and opens its
 * stores in {@link #open(Clock)}; a store declaring {@link StoreFeature#DURABLE} also implements
 * {@link #reopen(Stores, Clock)}.
 */
public abstract class StoreConformanceTest {

    protected static final ExecutionId ID = new ExecutionId("exec-1");
    protected static final ExecutionId OTHER = new ExecutionId("exec-2");
    protected static final NodePath PATH = new NodePath("steps/confirm-hazardous");
    protected static final Instant NOW = Instant.parse("2026-11-03T10:00:00Z");

    protected final MutableClock clock = new MutableClock(NOW);
    protected Stores stores;

    /** Opens fresh, empty stores that read store time from {@code clock}. */
    protected abstract Stores open(Clock clock);

    /**
     * Closes {@code stores} and opens the same data again. Only stores that declare
     * {@link StoreFeature#DURABLE} implement it.
     */
    protected Stores reopen(Stores stores, Clock clock) {
        throw new UnsupportedOperationException("This store does not survive a restart");
    }

    @BeforeEach
    void openStores() {
        stores = open(clock);
    }

    @AfterEach
    void closeStores() {
        if (stores != null) {
            stores.close();
        }
    }

    protected static JournalEntry entry(long sequence) {
        return new JournalEntry(sequence, JournalEntry.Kind.ACTION_SUCCEEDED, PATH,
                new byte[] {(byte) sequence});
    }

    protected static ExecutionRecord record(ExecutionId id, Instant createdAt) {
        return new ExecutionRecord(id, "sha256:tree", "mcp:shipyard-ops/clear-for-departure",
                ExecutionStatus.RUNNING, createdAt, createdAt.plusSeconds(1800),
                Map.of("taskId", "task-" + id.value()));
    }

    // Journal

    @Test
    void journalShouldAppendAndReadInOrder() throws ConcurrentAppendException {
        stores.journal().append(ID, 0, 0, List.of(entry(1), entry(2)));
        stores.journal().append(ID, 2, 0, List.of(entry(3)));

        assertEquals(List.of(entry(1), entry(2), entry(3)), stores.journal().read(ID));
    }

    @Test
    void journalShouldReadAnUnknownExecutionAsEmpty() {
        assertTrue(stores.journal().read(ID).isEmpty());
    }

    @Test
    void journalShouldKeepEveryEntryField() throws ConcurrentAppendException {
        JournalEntry decision = new JournalEntry(1, JournalEntry.Kind.DECISION_RECORDED,
                new NodePath("steps/inspection").child("then"), new byte[] {9, 8, 7});
        JournalEntry completed = new JournalEntry(2, JournalEntry.Kind.EXECUTION_COMPLETED, null,
                new byte[0]);
        stores.journal().append(ID, 0, 0, List.of(decision, completed));

        assertEquals(List.of(decision, completed), stores.journal().read(ID));
    }

    @Test
    void journalShouldRejectAnAppendAtAStaleSequence() throws ConcurrentAppendException {
        assumeTrue(stores.journal().features().contains(StoreFeature.CONDITIONAL_WRITES));
        stores.journal().append(ID, 0, 0, List.of(entry(1)));

        assertThrows(ConcurrentAppendException.class,
                () -> stores.journal().append(ID, 0, 0, List.of(entry(1))));
        assertEquals(List.of(entry(1)), stores.journal().read(ID));
    }

    @Test
    void journalShouldRejectAStaleFencingToken() throws ConcurrentAppendException {
        assumeTrue(stores.journal().features().contains(StoreFeature.CONDITIONAL_WRITES));
        stores.journal().append(ID, 0, 5, List.of(entry(1)));

        assertThrows(ConcurrentAppendException.class,
                () -> stores.journal().append(ID, 1, 4, List.of(entry(2))));
        stores.journal().append(ID, 1, 6, List.of(entry(2)));
        assertEquals(2, stores.journal().read(ID).size());
    }

    @Test
    void journalShouldRejectAGapInSequences() {
        assertThrows(IllegalArgumentException.class,
                () -> stores.journal().append(ID, 0, 0, List.of(entry(2))));
    }

    @Test
    void journalShouldAppendABatchWhollyOrNotAtAll() {
        assumeTrue(stores.journal().features().contains(StoreFeature.TRANSACTIONAL));

        assertThrows(IllegalArgumentException.class,
                () -> stores.journal().append(ID, 0, 0, List.of(entry(1), entry(3))));
        assertTrue(stores.journal().read(ID).isEmpty());
    }

    @Test
    void journalShouldTruncateOneExecutionOnly() throws ConcurrentAppendException {
        stores.journal().append(ID, 0, 0, List.of(entry(1)));
        stores.journal().append(OTHER, 0, 0, List.of(entry(1)));

        stores.journal().truncate(ID);

        assertTrue(stores.journal().read(ID).isEmpty());
        assertEquals(List.of(entry(1)), stores.journal().read(OTHER));
    }

    // Execution index

    @Test
    void indexShouldCreateOnceAndTrackStatus() {
        ExecutionRecord record = record(ID, NOW);

        assertTrue(stores.index().create(record));
        assertFalse(stores.index().create(record));
        stores.index().updateStatus(ID, ExecutionStatus.SUSPENDED);

        assertEquals(ExecutionStatus.SUSPENDED, stores.index().find(ID).orElseThrow().status());
        assertEquals(1, stores.index().list(ExecutionStatus.SUSPENDED, 10).size());
        assertTrue(stores.index().list(ExecutionStatus.RUNNING, 10).isEmpty());
    }

    @Test
    void indexShouldSetAStatusOnlyFromTheExpectedOne() {
        stores.index().create(record(ID, NOW));

        assertTrue(stores.index().compareAndSetStatus(ID, ExecutionStatus.RUNNING,
                ExecutionStatus.COMPLETED));
        assertFalse(stores.index().compareAndSetStatus(ID, ExecutionStatus.RUNNING,
                ExecutionStatus.CANCELLED), "A status read before the completion is stale");
        assertEquals(ExecutionStatus.COMPLETED, stores.index().find(ID).orElseThrow().status());
        assertFalse(stores.index().compareAndSetStatus(new ExecutionId("unknown"),
                ExecutionStatus.RUNNING, ExecutionStatus.CANCELLED));
    }

    @Test
    void indexShouldKeepEveryRecordField() {
        ExecutionRecord record = record(ID, NOW);
        stores.index().create(record);

        assertEquals(record, stores.index().find(ID).orElseThrow());
        assertTrue(stores.index().find(OTHER).isEmpty());
    }

    @Test
    void indexShouldKeepARecordWithoutDeadlineEntryOrLabels() {
        ExecutionRecord record = new ExecutionRecord(ID, "sha256:tree", null,
                ExecutionStatus.RUNNING, NOW, null, Map.of());
        stores.index().create(record);

        assertEquals(record, stores.index().find(ID).orElseThrow());
    }

    @Test
    void indexShouldListOldestFirstUpToTheLimit() {
        stores.index().create(record(OTHER, NOW.plusSeconds(10)));
        stores.index().create(record(ID, NOW));
        stores.index().create(record(new ExecutionId("exec-3"), NOW.plusSeconds(20)));

        List<ExecutionRecord> listed = stores.index().list(ExecutionStatus.RUNNING, 2);

        assertEquals(List.of(ID, OTHER),
                listed.stream().map(ExecutionRecord::executionId).toList());
    }

    @Test
    void indexShouldListTheSubRunsUnderAnExecutionWhateverElseItHolds() {
        // Older executions that are not sub-runs of the root, one whose ID only matches if the
        // prefix's '_' were a wildcard.
        stores.index().create(record(new ExecutionId("root-1"), NOW));
        stores.index().create(record(new ExecutionId("rootX1/steps/a"), NOW.plusSeconds(1)));
        stores.index().create(record(new ExecutionId("root_1/steps/a"), NOW.plusSeconds(3)));
        stores.index().create(record(new ExecutionId("root_1/steps/b/steps/c"),
                NOW.plusSeconds(2)));
        stores.index().create(record(new ExecutionId("root_10/steps/a"), NOW.plusSeconds(4)));
        stores.index().updateStatus(new ExecutionId("root_1/steps/a"), ExecutionStatus.SUSPENDED);

        assertEquals(List.of(new ExecutionId("root_1/steps/b/steps/c")),
                stores.index().listUnder("root_1/", ExecutionStatus.RUNNING).stream()
                        .map(ExecutionRecord::executionId).toList());
        assertEquals(List.of(new ExecutionId("root_1/steps/a")),
                stores.index().listUnder("root_1/", ExecutionStatus.SUSPENDED).stream()
                        .map(ExecutionRecord::executionId).toList());
        assertTrue(stores.index().listUnder("root%/", ExecutionStatus.RUNNING).isEmpty(),
                "'%' in a prefix is literal");
    }

    @Test
    void indexShouldListByStatusAndLabelBeforeACutoffUpToTheLimit() {
        ExecutionId a = labelled("a", ExecutionStatus.SUSPENDED, NOW, "mrtr");
        ExecutionId b = labelled("b", ExecutionStatus.SUSPENDED, NOW.plusSeconds(1), "task");
        stores.index().create(new ExecutionRecord(new ExecutionId("c"), "sha256:tree", "e",
                ExecutionStatus.SUSPENDED, NOW.plusSeconds(2), null, Map.of()));
        labelled("d", ExecutionStatus.RUNNING, NOW.plusSeconds(3), "mrtr");
        ExecutionId e = labelled("e", ExecutionStatus.SUSPENDED, NOW.plusSeconds(4), "mrtr");
        ExecutionId f = labelled("f", ExecutionStatus.SUSPENDED, NOW.plusSeconds(10), "mrtr");
        ExecutionId g = labelled("g", ExecutionStatus.SUSPENDED, NOW.plusSeconds(5), "mrtr");
        Instant cutoff = NOW.plusSeconds(10);

        assertEquals(List.of(a, e), ids(stores.index().listLabelled(ExecutionStatus.SUSPENDED,
                "kind", "mrtr", cutoff, 2)), "Filtered before the limit");
        assertEquals(List.of(a, e, g), ids(stores.index().listLabelled(
                ExecutionStatus.SUSPENDED, "kind", "mrtr", cutoff, 10)),
                "Created strictly before the cutoff");
        assertEquals(List.of(a, e, g, f), ids(stores.index().listLabelled(
                ExecutionStatus.SUSPENDED, "kind", "mrtr", null, 10)));
        assertEquals(List.of(a, b, e, g, f), ids(stores.index().listLabelled(
                ExecutionStatus.SUSPENDED, "kind", null, null, 10)), "Any value of the label");
    }

    private ExecutionId labelled(String id, ExecutionStatus status, Instant createdAt,
            String kind) {
        ExecutionId executionId = new ExecutionId(id);
        stores.index().create(new ExecutionRecord(executionId, "sha256:tree", "e", status,
                createdAt, null, Map.of("kind", kind, "owner", "o")));
        return executionId;
    }

    private static List<ExecutionId> ids(List<ExecutionRecord> records) {
        return records.stream().map(ExecutionRecord::executionId).toList();
    }

    @Test
    void indexShouldFindExecutionsByLabel() {
        stores.index().create(record(OTHER, NOW.plusSeconds(10)));
        stores.index().create(record(ID, NOW));

        assertEquals(List.of(ID), stores.index().findByLabel("taskId", "task-exec-1").stream()
                .map(ExecutionRecord::executionId).toList());
        assertTrue(stores.index().findByLabel("taskId", "unknown").isEmpty());
        assertTrue(stores.index().findByLabel("other", "task-exec-1").isEmpty());
    }

    @Test
    void journalShouldKeepTheStartedEntry() throws ConcurrentAppendException {
        JournalEntry started = new JournalEntry(1, JournalEntry.Kind.EXECUTION_STARTED, null,
                new byte[] {'{', '}'});
        stores.journal().append(ID, 0, 0, List.of(started));

        assertEquals(List.of(started), stores.journal().read(ID));
    }

    // Signal inbox

    @Test
    void inboxShouldDeliverEachUpdateOnce() {
        assertTrue(stores.inbox().deliver(ID, PATH, new byte[] {1}));
        assertFalse(stores.inbox().deliver(ID, PATH, new byte[] {2}));
        assertArrayEquals(new byte[] {1}, stores.inbox().pending(ID).get(PATH));

        stores.inbox().acknowledge(ID, PATH);

        assertTrue(stores.inbox().pending(ID).isEmpty());
        assertFalse(stores.inbox().deliver(ID, PATH, new byte[] {3}));
    }

    @Test
    void inboxShouldKeepUpdatesInDeliveryOrderPerExecution() {
        NodePath second = new NodePath("steps/accept-fee");
        stores.inbox().deliver(ID, second, new byte[] {2});
        stores.inbox().deliver(ID, PATH, new byte[] {1});
        stores.inbox().deliver(OTHER, PATH, new byte[] {3});

        assertEquals(List.of(second, PATH), List.copyOf(stores.inbox().pending(ID).keySet()));
        assertEquals(1, stores.inbox().pending(OTHER).size());
    }

    // Work queue

    @Test
    void queueShouldLeaseDueExecutionsWithGrowingFencingTokens() {
        stores.queue().enqueue(ID, NOW);
        stores.queue().enqueue(OTHER, NOW.plusSeconds(60));

        Lease lease = stores.queue().claim("pod-a", Duration.ofSeconds(30)).orElseThrow();

        assertEquals(ID, lease.executionId());
        assertTrue(stores.queue().claim("pod-b", Duration.ofSeconds(30)).isEmpty());
        assertTrue(stores.queue().renew(lease, Duration.ofSeconds(30)));

        stores.queue().release(lease);
        stores.queue().enqueue(ID, NOW);
        Lease next = stores.queue().claim("pod-b", Duration.ofSeconds(30)).orElseThrow();
        assertTrue(next.fencingToken() > lease.fencingToken());
        assertFalse(stores.queue().renew(lease, Duration.ofSeconds(30)));
    }

    @Test
    void acquireShouldLeaseAnExecutionThatIsNotQueued() {
        Lease lease = stores.queue().acquire(ID, "pod-a", Duration.ofSeconds(30)).orElseThrow();

        assertEquals(ID, lease.executionId());
        assertEquals("pod-a", lease.owner());
        assertEquals(NOW.plusSeconds(30), lease.expiresAt());
        assertTrue(stores.queue().renew(lease, Duration.ofSeconds(30)));
    }

    @Test
    void acquireShouldRefuseAnExecutionLeasedByAnyOwner() {
        stores.queue().acquire(ID, "pod-a", Duration.ofSeconds(30)).orElseThrow();

        assertTrue(stores.queue().acquire(ID, "pod-b", Duration.ofSeconds(30)).isEmpty());
        assertTrue(stores.queue().acquire(ID, "pod-a", Duration.ofSeconds(30)).isEmpty());
        assertTrue(stores.queue().acquire(OTHER, "pod-b", Duration.ofSeconds(30)).isPresent());
    }

    @Test
    void acquireShouldTakeOverAnExpiredLeaseWithAGreaterFencingToken() {
        Lease first = stores.queue().acquire(ID, "pod-a", Duration.ofSeconds(30)).orElseThrow();

        clock.advance(Duration.ofSeconds(30));
        Lease second = stores.queue().acquire(ID, "pod-b", Duration.ofSeconds(30)).orElseThrow();

        assertTrue(second.fencingToken() > first.fencingToken());
        assertFalse(stores.queue().renew(first, Duration.ofSeconds(30)));
        stores.queue().release(first);
        assertTrue(stores.queue().renew(second, Duration.ofSeconds(30)),
                "Releasing a lost lease leaves the new one in place");
    }

    @Test
    void acquireShouldLeaseAgainOnceReleased() {
        Lease first = stores.queue().acquire(ID, "pod-a", Duration.ofSeconds(30)).orElseThrow();
        stores.queue().release(first);

        Lease second = stores.queue().acquire(ID, "pod-b", Duration.ofSeconds(30)).orElseThrow();

        assertTrue(second.fencingToken() > first.fencingToken());
    }

    @Test
    void claimShouldSkipAnExecutionLeasedByAcquire() {
        stores.queue().enqueue(ID, NOW);
        stores.queue().acquire(ID, "pod-a", Duration.ofSeconds(30)).orElseThrow();

        assertTrue(stores.queue().claim("pod-b", Duration.ofSeconds(30)).isEmpty());
    }

    @Test
    void queueShouldHandAnExpiredLeaseToAnotherOwner() {
        stores.queue().enqueue(ID, NOW);
        Lease first = stores.queue().claim("pod-a", Duration.ofSeconds(30)).orElseThrow();

        clock.advance(Duration.ofSeconds(31));
        assertFalse(stores.queue().renew(first, Duration.ofSeconds(30)));
        stores.queue().enqueue(ID, clock.instant());
        Lease second = stores.queue().claim("pod-b", Duration.ofSeconds(30)).orElseThrow();

        assertEquals("pod-b", second.owner());
        assertTrue(second.fencingToken() > first.fencingToken());
    }

    @Test
    void queueShouldTreatALeaseAsExpiredAtItsExpiryOnRenewAsOnClaim() {
        stores.queue().enqueue(ID, NOW);
        Lease first = stores.queue().claim("pod-a", Duration.ofSeconds(30)).orElseThrow();

        clock.advance(Duration.ofSeconds(30));
        assertFalse(stores.queue().renew(first, Duration.ofSeconds(30)),
                "A lease at its expiry is free to claim, so it cannot be renewed");
        stores.queue().enqueue(ID, clock.instant());
        Lease second = stores.queue().claim("pod-b", Duration.ofSeconds(30)).orElseThrow();

        assertEquals("pod-b", second.owner());
        assertFalse(stores.queue().renew(first, Duration.ofSeconds(30)));
    }

    @Test
    void queueShouldClaimTheEarliestDueExecutionFirst() {
        stores.queue().enqueue(OTHER, NOW.minusSeconds(5));
        stores.queue().enqueue(ID, NOW.minusSeconds(10));

        assertEquals(ID, stores.queue().claim("pod-a", Duration.ofSeconds(30)).orElseThrow()
                .executionId());
    }

    // Blob store

    @Test
    void blobsShouldBeStoredPerExecution() {
        BlobRef ref = stores.blobs().put(ID, new byte[] {7, 8});
        BlobRef other = stores.blobs().put(OTHER, new byte[] {9});
        assertArrayEquals(new byte[] {7, 8}, stores.blobs().get(ref));

        stores.blobs().deleteAll(ID);

        assertThrows(IllegalArgumentException.class, () -> stores.blobs().get(ref));
        assertArrayEquals(new byte[] {9}, stores.blobs().get(other));
    }

    @Test
    void deletingTheBlobsOfAnExecutionShouldKeepThoseOfItsSubRuns() {
        ExecutionId subRun = new ExecutionId(ID.value() + "/steps/book");
        BlobRef ref = stores.blobs().put(ID, new byte[] {1});
        BlobRef nested = stores.blobs().put(subRun, new byte[] {2});

        stores.blobs().deleteAll(ID);

        assertThrows(IllegalArgumentException.class, () -> stores.blobs().get(ref));
        assertArrayEquals(new byte[] {2}, stores.blobs().get(nested));
    }

    // Retention

    @Test
    void updatedAtShouldFollowTheLastStatusChange() {
        stores.index().create(record(ID, NOW));
        assertEquals(NOW, stores.index().updatedAt(ID).orElseThrow());
        clock.advance(Duration.ofMinutes(5));

        stores.index().updateStatus(ID, ExecutionStatus.COMPLETED);

        assertEquals(NOW.plus(Duration.ofMinutes(5)), stores.index().updatedAt(ID).orElseThrow());
        assertTrue(stores.index().updatedAt(OTHER).isEmpty());
    }

    /** Creates {@code id} at {@link #NOW} and ends it with {@code status} at the clock's time. */
    private void ended(ExecutionId id, ExecutionStatus status) {
        stores.index().create(record(id, NOW));
        stores.index().updateStatus(id, status);
    }

    @Test
    void listEndedShouldListTerminalExecutionsEndedBeforeTheRetention() {
        ended(ID, ExecutionStatus.COMPLETED);
        ended(OTHER, ExecutionStatus.FAILED);
        ExecutionId cancelled = new ExecutionId("exec-3");
        ended(cancelled, ExecutionStatus.CANCELLED);
        clock.advance(Duration.ofHours(1));

        assertEquals(List.of(ID, OTHER, cancelled),
                stores.index().listEnded(Duration.ofMinutes(30), 10));
        assertEquals(List.of(ID), stores.index().listEnded(Duration.ofMinutes(30), 1));
        assertTrue(stores.index().listEnded(Duration.ofHours(2), 10).isEmpty());
    }

    @Test
    void listEndedShouldLeaveOutExecutionsThatHaveNotEnded() {
        stores.index().create(record(ID, NOW));
        ended(OTHER, ExecutionStatus.SUSPENDED);
        clock.advance(Duration.ofDays(30));

        assertTrue(stores.index().listEnded(Duration.ofMinutes(1), 10).isEmpty());
    }

    @Test
    void listEndedShouldLeaveOutNestedExecutions() {
        ended(new ExecutionId(ID.value() + "/steps"), ExecutionStatus.COMPLETED);
        clock.advance(Duration.ofHours(1));

        assertTrue(stores.index().listEnded(Duration.ofMinutes(1), 10).isEmpty());
    }

    @Test
    void deleteEndedShouldDeleteTheRootAndItsNestedExecutionsOnce() {
        ended(ID, ExecutionStatus.COMPLETED);
        ExecutionId nested = new ExecutionId(ID.value() + "/steps");
        stores.index().create(record(nested, NOW));
        ExecutionId lookalike = new ExecutionId(ID.value() + "0");
        stores.index().create(record(lookalike, NOW));
        clock.advance(Duration.ofHours(1));

        assertTrue(stores.index().deleteEnded(ID, Duration.ofMinutes(30)));

        assertTrue(stores.index().find(ID).isEmpty());
        assertTrue(stores.index().find(nested).isEmpty());
        assertTrue(stores.index().findByLabel("taskId", "task-" + ID.value()).isEmpty());
        assertTrue(stores.index().find(lookalike).isPresent());
        assertFalse(stores.index().deleteEnded(ID, Duration.ofMinutes(30)));
    }

    @Test
    void deleteEndedShouldKeepAnExecutionWithinItsRetention() {
        ended(ID, ExecutionStatus.COMPLETED);
        clock.advance(Duration.ofMinutes(10));

        assertFalse(stores.index().deleteEnded(ID, Duration.ofMinutes(30)));
        assertTrue(stores.index().find(ID).isPresent());
    }

    @Test
    void deleteEndedShouldKeepAnExecutionThatHasNotEnded() {
        stores.index().create(record(ID, NOW));
        clock.advance(Duration.ofDays(30));

        assertFalse(stores.index().deleteEnded(ID, Duration.ofMinutes(1)));
        assertTrue(stores.index().find(ID).isPresent());
    }

    @Test
    void inboxShouldDeleteEveryUpdateOfAnExecution() {
        stores.inbox().deliver(ID, PATH, new byte[] {1});
        stores.inbox().deliver(OTHER, PATH, new byte[] {2});

        stores.inbox().deleteAll(ID);

        assertTrue(stores.inbox().pending(ID).isEmpty());
        assertArrayEquals(new byte[] {2}, stores.inbox().pending(OTHER).get(PATH));
    }

    @Test
    void queueShouldForgetTheEntryAndTheLeaseOfAnExecution() {
        stores.queue().enqueue(ID, NOW);
        stores.queue().acquire(ID, "pod-a", Duration.ofMinutes(5)).orElseThrow();

        stores.queue().forget(ID);

        assertTrue(stores.queue().claim("pod-b", Duration.ofSeconds(30)).isEmpty());
        assertTrue(stores.queue().acquire(ID, "pod-b", Duration.ofSeconds(30)).isPresent());
    }

    // Client state

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void clientStateShouldReadBackWhatWasPut() {
        long version = stores.clients().put("crm", "token", bytes("sealed"), null);

        ClientEntry entry = stores.clients().get("crm", "token").orElseThrow();
        assertArrayEquals(bytes("sealed"), entry.value());
        assertEquals(version, entry.version());
        assertTrue(entry.expiresAt() == null);
        assertTrue(stores.clients().get("billing", "token").isEmpty());
        assertTrue(stores.clients().get("crm", "other").isEmpty());
    }

    @Test
    void clientStateShouldHideAnEntryOnceItExpires() {
        stores.clients().put("crm", "token", bytes("sealed"), Duration.ofSeconds(10));
        assertEquals(NOW.plusSeconds(10),
                stores.clients().get("crm", "token").orElseThrow().expiresAt());

        clock.advance(Duration.ofSeconds(10));

        assertTrue(stores.clients().get("crm", "token").isEmpty());
    }

    @Test
    void clientStatePutShouldReplaceAnEntryWithANewVersion() {
        long first = stores.clients().put("crm", "token", bytes("one"), null);
        long second = stores.clients().put("crm", "token", bytes("two"), null);

        assertTrue(first != second);
        assertArrayEquals(bytes("two"), stores.clients().get("crm", "token").orElseThrow()
                .value());
    }

    @Test
    void compareAndSetShouldWriteAnAbsentEntryOnce() {
        OptionalLong first = stores.clients().compareAndSet("crm", "token",
                ClientStateStore.ABSENT, bytes("one"), null);
        OptionalLong second = stores.clients().compareAndSet("crm", "token",
                ClientStateStore.ABSENT, bytes("two"), null);

        assertTrue(first.isPresent());
        assertTrue(second.isEmpty());
        assertArrayEquals(bytes("one"), stores.clients().get("crm", "token").orElseThrow()
                .value());
    }

    @Test
    void compareAndSetShouldTakeAnExpiredEntryAsAbsent() {
        stores.clients().put("crm", "token", bytes("old"), Duration.ofSeconds(1));
        clock.advance(Duration.ofSeconds(1));

        assertTrue(stores.clients().compareAndSet("crm", "token", ClientStateStore.ABSENT,
                bytes("new"), null).isPresent());
        assertArrayEquals(bytes("new"), stores.clients().get("crm", "token").orElseThrow()
                .value());
    }

    @Test
    void compareAndSetShouldRefuseAVersionWrittenOver() {
        long read = stores.clients().put("crm", "token", bytes("one"), null);
        long written = stores.clients().compareAndSet("crm", "token", read, bytes("two"), null)
                .orElseThrow();

        assertTrue(stores.clients().compareAndSet("crm", "token", read, bytes("three"), null)
                .isEmpty());
        assertEquals(written, stores.clients().get("crm", "token").orElseThrow().version());
    }

    @Test
    void compareAndSetShouldNeverMatchAVersionOfAnEntryDeletedSince() {
        long read = stores.clients().put("crm", "token", bytes("one"), null);
        assertTrue(stores.clients().delete("crm", "token", read));
        stores.clients().put("crm", "token", bytes("two"), null);

        assertTrue(stores.clients().compareAndSet("crm", "token", read, bytes("three"), null)
                .isEmpty());
    }

    @Test
    void deleteShouldKeepAnEntryWrittenSince() {
        long read = stores.clients().put("crm", "token", bytes("one"), null);
        stores.clients().put("crm", "token", bytes("two"), null);

        assertFalse(stores.clients().delete("crm", "token", read));
        assertTrue(stores.clients().get("crm", "token").isPresent());
    }

    @Test
    void deleteExpiredShouldDeleteOnlyExpiredEntriesUpToTheLimit() {
        stores.clients().put("crm", "a", bytes("a"), Duration.ofSeconds(1));
        stores.clients().put("crm", "b", bytes("b"), Duration.ofSeconds(2));
        stores.clients().put("crm", "c", bytes("c"), Duration.ofHours(1));
        stores.clients().put("crm", "d", bytes("d"), null);
        clock.advance(Duration.ofSeconds(5));

        assertEquals(1, stores.clients().deleteExpired(1));
        assertEquals(1, stores.clients().deleteExpired(10));
        assertEquals(0, stores.clients().deleteExpired(10));
        assertTrue(stores.clients().get("crm", "c").isPresent());
        assertTrue(stores.clients().get("crm", "d").isPresent());
    }

    @Test
    void leaseShouldBeHeldByOneOwnerUntilItExpires() {
        ClientLease held = stores.clients().lease("crm", "refresh", "pod-a",
                Duration.ofSeconds(30)).orElseThrow();
        assertEquals("pod-a", held.owner());

        assertTrue(stores.clients().lease("crm", "refresh", "pod-b", Duration.ofSeconds(30))
                .isEmpty());
        assertTrue(stores.clients().lease("billing", "refresh", "pod-b", Duration.ofSeconds(30))
                .isPresent());
        clock.advance(Duration.ofSeconds(30));
        assertTrue(stores.clients().lease("crm", "refresh", "pod-b", Duration.ofSeconds(30))
                .isPresent());
    }

    @Test
    void leaseShouldBeExtendedByItsOwnerAndLostOnceTaken() {
        ClientLease held = stores.clients().lease("crm", "refresh", "pod-a",
                Duration.ofSeconds(30)).orElseThrow();
        clock.advance(Duration.ofSeconds(20));
        ClientLease renewed = stores.clients().renew(held, Duration.ofSeconds(30)).orElseThrow();
        clock.advance(Duration.ofSeconds(20));

        assertTrue(stores.clients().lease("crm", "refresh", "pod-b", Duration.ofSeconds(30))
                .isEmpty());
        clock.advance(Duration.ofSeconds(10));
        stores.clients().lease("crm", "refresh", "pod-b", Duration.ofSeconds(30)).orElseThrow();
        assertTrue(stores.clients().renew(renewed, Duration.ofSeconds(30)).isEmpty());
    }

    @Test
    void releasedLeaseShouldBeFreeForAnotherOwner() {
        ClientLease held = stores.clients().lease("crm", "refresh", "pod-a",
                Duration.ofSeconds(30)).orElseThrow();

        stores.clients().release(held);

        assertTrue(stores.clients().lease("crm", "refresh", "pod-b", Duration.ofSeconds(30))
                .isPresent());
    }

    @Test
    void clientStateShouldSurviveAReopen() {
        assumeTrue(stores.journal().features().contains(StoreFeature.DURABLE));
        long version = stores.clients().put("crm", "token", bytes("sealed"),
                Duration.ofHours(1));

        stores = reopen(stores, clock);

        assertEquals(version, stores.clients().get("crm", "token").orElseThrow().version());
    }

    // Durability

    @Test
    void storesShouldReadBackEverythingAfterAReopen() throws ConcurrentAppendException {
        assumeTrue(stores.journal().features().contains(StoreFeature.DURABLE));
        ExecutionRecord record = record(ID, NOW);
        stores.index().create(record);
        stores.journal().append(ID, 0, 3, List.of(entry(1), entry(2)));
        stores.inbox().deliver(ID, PATH, new byte[] {4});
        BlobRef ref = stores.blobs().put(ID, new byte[] {5, 6});
        stores.queue().enqueue(ID, NOW);

        stores = reopen(stores, clock);

        assertEquals(record, stores.index().find(ID).orElseThrow());
        assertEquals(List.of(entry(1), entry(2)), stores.journal().read(ID));
        assertThrows(ConcurrentAppendException.class,
                () -> stores.journal().append(ID, 2, 2, List.of(entry(3))));
        assertArrayEquals(new byte[] {4}, stores.inbox().pending(ID).get(PATH));
        assertArrayEquals(new byte[] {5, 6}, stores.blobs().get(ref));
        assertEquals(ID, stores.queue().claim("pod-a", Duration.ofSeconds(30)).orElseThrow()
                .executionId());
    }

    /** A clock the tests move forward by hand. */
    public static final class MutableClock extends Clock {

        private volatile Instant now;

        public MutableClock(Instant now) {
            this.now = now;
        }

        public void advance(Duration duration) {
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
}
