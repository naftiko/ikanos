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
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import io.ikanos.durable.store.ClientEntry;
import io.ikanos.durable.store.ClientStateStore;

/** Client state in process memory; entries expire on the given clock. */
final class MemoryClientStateStore implements ClientStateStore {

    private record Key(String namespace, String key) {
    }

    private final Clock clock;
    private final Map<Key, ClientEntry> entries = new HashMap<>();
    /** The last version drawn: versions grow, so none is ever reused. */
    private long versions;

    MemoryClientStateStore(Clock clock) {
        this.clock = clock;
    }

    @Override
    public synchronized Optional<ClientEntry> get(String namespace, String key) {
        ClientEntry entry = entries.get(new Key(namespace, key));
        return live(entry, clock.instant()) ? Optional.of(entry) : Optional.empty();
    }

    @Override
    public synchronized long put(String namespace, String key, byte[] value, Duration ttl) {
        return write(new Key(namespace, key), value, ttl);
    }

    @Override
    public synchronized OptionalLong compareAndSet(String namespace, String key,
            long expectedVersion, byte[] value, Duration ttl) {
        Key id = new Key(namespace, key);
        ClientEntry current = entries.get(id);
        long found = live(current, clock.instant()) ? current.version() : ABSENT;
        if (found != expectedVersion) {
            return OptionalLong.empty();
        }
        return OptionalLong.of(write(id, value, ttl));
    }

    @Override
    public synchronized boolean delete(String namespace, String key, long expectedVersion) {
        Key id = new Key(namespace, key);
        ClientEntry current = entries.get(id);
        if (current == null || current.version() != expectedVersion) {
            return false;
        }
        entries.remove(id);
        return true;
    }

    @Override
    public synchronized int deleteExpired(int limit) {
        Instant now = clock.instant();
        int deleted = 0;
        for (Iterator<ClientEntry> it = entries.values().iterator(); it.hasNext()
                && deleted < limit;) {
            if (!live(it.next(), now)) {
                it.remove();
                deleted++;
            }
        }
        return deleted;
    }

    private long write(Key id, byte[] value, Duration ttl) {
        long version = ++versions;
        entries.put(id, new ClientEntry(value, version,
                ttl == null ? null : clock.instant().plus(ttl)));
        return version;
    }

    /** An entry lives strictly before its expiry. */
    private static boolean live(ClientEntry entry, Instant now) {
        return entry != null && (entry.expiresAt() == null || entry.expiresAt().isAfter(now));
    }
}
