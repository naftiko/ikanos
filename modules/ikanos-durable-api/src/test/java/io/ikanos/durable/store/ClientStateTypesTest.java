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
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import io.ikanos.durable.ExecutionId;

/** The client state types and the store default methods, without a backend. */
public class ClientStateTypesTest {

    private static final Duration LEASE_FOR = Duration.ofSeconds(30);

    /** Compare-and-set over a map, enough to drive the lease default methods. */
    private static final class MapStore implements ClientStateStore {
        private final Map<String, ClientEntry> entries = new HashMap<>();
        private long versions;

        @Override
        public Optional<ClientEntry> get(String namespace, String key) {
            return Optional.ofNullable(entries.get(namespace + "|" + key));
        }

        @Override
        public long put(String namespace, String key, byte[] value, Duration ttl) {
            ClientEntry entry = new ClientEntry(value, ++versions, null);
            entries.put(namespace + "|" + key, entry);
            return entry.version();
        }

        @Override
        public OptionalLong compareAndSet(String namespace, String key, long expectedVersion,
                byte[] value, Duration ttl) {
            ClientEntry held = entries.get(namespace + "|" + key);
            long version = held == null ? ABSENT : held.version();
            if (version != expectedVersion) {
                return OptionalLong.empty();
            }
            return OptionalLong.of(put(namespace, key, value, ttl));
        }

        @Override
        public boolean delete(String namespace, String key, long expectedVersion) {
            ClientEntry held = entries.get(namespace + "|" + key);
            if (held == null || held.version() != expectedVersion) {
                return false;
            }
            entries.remove(namespace + "|" + key);
            return true;
        }

        @Override
        public int deleteExpired(int limit) {
            return 0;
        }
    }

    @Test
    void leaseShouldBeTakenByOneOwnerAtATime() {
        MapStore store = new MapStore();

        Optional<ClientLease> lease = store.lease("crm", "refresh", "pod-a", LEASE_FOR);

        assertTrue(lease.isPresent());
        assertEquals("pod-a", lease.get().owner());
        assertTrue(store.lease("crm", "refresh", "pod-b", LEASE_FOR).isEmpty());
        assertArrayEquals("pod-a".getBytes(StandardCharsets.UTF_8),
                store.get("crm", ClientStateStore.LEASE_PREFIX + "refresh").orElseThrow().value());
    }

    @Test
    void leaseShouldBeTakenAgainByItsOwner() {
        MapStore store = new MapStore();
        ClientLease first = store.lease("crm", "refresh", "pod-a", LEASE_FOR).orElseThrow();

        ClientLease again = store.lease("crm", "refresh", "pod-a", LEASE_FOR).orElseThrow();

        assertTrue(again.version() > first.version());
    }

    @Test
    void renewShouldKeepTheLeaseUntilAnotherOwnerTakesIt() {
        MapStore store = new MapStore();
        ClientLease lease = store.lease("crm", "refresh", "pod-a", LEASE_FOR).orElseThrow();

        ClientLease renewed = store.renew(lease, LEASE_FOR).orElseThrow();

        assertEquals(lease.owner(), renewed.owner());
        assertTrue(renewed.version() > lease.version());
        // The older version no longer renews: the lease moved on
        assertTrue(store.renew(lease, LEASE_FOR).isEmpty());
    }

    @Test
    void releaseShouldFreeTheLeaseForAnotherOwner() {
        MapStore store = new MapStore();
        ClientLease lease = store.lease("crm", "refresh", "pod-a", LEASE_FOR).orElseThrow();

        store.release(lease);

        assertTrue(store.lease("crm", "refresh", "pod-b", LEASE_FOR).isPresent());
    }

    @Test
    void clientEntryShouldNotExposeItsValueArray() {
        byte[] value = {1, 2};
        ClientEntry entry = new ClientEntry(value, 3, Instant.EPOCH);
        value[0] = 9;
        entry.value()[1] = 9;

        assertArrayEquals(new byte[] {1, 2}, entry.value());
    }

    @Test
    void clientEntriesShouldCompareTheirValueByContent() {
        ClientEntry entry = new ClientEntry(new byte[] {1}, 3, Instant.EPOCH);

        assertEquals(entry, new ClientEntry(new byte[] {1}, 3, Instant.EPOCH));
        assertEquals(entry.hashCode(), new ClientEntry(new byte[] {1}, 3, Instant.EPOCH).hashCode());
        assertNotEquals(entry, new ClientEntry(new byte[] {2}, 3, Instant.EPOCH));
        assertNotEquals(entry, new ClientEntry(new byte[] {1}, 4, Instant.EPOCH));
        assertNotEquals(entry, new ClientEntry(new byte[] {1}, 3, null));
        assertNotEquals(entry, "entry");
    }

    @Test
    void clientEntryShouldNeverPrintItsValue() {
        ClientEntry entry = new ClientEntry("secret".getBytes(StandardCharsets.UTF_8), 3, null);

        assertFalse(entry.toString().contains("secret"));
        assertTrue(entry.toString().contains("version=3"));
    }

    @Test
    void clientEntryAndLeaseShouldRequireTheirFields() {
        assertThrows(NullPointerException.class, () -> new ClientEntry(null, 1, null));
        assertThrows(NullPointerException.class, () -> new ClientLease(null, "n", "o", 1));
        assertThrows(NullPointerException.class, () -> new ClientLease("ns", null, "o", 1));
        assertThrows(NullPointerException.class, () -> new ClientLease("ns", "n", null, 1));
    }

    /** A store of the given type whose only behaviour is its default methods. */
    private static <T> T defaultsOnly(Class<T> type) {
        InvocationHandler handler = (proxy, method, args) -> {
            if (method.isDefault()) {
                return InvocationHandler.invokeDefault(proxy, method, args);
            }
            throw new UnsupportedOperationException(method.getName());
        };
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                handler));
    }

    @Test
    void storesWithoutRetentionSupportShouldDeleteNothing() {
        ExecutionId id = new ExecutionId("exec-1");
        ExecutionIndex index = defaultsOnly(ExecutionIndex.class);

        assertTrue(index.listEnded(Duration.ofDays(1), 10).isEmpty());
        assertFalse(index.deleteEnded(id, Duration.ofDays(1)));
        defaultsOnly(SignalInbox.class).deleteAll(id);
        defaultsOnly(WorkQueue.class).forget(id);
    }

    @Test
    void storesShouldRunTheirCloseAction() {
        AtomicBoolean closed = new AtomicBoolean();
        Stores stores = new Stores(defaultsOnly(JournalStore.class),
                defaultsOnly(ExecutionIndex.class), defaultsOnly(WorkQueue.class),
                defaultsOnly(SignalInbox.class), defaultsOnly(BlobStore.class), new MapStore(),
                () -> closed.set(true));

        stores.close();

        assertTrue(closed.get());
        // Without a close action, closing does nothing
        new Stores(stores.journal(), stores.index(), stores.queue(), stores.inbox(),
                stores.blobs(), stores.clients()).close();
    }

    @Test
    void storesShouldRequireAClientStateStore() {
        assertThrows(NullPointerException.class, () -> new Stores(defaultsOnly(JournalStore.class),
                defaultsOnly(ExecutionIndex.class), defaultsOnly(WorkQueue.class),
                defaultsOnly(SignalInbox.class), defaultsOnly(BlobStore.class), null));
    }

    @Test
    void storeFeaturesShouldIncludeShared() {
        assertEquals(StoreFeature.SHARED, StoreFeature.valueOf("SHARED"));
        assertEquals(4, StoreFeature.values().length);
    }
}
