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
package io.ikanos.durable.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.ikanos.durable.store.ConcurrentAppendException;
import io.ikanos.durable.store.Lease;
import io.ikanos.durable.store.StoreConformanceTest;
import io.ikanos.durable.store.Stores;

/** The H2 store against the store conformance suite, including a real close and reopen. */
class H2StoresTest extends StoreConformanceTest {

    @TempDir
    Path directory;

    private Path file() {
        return directory.resolve("durable");
    }

    @Override
    protected Stores open(Clock clock) {
        return H2StoreProvider.openStores(file(), clock);
    }

    @Override
    protected Stores reopen(Stores stores, Clock clock) {
        stores.close();
        return H2StoreProvider.openStores(file(), clock);
    }

    @Test
    void appendShouldRefuseThePreviousOwnerOnceAnotherTookTheLeaseEvenBeforeItAppended()
            throws ConcurrentAppendException {
        Lease first = stores.queue().acquire(ID, "pod-a", Duration.ofSeconds(30)).orElseThrow();
        stores.journal().append(ID, 0, first.fencingToken(), List.of(entry(1)));
        clock.advance(Duration.ofSeconds(31));
        Lease second = stores.queue().acquire(ID, "pod-b", Duration.ofSeconds(30)).orElseThrow();

        // The stalled owner returns first: the new owner has not appended yet.
        assertThrows(ConcurrentAppendException.class,
                () -> stores.journal().append(ID, 1, first.fencingToken(), List.of(entry(2))));

        stores.journal().append(ID, 1, second.fencingToken(), List.of(entry(2)));
        assertEquals(List.of(entry(1), entry(2)), stores.journal().read(ID));
    }

    @Test
    void appendShouldRefuseThePreviousOwnerOfAnExecutionThatHasNoJournalYet() {
        Lease first = stores.queue().acquire(ID, "pod-a", Duration.ofSeconds(30)).orElseThrow();
        clock.advance(Duration.ofSeconds(31));
        stores.queue().acquire(ID, "pod-b", Duration.ofSeconds(30)).orElseThrow();

        assertThrows(ConcurrentAppendException.class,
                () -> stores.journal().append(ID, 0, first.fencingToken(), List.of(entry(1))));
    }

    @Test
    void updatedAtShouldFollowTheLastStatusChange() {
        stores.index().create(record(ID, NOW));
        assertEquals(NOW, stores.index().updatedAt(ID).orElseThrow());

        stores.index().updateStatus(ID, io.ikanos.durable.store.ExecutionStatus.COMPLETED);

        assertTrue(stores.index().updatedAt(ID).orElseThrow().isAfter(NOW));
        assertTrue(stores.index().updatedAt(OTHER).isEmpty());
    }
}
