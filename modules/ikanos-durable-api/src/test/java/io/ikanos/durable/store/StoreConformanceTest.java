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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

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
    void indexDeleteShouldRemoveTheRecordAndItsLabels() {
        stores.index().create(record(ID, NOW));
        stores.index().create(record(OTHER, NOW));

        assertTrue(stores.index().delete(ID));

        assertTrue(stores.index().find(ID).isEmpty());
        assertFalse(stores.index().delete(ID));
        assertEquals(List.of(OTHER), stores.index().findByLabel("taskId", "task-exec-2").stream()
                .map(ExecutionRecord::executionId).toList());
        assertTrue(stores.index().findByLabel("taskId", "task-exec-1").isEmpty());
        assertTrue(stores.index().create(record(ID, NOW)), "Its ID can be used again");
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

    @Test
    void inboxSummariesShouldCountTheUpdatesOfEachExecutionUnderAPrefix() {
        ExecutionId first = new ExecutionId("buffer:a");
        ExecutionId second = new ExecutionId("buffer:b");
        NodePath other = new NodePath("e/2");
        stores.inbox().deliver(first, PATH, new byte[] {1});
        clock.advance(Duration.ofSeconds(10));
        stores.inbox().deliver(first, other, new byte[] {2});
        stores.inbox().acknowledge(first, PATH);
        stores.inbox().deliver(second, PATH, new byte[] {3});
        stores.inbox().deliver(ID, PATH, new byte[] {4});

        List<SignalInbox.Summary> page = stores.inbox().summaries("buffer:", null, 1);

        assertEquals(1, page.size());
        SignalInbox.Summary summary = page.get(0);
        assertEquals(first, summary.executionId());
        assertEquals(1, summary.pending());
        assertEquals(1, summary.acknowledged());
        assertEquals(NOW.plusSeconds(10), summary.oldestPending());
        assertEquals(NOW.plusSeconds(10), summary.lastDelivered());
        assertEquals(List.of(second), stores.inbox().summaries("buffer:", first.value(), 10)
                .stream().map(SignalInbox.Summary::executionId).toList());
    }

    @Test
    void inboxShouldPurgeOnlyAcknowledgedUpdatesDeliveredBeforeTheTime() {
        ExecutionId buffer = new ExecutionId("buffer:a");
        NodePath later = new NodePath("e/2");
        NodePath pending = new NodePath("e/3");
        stores.inbox().deliver(buffer, PATH, new byte[] {1});
        stores.inbox().deliver(buffer, pending, new byte[] {3});
        stores.inbox().deliver(ID, PATH, new byte[] {4});
        clock.advance(Duration.ofHours(1));
        stores.inbox().deliver(buffer, later, new byte[] {2});
        stores.inbox().acknowledge(buffer, PATH);
        stores.inbox().acknowledge(buffer, later);
        stores.inbox().acknowledge(ID, PATH);

        assertEquals(1, stores.inbox().purgeAcknowledged("buffer:", NOW.plusSeconds(60)));

        assertTrue(stores.inbox().deliver(buffer, PATH, new byte[] {5}),
                "A purged path can be delivered again");
        assertFalse(stores.inbox().deliver(buffer, later, new byte[] {6}));
        assertFalse(stores.inbox().deliver(ID, PATH, new byte[] {7}),
                "Outside the prefix, nothing is purged");
        assertEquals(Set.of(PATH, pending), stores.inbox().pending(buffer).keySet());
    }

    @Test
    void inboxClearShouldRemoveEveryUpdateOfOneExecution() {
        stores.inbox().deliver(ID, PATH, new byte[] {1});
        stores.inbox().deliver(ID, new NodePath("e/2"), new byte[] {2});
        stores.inbox().acknowledge(ID, PATH);
        stores.inbox().deliver(OTHER, PATH, new byte[] {3});

        assertEquals(2, stores.inbox().clear(ID));

        assertTrue(stores.inbox().pending(ID).isEmpty());
        assertTrue(stores.inbox().deliver(ID, PATH, new byte[] {4}));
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

    @Test
    void claimShouldKeepTheExecutionQueuedUntilItsLeaseExpires() {
        stores.queue().enqueue(ID, NOW);
        Lease first = stores.queue().claim("pod-a", Duration.ofSeconds(30)).orElseThrow();

        assertTrue(stores.queue().claim("pod-b", Duration.ofSeconds(30)).isEmpty());
        clock.advance(Duration.ofSeconds(30));
        Lease again = stores.queue().claim("pod-b", Duration.ofSeconds(30)).orElseThrow();

        assertEquals(ID, again.executionId(), "An owner that stopped leaves it to be claimed again");
        assertTrue(again.fencingToken() > first.fencingToken());
    }

    @Test
    void dequeueShouldRemoveAClaimedExecutionAtItsLeaseExpiry() {
        stores.queue().enqueue(ID, NOW);
        Lease lease = stores.queue().claim("pod-a", Duration.ofSeconds(30)).orElseThrow();

        assertTrue(stores.queue().dequeue(ID, lease.expiresAt()));
        stores.queue().release(lease);
        clock.advance(Duration.ofSeconds(60));

        assertTrue(stores.queue().claim("pod-a", Duration.ofSeconds(30)).isEmpty());
        assertFalse(stores.queue().dequeue(ID, lease.expiresAt()), "Nothing left to remove");
    }

    @Test
    void dequeueShouldLeaveNoFenceBehindForAnEntryThatJournaledNothing()
            throws ConcurrentAppendException {
        stores.queue().enqueue(ID, NOW);
        Lease lease = stores.queue().claim("pod-a", Duration.ofSeconds(30)).orElseThrow();

        assertTrue(stores.queue().dequeue(ID, lease.expiresAt()));
        stores.queue().release(lease);

        // A store that fenced the claim in a journal head dropped it: nothing is left per timer
        stores.journal().append(ID, 0, 0, List.of(entry(1)));
        assertEquals(List.of(entry(1)), stores.journal().read(ID));
    }

    @Test
    void dequeueShouldKeepAnExecutionQueuedAgainForAnotherTime() {
        stores.queue().enqueue(ID, NOW);
        Lease lease = stores.queue().claim("pod-a", Duration.ofSeconds(30)).orElseThrow();
        stores.queue().enqueue(ID, NOW.plusSeconds(90));

        assertFalse(stores.queue().dequeue(ID, lease.expiresAt()),
                "A later enqueue moved it: the claim's owner no longer removes it");
        stores.queue().release(lease);
        clock.advance(Duration.ofSeconds(90));

        assertEquals(ID, stores.queue().claim("pod-b", Duration.ofSeconds(30)).orElseThrow()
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

    // Event log

    protected static EventRecord event(String id, String name) {
        return new EventRecord(id, name, NOW.minusSeconds(5), new byte[] {(byte) id.length()});
    }

    protected static List<String> ids(EventLog.Page page) {
        return page.events().stream().map(e -> e.event().eventId()).toList();
    }

    @Test
    void eventLogShouldReadAppendedEventsInSequenceOrderAfterACursor() {
        List<Long> sequences = stores.events().append(List.of(event("e1", "a"), event("e2", "b"),
                event("e3", "a")));

        EventLog.Page all = stores.events().read(Set.of(), 0, 10);
        EventLog.Page afterFirst = stores.events().read(Set.of(), sequences.get(0), 10);

        assertEquals(List.of("e1", "e2", "e3"), ids(all));
        assertEquals(List.of("e2", "e3"), ids(afterFirst));
        assertEquals(sequences.get(2), all.cursor());
        assertFalse(all.hasMore());
        assertEquals(sequences.get(2), stores.events().head());
    }

    @Test
    void eventLogShouldKeepEveryEventField() {
        EventRecord sent = new EventRecord("evt-1", "voyages.ship-departed",
                Instant.parse("2026-11-03T09:59:00.123456Z"), new byte[] {1, 2, 3});
        long sequence = stores.events().append(List.of(sent)).get(0);

        LoggedEvent read = stores.events().read(Set.of(), 0, 1).events().get(0);

        assertEquals(sent, read.event());
        assertEquals(sequence, read.sequence());
        assertEquals(NOW, read.recordedAt());
    }

    @Test
    void eventLogShouldReadOnlyTheNamesAskedAndMoveTheCursorPastTheOthers() {
        stores.events().append(List.of(event("e1", "a"), event("e2", "b"), event("e3", "b")));

        EventLog.Page page = stores.events().read(Set.of("a"), 0, 10);

        assertEquals(List.of("e1"), ids(page));
        assertEquals(stores.events().head(), page.cursor(),
                "Nothing more is committed: the cursor moves past the events of other names");
    }

    @Test
    void eventLogShouldPageUpToTheLimitAndSayThereIsMore() {
        stores.events().append(List.of(event("e1", "a"), event("e2", "a"), event("e3", "a")));

        EventLog.Page first = stores.events().read(Set.of(), 0, 2);
        EventLog.Page second = stores.events().read(Set.of(), first.cursor(), 2);

        assertEquals(List.of("e1", "e2"), ids(first));
        assertTrue(first.hasMore());
        assertEquals(List.of("e3"), ids(second));
        assertFalse(second.hasMore());
    }

    @Test
    void eventLogShouldAcceptTheLargestLimit() {
        stores.events().append(List.of(event("e1", "a"), event("e2", "a")));

        EventLog.Page all = stores.events().read(Set.of(), 0, Integer.MAX_VALUE);

        assertEquals(List.of("e1", "e2"), ids(all));
        assertFalse(all.hasMore());
    }

    @Test
    void eventLogShouldReadNothingFromAnEmptyLog() {
        EventLog.Page empty = stores.events().read(Set.of(), 0, 5);

        assertEquals(0, stores.events().head());
        assertTrue(empty.events().isEmpty());
        assertEquals(0, empty.cursor());
        assertFalse(empty.truncated());
    }

    @Test
    void journalShouldAppendEventsWithItsEntries() throws ConcurrentAppendException {
        stores.journal().append(ID, 0, 0, List.of(entry(1)), List.of(event("e1", "a")));

        assertEquals(List.of(entry(1)), stores.journal().read(ID));
        assertEquals(List.of("e1"), ids(stores.events().read(Set.of(), 0, 10)));
    }

    @Test
    void journalShouldNotPublishTheEventsOfARefusedAppend() throws ConcurrentAppendException {
        stores.journal().append(ID, 0, 0, List.of(entry(1)));

        assertThrows(ConcurrentAppendException.class, () -> stores.journal().append(ID, 0, 0,
                List.of(entry(1)), List.of(event("e1", "a"))));

        assertTrue(stores.events().read(Set.of(), 0, 10).events().isEmpty());
        assertEquals(0, stores.events().head());
    }

    @Test
    void eventLogShouldDropEventsOlderThanTheirWindow() {
        stores.events().append(List.of(event("old", "a"), event("kept-b", "b")));
        clock.advance(Duration.ofMinutes(10));
        stores.events().append(List.of(event("new", "a")));

        long dropped = stores.events().prune(clock.instant(), name -> "a".equals(name)
                ? new EventLog.Retention(Duration.ofMinutes(5), 0, Duration.ZERO) : null);

        assertEquals(1, dropped);
        assertEquals(List.of("kept-b", "new"), ids(stores.events().read(Set.of(), 0, 10)));
    }

    @Test
    void eventLogShouldDropTheOldestAboveTheCountButNoneYoungerThanTheFloor() {
        stores.events().append(List.of(event("e1", "a"), event("e2", "a")));
        clock.advance(Duration.ofMinutes(10));
        stores.events().append(List.of(event("e3", "a"), event("e4", "a")));
        EventLog.Retention oneEvent = new EventLog.Retention(null, 1, Duration.ofMinutes(5));

        stores.events().prune(clock.instant(), name -> oneEvent);

        assertEquals(List.of("e3", "e4"), ids(stores.events().read(Set.of(), 0, 10)),
                "Events younger than the floor stay, whatever the count");
    }

    @Test
    void eventLogShouldSayAReaderBelowAPrunedEventMissedEvents() {
        List<Long> sequences = stores.events().append(List.of(event("e1", "a"),
                event("e2", "a"), event("e3", "b")));
        clock.advance(Duration.ofSeconds(1));
        stores.events().prune(clock.instant(), name -> "a".equals(name)
                ? new EventLog.Retention(null, 1, Duration.ZERO) : null);

        assertTrue(stores.events().read(Set.of("a"), 0, 10).truncated());
        assertFalse(stores.events().read(Set.of("a"), sequences.get(0), 10).truncated(),
                "A reader past the dropped event missed nothing");
        assertFalse(stores.events().read(Set.of("b"), 0, 10).truncated(),
                "Another name lost nothing");
        assertEquals(List.of("e2"), ids(stores.events().read(Set.of("a"), 0, 10)));
    }

    /**
     * The exit test of phase 0: writers append concurrently, alone and through the journal,
     * while a reader polls from its cursor. Read incrementally, the reader sees every committed
     * event exactly once, in strictly increasing sequences.
     *
     * <p>What it proves depends on the store. The memory store appends and reads under one
     * monitor, and H2 runs every transaction on one connection, so there a reader never overlaps
     * an append: on those stores it is a regression test of the cursor, paging and ordering under
     * concurrent writers, not of the append lock. On PostgreSQL the overlap is real but brief, so
     * the run could pass by chance even without the lock; the PostgreSQL tests hold an append open
     * on purpose to prove the lock itself.</p>
     */
    @Test
    void eventLogShouldNeverLetAPollingReaderMissAConcurrentAppend() throws Exception {
        int writers = 6;
        int perWriter = 40;
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        try {
            List<Future<?>> running = new ArrayList<>();
            for (int w = 0; w < writers; w++) {
                int writer = w;
                running.add(pool.submit(() -> {
                    ExecutionId execution = new ExecutionId("writer-" + writer);
                    for (int i = 0; i < perWriter; i++) {
                        EventRecord sent = event("w" + writer + "-" + i, "n" + (i % 3));
                        if (writer % 2 == 0) {
                            stores.journal().append(execution, i, 0, List.of(entry(i + 1)),
                                    List.of(sent));
                        } else {
                            stores.events().append(List.of(sent));
                        }
                    }
                    return null;
                }));
            }

            Set<String> seen = new HashSet<>();
            long cursor = 0;
            long last = 0;
            while (true) {
                // Whether every writer had committed before this read started
                boolean finished = running.stream().allMatch(Future::isDone);
                EventLog.Page page = stores.events().read(Set.of(), cursor, 7);
                for (LoggedEvent read : page.events()) {
                    assertTrue(read.sequence() > last, "Sequences only grow");
                    last = read.sequence();
                    assertTrue(seen.add(read.event().eventId()),
                            "Read twice: " + read.event().eventId());
                }
                cursor = page.cursor();
                if (finished && !page.hasMore()) {
                    break;
                }
            }
            for (Future<?> writer : running) {
                writer.get();
            }
            assertEquals(writers * perWriter, seen.size(), "The reader missed events");
        } finally {
            pool.shutdownNow();
        }
    }

    // Subscriptions

    protected static StoredSubscription subscription(String id, String name, Instant expiresAt) {
        return new StoredSubscription(id, name, new byte[] {(byte) id.length(), 7}, expiresAt,
                NOW);
    }

    @Test
    void subscriptionsShouldPutGetAndReplace() {
        StoredSubscription first = subscription("s1", "voyages.ship-departed",
                NOW.plusSeconds(3600));
        stores.subscriptions().put(first);
        assertEquals(first, stores.subscriptions().get("s1").orElseThrow());

        StoredSubscription refreshed = new StoredSubscription("s1", "voyages.ship-departed",
                new byte[] {9}, null, NOW);
        stores.subscriptions().put(refreshed);
        assertEquals(refreshed, stores.subscriptions().get("s1").orElseThrow());
        assertTrue(stores.subscriptions().get("s2").isEmpty());
    }

    @Test
    void subscriptionsShouldListByEventNameOldestFirst() {
        stores.subscriptions().put(new StoredSubscription("b", "a.one", new byte[] {1}, null,
                NOW.plusSeconds(1)));
        stores.subscriptions().put(new StoredSubscription("a", "a.one", new byte[] {1}, null,
                NOW.plusSeconds(2)));
        stores.subscriptions().put(new StoredSubscription("c", "a.two", new byte[] {1}, null,
                NOW));
        assertEquals(List.of("b", "a"), stores.subscriptions().list("a.one").stream()
                .map(StoredSubscription::id).toList());
        assertTrue(stores.subscriptions().list("a.three").isEmpty());
    }

    @Test
    void subscriptionsShouldDeleteOnce() {
        stores.subscriptions().put(subscription("s1", "a.one", null));
        assertTrue(stores.subscriptions().delete("s1"));
        assertFalse(stores.subscriptions().delete("s1"));
        assertTrue(stores.subscriptions().get("s1").isEmpty());
    }

    @Test
    void subscriptionsShouldLeaseToOneOwnerUntilTheLeaseExpires() {
        stores.subscriptions().put(subscription("s1", "a.one", null));
        assertTrue(stores.subscriptions().claim("s1", "pod-a", Duration.ofSeconds(30)));
        assertTrue(stores.subscriptions().claim("s1", "pod-a", Duration.ofSeconds(30)),
                "The owner renews its lease");
        assertFalse(stores.subscriptions().claim("s1", "pod-b", Duration.ofSeconds(30)));

        // A put, such as a cursor moving, keeps the lease
        stores.subscriptions().put(subscription("s1", "a.one", null));
        assertFalse(stores.subscriptions().claim("s1", "pod-b", Duration.ofSeconds(30)));

        clock.advance(Duration.ofSeconds(31));
        assertTrue(stores.subscriptions().claim("s1", "pod-b", Duration.ofSeconds(30)));
        assertFalse(stores.subscriptions().claim("s1", "pod-a", Duration.ofSeconds(30)));
        assertFalse(stores.subscriptions().claim("unknown", "pod-a", Duration.ofSeconds(30)));
    }

    @Test
    void subscriptionsShouldPurgeOnlyThoseExpiredBeforeTheCutoff() {
        stores.subscriptions().put(subscription("old", "a.one", NOW.minusSeconds(10)));
        stores.subscriptions().put(subscription("new", "a.one", NOW.plusSeconds(10)));
        stores.subscriptions().put(subscription("forever", "a.one", null));
        assertEquals(1, stores.subscriptions().purgeExpired(NOW));
        assertEquals(List.of("new", "forever").stream().sorted().toList(),
                stores.subscriptions().list("a.one").stream().map(StoredSubscription::id)
                        .sorted().toList());
    }

    // Schedules

    protected static StoredSchedule schedule(String id, String flow, String owner,
            Instant nextAt) {
        return new StoredSchedule(id, flow, owner, "alice", "client-1", "everyMs", "60000", null,
                nextAt, NOW.plusSeconds(86_400), NOW, null, null,
                new byte[] {(byte) id.length(), 9});
    }

    @Test
    void schedulesShouldCreateAndReadBack() {
        StoredSchedule first = new StoredSchedule("s1", "sales.check", "owner-a", null, null,
                "cron", "0 9 * * 1", "Europe/Paris", NOW.plusSeconds(60), NOW.plusSeconds(3600),
                NOW, null, null, new byte[] {1, 2, 3});

        assertTrue(stores.schedules().create(first, 5));

        assertEquals(first, stores.schedules().get("s1").orElseThrow());
        assertTrue(stores.schedules().get("s2").isEmpty());
    }

    @Test
    void schedulesShouldRefuseAnIdentifierAlreadyTaken() {
        assertTrue(stores.schedules().create(schedule("s1", "a.one", "owner-a", NOW), 5));

        assertFalse(stores.schedules().create(schedule("s1", "a.two", "owner-b", NOW), 5));
        assertEquals("a.one", stores.schedules().get("s1").orElseThrow().flow());
    }

    @Test
    void schedulesShouldRefuseOneMoreThanTheOwnersLimitOnAFlow() {
        assertTrue(stores.schedules().create(schedule("s1", "a.one", "owner-a", NOW), 2));
        assertTrue(stores.schedules().create(schedule("s2", "a.one", "owner-a", NOW), 2));

        assertFalse(stores.schedules().create(schedule("s3", "a.one", "owner-a", NOW), 2));
        assertTrue(stores.schedules().create(schedule("s4", "a.one", "owner-b", NOW), 2),
                "Another owner has a limit of its own");
        assertTrue(stores.schedules().create(schedule("s5", "a.two", "owner-a", NOW), 2),
                "The limit is per flow");
    }

    @Test
    void schedulesShouldAcceptOneMoreOnceOneIsDeleted() {
        stores.schedules().create(schedule("s1", "a.one", "owner-a", NOW), 1);
        assertFalse(stores.schedules().create(schedule("s2", "a.one", "owner-a", NOW), 1));

        assertTrue(stores.schedules().delete("s1"));
        assertFalse(stores.schedules().delete("s1"));

        assertTrue(stores.schedules().create(schedule("s2", "a.one", "owner-a", NOW), 1));
    }

    @Test
    void schedulesShouldListAnOwnersOnTheGivenFlowsOnly() {
        stores.schedules().create(schedule("s1", "a.one", "owner-a", NOW), 5);
        stores.schedules().create(schedule("s2", "a.two", "owner-a", NOW), 5);
        stores.schedules().create(schedule("s3", "a.one", "owner-b", NOW), 5);
        stores.schedules().create(schedule("s4", "a.three", "owner-a", NOW), 5);

        assertEquals(List.of("s1", "s2"), stores.schedules()
                .listOwned("owner-a", List.of("a.one", "a.two")).stream()
                .map(StoredSchedule::id).toList());
        assertTrue(stores.schedules().listOwned("owner-c", List.of("a.one")).isEmpty());
        assertTrue(stores.schedules().listOwned("owner-a", List.of()).isEmpty());
        assertEquals(List.of("s1", "s3"), stores.schedules().list(List.of("a.one"), 10).stream()
                .map(StoredSchedule::id).toList());
        assertEquals(1, stores.schedules().list(List.of("a.one"), 1).size());
    }

    @Test
    void schedulesShouldGiveThoseDueEarliestFirst() {
        stores.schedules().create(schedule("late", "a.one", "owner-a", NOW.plusSeconds(30)), 9);
        stores.schedules().create(schedule("soon", "a.one", "owner-a", NOW.plusSeconds(10)), 9);
        stores.schedules().create(schedule("later", "a.one", "owner-a", NOW.plusSeconds(90)), 9);
        stores.schedules().create(schedule("other", "a.two", "owner-a", NOW.plusSeconds(5)), 9);

        assertEquals(List.of("soon", "late"), stores.schedules()
                .due(List.of("a.one"), NOW.plusSeconds(30), 10).stream()
                .map(StoredSchedule::id).toList());
        assertEquals(List.of("soon"), stores.schedules()
                .due(List.of("a.one"), NOW.plusSeconds(30), 1).stream()
                .map(StoredSchedule::id).toList());
        assertEquals(NOW.plusSeconds(10),
                stores.schedules().earliest(List.of("a.one")).orElseThrow());
        assertTrue(stores.schedules().earliest(List.of("a.three")).isEmpty());
    }

    @Test
    void schedulesShouldAdvanceOnlyFromTheTimeTheReaderSaw() {
        stores.schedules().create(schedule("s1", "a.one", "owner-a", NOW), 5);

        assertTrue(stores.schedules().advance("s1", NOW, NOW.plusSeconds(60), NOW, "started"));
        assertFalse(stores.schedules().advance("s1", NOW, NOW.plusSeconds(120), NOW, "started"),
                "A reader that saw the earlier time changes nothing");
        assertFalse(stores.schedules().advance("gone", NOW, NOW.plusSeconds(60), NOW, "started"));

        StoredSchedule moved = stores.schedules().get("s1").orElseThrow();
        assertEquals(NOW.plusSeconds(60), moved.nextAt());
        assertEquals(NOW, moved.lastAt());
        assertEquals("started", moved.lastStatus());
    }

    @Test
    void schedulesShouldCountPerFlow() {
        stores.schedules().create(schedule("s1", "a.one", "owner-a", NOW), 5);
        stores.schedules().create(schedule("s2", "a.one", "owner-b", NOW), 5);
        stores.schedules().create(schedule("s3", "a.two", "owner-a", NOW), 5);

        assertEquals(java.util.Map.of("a.one", 2L), stores.schedules()
                .counts(List.of("a.one", "a.three")));
    }

    @Test
    void schedulesShouldPurgeOnlyThoseExpiredBeforeTheCutoff() {
        stores.schedules().create(new StoredSchedule("old", "a.one", "owner-a", null, null, "at",
                NOW.toString(), null, NOW.minusSeconds(20), NOW.minusSeconds(10), NOW, null,
                null, new byte[] {1}), 5);
        stores.schedules().create(schedule("new", "a.one", "owner-a", NOW), 5);

        assertEquals(0, stores.schedules().purgeExpired(NOW, List.of("a.one", "a.two")),
                "The schedules of the flows left out stay");
        assertEquals(1, stores.schedules().purgeExpired(NOW, List.of("a.two")));
        assertEquals(List.of("new"), stores.schedules().list(List.of("a.one"), 10).stream()
                .map(StoredSchedule::id).toList());
        assertEquals(0, stores.schedules().purgeExpired(NOW, List.of()));
    }

    @Test
    void schedulesShouldKeepTheLongestSubjectAndClientTheEngineAccepts() {
        String longest = "s".repeat(256);
        StoredSchedule schedule = new StoredSchedule("s1", "a.one", "owner-a", longest, longest,
                "at", NOW.toString(), null, NOW, NOW, NOW, null, null, new byte[] {1});

        assertTrue(stores.schedules().create(schedule, 5));

        assertEquals(schedule, stores.schedules().get("s1").orElseThrow());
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
        stores.events().append(List.of(event("e1", "a")));
        StoredSubscription subscription = subscription("s1", "a.one", null);
        stores.subscriptions().put(subscription);
        StoredSchedule schedule = schedule("sch1", "a.one", "owner-a", NOW.plusSeconds(60));
        stores.schedules().create(schedule, 5);

        stores = reopen(stores, clock);

        assertEquals(record, stores.index().find(ID).orElseThrow());
        assertEquals(List.of(entry(1), entry(2)), stores.journal().read(ID));
        assertThrows(ConcurrentAppendException.class,
                () -> stores.journal().append(ID, 2, 2, List.of(entry(3))));
        assertArrayEquals(new byte[] {4}, stores.inbox().pending(ID).get(PATH));
        assertArrayEquals(new byte[] {5, 6}, stores.blobs().get(ref));
        assertEquals(ID, stores.queue().claim("pod-a", Duration.ofSeconds(30)).orElseThrow()
                .executionId());
        assertEquals(List.of("e1"), ids(stores.events().read(Set.of(), 0, 10)));
        assertEquals(2, stores.events().append(List.of(event("e2", "a"))).get(0),
                "The sequence goes on after a reopen");
        assertEquals(subscription, stores.subscriptions().get("s1").orElseThrow());
        assertEquals(schedule, stores.schedules().get("sch1").orElseThrow());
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
