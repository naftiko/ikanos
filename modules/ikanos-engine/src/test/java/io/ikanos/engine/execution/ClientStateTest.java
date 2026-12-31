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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import io.ikanos.durable.store.ClientEntry;
import io.ikanos.durable.store.ClientStateStore;
import io.ikanos.durable.store.Stores;
import io.ikanos.durable.store.memory.MemoryStoreProvider;
import io.ikanos.engine.exposes.mcp.McpRequestState;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;

/** Unit tests of {@link ClientState}: sealed, cached, and never failing its caller. */
class ClientStateTest {

    private final Stores stores = MemoryStoreProvider.openStores(Clock.systemUTC());
    private final SecretKey key = McpRequestState.randomKey();
    private final ClientState crm = ClientState.over(stores.clients(), "crm", key, "pod-a");

    @AfterEach
    void closeStores() {
        stores.close();
    }

    private static JsonNode json(String text) {
        return IkanosMappers.json().readTree(text);
    }

    @Test
    void readShouldGiveBackWhatWasWritten() {
        crm.write("token", json("{\"accessToken\":\"tok-1\"}"), Duration.ofMinutes(5));

        assertEquals("tok-1", crm.readFresh("token").orElseThrow().value().path("accessToken")
                .asString());
    }

    @Test
    void storeShouldHoldTheEntrySealed() {
        crm.write("token", json("{\"accessToken\":\"tok-1\"}"), null);

        byte[] stored = stores.clients().get("crm", "token").orElseThrow().value();
        assertFalse(new String(stored, StandardCharsets.ISO_8859_1).contains("tok-1"));
    }

    @Test
    void entryShouldNotOpenUnderAnotherNamespaceOrKey() {
        crm.write("token", json("{\"accessToken\":\"tok-1\"}"), null);
        byte[] stored = stores.clients().get("crm", "token").orElseThrow().value();
        stores.clients().put("billing", "token", stored, null);
        stores.clients().put("crm", "other", stored, null);

        assertTrue(ClientState.over(stores.clients(), "billing", key, "pod-a").readFresh("token")
                .isEmpty());
        assertTrue(crm.readFresh("other").isEmpty());
    }

    @Test
    void entryShouldNotOpenUnderAnotherSealingKey() {
        crm.write("token", json("{\"accessToken\":\"tok-1\"}"), null);

        assertTrue(ClientState.over(stores.clients(), "crm", McpRequestState.randomKey(),
                "pod-a").readFresh("token").isEmpty());
    }

    @Test
    void readShouldAnswerFromTheCacheForAMoment() {
        // A clock that does not move: the cache lasts 2 s, however slow the machine
        ClientState crm = new ClientState(stores.clients(), "crm", key, "pod-a",
                Clock.fixed(java.time.Instant.parse("2026-12-22T08:00:00Z"),
                        java.time.ZoneOffset.UTC));
        crm.write("token", json("{\"v\":1}"), null);
        ClientState other = ClientState.over(stores.clients(), "crm", key, "pod-b");
        other.write("token", json("{\"v\":2}"), null);

        assertEquals(1, crm.read("token").orElseThrow().value().path("v").asInt());
        assertEquals(2, crm.readFresh("token").orElseThrow().value().path("v").asInt());
    }

    @Test
    void readShouldNotKeepALargeEntryInTheCache() {
        ClientState crm = new ClientState(stores.clients(), "crm", key, "pod-a",
                Clock.fixed(java.time.Instant.parse("2026-12-22T08:00:00Z"),
                        java.time.ZoneOffset.UTC));
        String large = "x".repeat(ClientState.MAX_CACHED_BYTES);
        crm.write("answer", json("{\"v\":1,\"pad\":\"" + large + "\"}"), null);
        ClientState other = ClientState.over(stores.clients(), "crm", key, "pod-b");
        other.write("answer", json("{\"v\":2,\"pad\":\"" + large + "\"}"), null);

        // Too large to keep: read from the store, even within the moment
        assertEquals(2, crm.read("answer").orElseThrow().value().path("v").asInt());
        other.write("answer", json("{\"v\":3,\"pad\":\"" + large + "\"}"), null);
        assertEquals(3, crm.read("answer").orElseThrow().value().path("v").asInt());
    }

    @Test
    void compareAndSetShouldWriteFromTheVersionRead() {
        assertTrue(crm.compareAndSet("token", ClientStateStore.ABSENT, json("{\"v\":1}"), null));
        long version = crm.readFresh("token").orElseThrow().version();

        assertFalse(crm.compareAndSet("token", ClientStateStore.ABSENT, json("{\"v\":2}"),
                null));
        assertTrue(crm.compareAndSet("token", version, json("{\"v\":3}"), null));
        assertEquals(3, crm.readFresh("token").orElseThrow().value().path("v").asInt());
    }

    @Test
    void deleteShouldRemoveTheEntry() {
        crm.write("token", json("{\"v\":1}"), null);

        crm.delete("token");

        assertTrue(crm.read("token").isEmpty());
    }

    @Test
    void leaseShouldBeHeldByOneReplicaUntilReleased() {
        ClientState other = ClientState.over(stores.clients(), "crm", key, "pod-b");
        ClientState.Lease held = crm.tryLease("refresh", Duration.ofSeconds(30));

        assertNotNull(held);
        assertNull(other.tryLease("refresh", Duration.ofSeconds(30)));
        held.close();
        assertNotNull(other.tryLease("refresh", Duration.ofSeconds(30)));
    }

    @Test
    void leaseShouldStayHeldWhenTheWorkOutlastsItsDuration() throws InterruptedException {
        ClientState other = ClientState.over(stores.clients(), "crm", key, "pod-b");
        ClientState.Lease held = crm.tryLease("refresh", Duration.ofSeconds(2));

        // Two lease durations later, the holder renewed it about every 670 ms
        Thread.sleep(5_000);

        assertNull(other.tryLease("refresh", Duration.ofSeconds(2)));
        held.close();
        assertNotNull(other.tryLease("refresh", Duration.ofSeconds(2)));
    }

    @Test
    void failingStoreShouldNeverFailTheCaller() {
        ClientState failing = ClientState.over(new FailingStore(), "crm", key, "pod-a");

        failing.write("token", json("{\"v\":1}"), null);

        assertTrue(failing.read("token").isEmpty());
        assertFalse(failing.compareAndSet("token", ClientStateStore.ABSENT, json("{}"), null));
        ClientState.Lease local = failing.tryLease("refresh", Duration.ofSeconds(30));
        assertNotNull(local, "the work goes on locally");
        local.close();
    }

    @Test
    void failingStoreShouldBeLeftAloneForAMomentWhenItFailed() {
        FailingStore store = new FailingStore();
        ClientState failing = ClientState.over(store, "crm", key, "pod-a");

        failing.readFresh("token");
        failing.write("token", json("{\"v\":1}"), null);
        failing.compareAndSet("token", ClientStateStore.ABSENT, json("{}"), null);
        failing.tryLease("refresh", Duration.ofSeconds(30)).close();

        // One failure, then nothing reaches the store until the pause ends
        assertEquals(1, store.calls.get());
    }

    @Test
    void lookUpShouldTellNothingStoredFromNoAnswer() {
        ClientState failing = ClientState.over(new FailingStore(), "crm", key, "pod-a");

        assertFalse(failing.lookUp("token", false).answered());
        assertFalse(failing.swap("token", ClientStateStore.ABSENT, json("{}"), null, false)
                .answered());
        assertTrue(crm.lookUp("token", false).answered());
        assertEquals(ClientStateStore.ABSENT, crm.lookUp("token", false).version());
        crm.write("token", json("{\"v\":1}"), null);
        ClientState.Lookup sealed = ClientState.over(stores.clients(), "crm",
                McpRequestState.randomKey(), "pod-b").lookUp("token", false);
        assertTrue(sealed.answered());
        assertTrue(sealed.unreadable());
    }

    @Test
    void oneReadShouldTestAFailingStoreWhileNoCallerWaitsForIt() throws Exception {
        FailingStore store = new FailingStore();
        ClientState failing = ClientState.over(store, "crm", key, "pod-a",
                Duration.ofMillis(200));
        failing.readFresh("token");
        // From now on it takes 2 s to fail, as a connection that times out
        store.delayMs = 2_000;
        Thread.sleep(300);

        long start = System.nanoTime();
        List<Thread> callers = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            callers.add(Thread.ofVirtual().start(() -> failing.readFresh("token")));
        }
        for (Thread caller : callers) {
            caller.join();
        }

        assertTrue(System.nanoTime() - start < 1_500_000_000L, "no caller waits for the store");
        assertEquals(2, store.calls.get(), "the first failure, then one test");
    }

    @Test
    void storeShouldBeUsedAgainOnceItAnswers() throws Exception {
        FailingStore store = new FailingStore();
        ClientState failing = ClientState.over(store, "crm", key, "pod-a",
                Duration.ofMillis(100));
        failing.readFresh("token");
        store.up = stores.clients();
        crm.write("token", json("{\"v\":1}"), null);

        // The test of the store may take longer than a call waits for it, on a slow machine
        boolean found = false;
        for (int i = 0; i < 200 && !found; i++) {
            Thread.sleep(50);
            found = failing.readFresh("token").isPresent();
        }
        assertTrue(found);
        assertTrue(failing.tryLease("refresh", Duration.ofSeconds(10)).confirmed());
    }

    @Test
    void leaseShouldNotBeHeldWhenTheStoreDidNotGrantIt() {
        ClientState.Lease local = ClientState.over(new FailingStore(), "crm", key, "pod-a")
                .tryLease("refresh", Duration.ofSeconds(10));

        assertFalse(local.confirmed());
        assertFalse(local.held());
    }

    @Test
    void leaseShouldNoLongerBeHeldOnceItExpiredWithoutARenewal() throws Exception {
        FailingStore store = new FailingStore();
        store.up = stores.clients();
        ClientState.Lease lease = ClientState.over(store, "crm", key, "pod-a")
                .tryLease("refresh", Duration.ofSeconds(1));
        assertTrue(lease.held());
        store.up = null;
        Thread.sleep(1_200);

        assertTrue(lease.confirmed());
        assertFalse(lease.held());
        lease.close();
    }

    @Test
    void leaseThatExpiredShouldBeTakenBackButNoLongerCountAsHeld() throws Exception {
        FailingStore store = new FailingStore();
        store.up = stores.clients();
        ClientState.Lease lease = ClientState.over(store, "crm", key, "pod-a")
                .tryLease("refresh", Duration.ofSeconds(3));
        store.up = null;
        Thread.sleep(3_500);
        ClientState other = ClientState.over(stores.clients(), "crm", key, "pod-b");
        store.up = stores.clients();
        boolean takenBack = false;
        for (int i = 0; i < 200 && !takenBack; i++) {
            Thread.sleep(50);
            takenBack = stores.clients().get("crm", "lease:refresh").isPresent();
        }

        assertTrue(takenBack);
        assertNull(other.tryLease("refresh", Duration.ofSeconds(3)));
        assertFalse(lease.held(), "another replica may have had it in between");
        lease.close();
        assertNotNull(other.tryLease("refresh", Duration.ofSeconds(3)));
    }

    @Test
    void interruptedCallerShouldNotMakeTheStoreCountAsFailing() {
        FailingStore store = new FailingStore();
        ClientState failing = ClientState.over(store, "crm", key, "pod-a");
        Thread.currentThread().interrupt();
        failing.readFresh("token");
        assertTrue(Thread.interrupted());

        assertFalse(failing.isFailing());
    }

    /** A store whose every operation fails, as a database that cannot be reached. */
    @Test
    void writeLaterShouldDropAWriteWhenTooManyAreInFlight() throws Exception {
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        ClientStateStore memory = stores.clients();
        ClientStateStore slow = new FailingStore() {
            @Override
            public long put(String namespace, String key, byte[] value, Duration ttl) {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return memory.put(namespace, key, value, ttl);
            }
        };
        ClientState state = ClientState.over(slow, "crm", key, "pod-a");
        java.util.List<java.util.concurrent.CompletableFuture<Boolean>> writes =
                new java.util.ArrayList<>();
        for (int i = 0; i < ClientState.MAX_WRITES_IN_FLIGHT; i++) {
            writes.add(state.writeLater("k" + i, json("{}"), Duration.ofMinutes(1)));
        }

        boolean dropped = !state.writeLater("over", json("{}"), Duration.ofMinutes(1))
                .get(5, java.util.concurrent.TimeUnit.SECONDS);
        release.countDown();
        // The limit is per process, and other tests may hold part of it: only the drop counts
        for (java.util.concurrent.CompletableFuture<Boolean> write : writes) {
            write.get(5, java.util.concurrent.TimeUnit.SECONDS);
        }

        assertTrue(dropped);
    }

    private static class FailingStore implements ClientStateStore {

        private final java.util.concurrent.atomic.AtomicInteger calls =
                new java.util.concurrent.atomic.AtomicInteger();
        /** How long an operation takes to fail. */
        private volatile long delayMs;
        /** The store that answers instead, once it is back. */
        private volatile ClientStateStore up;

        private ClientStateStore reach() {
            calls.incrementAndGet();
            if (up != null) {
                return up;
            }
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("unreachable");
        }

        @Override
        public Optional<ClientEntry> get(String namespace, String key) {
            return reach().get(namespace, key);
        }

        @Override
        public long put(String namespace, String key, byte[] value, Duration ttl) {
            return reach().put(namespace, key, value, ttl);
        }

        @Override
        public OptionalLong compareAndSet(String namespace, String key, long expectedVersion,
                byte[] value, Duration ttl) {
            return reach().compareAndSet(namespace, key, expectedVersion, value, ttl);
        }

        @Override
        public boolean delete(String namespace, String key, long expectedVersion) {
            return reach().delete(namespace, key, expectedVersion);
        }

        @Override
        public int deleteExpired(int limit) {
            return reach().deleteExpired(limit);
        }
    }
}
