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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.NodePath;

public class StoreTypesTest {

    private static final ExecutionId ID = new ExecutionId("exec-1");
    private static final NodePath PATH = new NodePath("steps/voyage");

    @Test
    void journalEntryShouldNotExposeItsPayloadArray() {
        byte[] bytes = {1, 2, 3};
        JournalEntry entry = new JournalEntry(1, JournalEntry.Kind.ACTION_SUCCEEDED, PATH, bytes);
        bytes[0] = 9;
        entry.payload()[1] = 9;
        assertArrayEquals(new byte[] {1, 2, 3}, entry.payload());
    }

    @Test
    void journalEntriesShouldCompareTheirPayloadByContent() {
        JournalEntry a = new JournalEntry(1, JournalEntry.Kind.ACTION_SUCCEEDED, PATH, new byte[] {1});
        JournalEntry b = new JournalEntry(1, JournalEntry.Kind.ACTION_SUCCEEDED, PATH, new byte[] {1});
        JournalEntry c = new JournalEntry(1, JournalEntry.Kind.ACTION_SUCCEEDED, PATH, new byte[] {2});
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertNotEquals(a, c);
        assertTrue(a.toString().contains("1 bytes"));
    }

    @Test
    void journalEntryShouldRejectSequenceZero() {
        assertThrows(IllegalArgumentException.class,
                () -> new JournalEntry(0, JournalEntry.Kind.TIMER_FIRED, PATH, null));
    }

    @Test
    void journalEntryShouldDefaultAMissingPayloadToEmpty() {
        assertEquals(0,
                new JournalEntry(1, JournalEntry.Kind.EXECUTION_COMPLETED, null, null).payload().length);
    }

    @Test
    void terminalStatusesShouldBeCompletedFailedAndCancelled() {
        assertTrue(ExecutionStatus.COMPLETED.isTerminal());
        assertTrue(ExecutionStatus.FAILED.isTerminal());
        assertTrue(ExecutionStatus.CANCELLED.isTerminal());
        assertFalse(ExecutionStatus.RUNNING.isTerminal());
        assertFalse(ExecutionStatus.SUSPENDED.isTerminal());
    }

    @Test
    void executionRecordShouldCopyItsLabels() {
        Map<String, String> labels = new HashMap<>();
        labels.put("voyage", "VOY-2026-042");
        ExecutionRecord record = new ExecutionRecord(ID, "sha256:abc",
                "mcp:shipyard-ops/clear-for-departure", ExecutionStatus.RUNNING, Instant.EPOCH,
                null, labels);
        labels.clear();
        assertEquals(Map.of("voyage", "VOY-2026-042"), record.labels());
    }

    @Test
    void executionRecordShouldDefaultMissingLabelsToEmpty() {
        assertTrue(new ExecutionRecord(ID, "sha256:abc", null, ExecutionStatus.RUNNING,
                Instant.EPOCH, null, null).labels().isEmpty());
    }

    @Test
    void storesShouldRequireEveryStore() {
        assertThrows(NullPointerException.class,
                () -> new Stores(null, null, null, null, null));
    }

    @Test
    void findShouldReturnNothingForAStoreTypeWithoutModule() {
        assertTrue(StoreProvider.find("raft").isEmpty());
        assertFalse(StoreProvider.available().contains("raft"));
    }

    @Test
    void leaseAndBlobRefShouldRequireTheirFields() {
        assertThrows(NullPointerException.class, () -> new Lease(ID, null, 1, Instant.EPOCH));
        assertThrows(NullPointerException.class, () -> new BlobRef(null));
    }

    /** A store of {@code type} that implements nothing but the interface's defaults. */
    private static <T> T defaultsOnly(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (proxy, method, args) -> {
                    if (method.isDefault()) {
                        return InvocationHandler.invokeDefault(proxy, method, args);
                    }
                    throw new UnsupportedOperationException(method.getName());
                }));
    }

    @Test
    void inboxDefaultsShouldListAndRemoveNothingWhenTheStoreCannot() {
        SignalInbox inbox = defaultsOnly(SignalInbox.class);

        assertTrue(inbox.summaries("buffer:", null, 10).isEmpty());
        assertEquals(0, inbox.purgeAcknowledged("buffer:", Instant.EPOCH));
        assertEquals(0, inbox.clear(ID));
    }

    @Test
    void indexDefaultsShouldDeleteNothingWhenTheStoreCannot() {
        ExecutionIndex index = defaultsOnly(ExecutionIndex.class);

        assertFalse(index.deletes());
        assertFalse(index.delete(ID));
    }

    private static ExecutionRecord run(String id, String spec, long second, String flow) {
        return new ExecutionRecord(new ExecutionId(id), spec, "e", ExecutionStatus.RUNNING,
                Instant.ofEpochSecond(second), null, Map.of("flow", flow));
    }

    /** An index that lists {@code runs}, in no order, and {@code updated} as having updates. */
    private static ExecutionIndex listing(List<ExecutionRecord> runs,
            List<ExecutionRecord> updated) {
        return (ExecutionIndex) Proxy.newProxyInstance(ExecutionIndex.class.getClassLoader(),
                new Class<?>[] {ExecutionIndex.class}, (proxy, method, args) -> {
                    if (method.getName().equals("listLabelled")) {
                        return runs;
                    }
                    if (method.getName().equals("listUnleasedWithUpdates")) {
                        return updated;
                    }
                    return InvocationHandler.invokeDefault(proxy, method, args);
                });
    }

    @Test
    void indexDefaultShouldNarrowTheUnleasedExecutionsBeforeTheLimit() {
        ExecutionRecord a = run("a", "v1", 1, "x");
        ExecutionRecord b = run("b", "v2", 1, "y");
        ExecutionRecord c = run("c", "v1", 2, "y");
        ExecutionRecord d = run("d", "v3", 3, "x");
        ExecutionIndex index = listing(List.of(d, b, c, a), List.of(c, b));
        UnleasedQuery all = UnleasedQuery.of(ExecutionStatus.RUNNING, "flow");
        Instant now = Instant.EPOCH;

        assertEquals(List.of(a, b, c, d), index.listUnleased(all, now, 10));
        assertEquals(List.of(a, b), index.listUnleased(all, now, 2));
        assertEquals(List.of(a, c), index.listUnleased(all.ofSpec("v1"), now, 2));
        assertEquals(List.of(b, d), index.listUnleased(all.ofOtherSpecs("v1"), now, 2));
        assertEquals(List.of(b, c), index.listUnleased(all.labelled("y"), now, 2));
        assertEquals(List.of(b, c, d), index.listUnleased(all.following(a), now, 10),
                "b was created with a, and comes after it by its ID");
        assertEquals(List.of(b, c), index.listUnleased(all.havingUpdates(), now, 10));
        assertEquals(List.of(d), index.listUnleased(
                all.labelled("x").ofOtherSpecs("v1").following(b), now, 10));
    }

    @Test
    void unleasedQueryShouldRequireHowItsSpecCompares() {
        assertThrows(NullPointerException.class, () -> new UnleasedQuery(ExecutionStatus.RUNNING,
                "flow", null, "v1", null, false, null));
        assertThrows(NullPointerException.class,
                () -> UnleasedQuery.of(ExecutionStatus.RUNNING, null));
    }
}
