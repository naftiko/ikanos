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

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The state the client side of a capability keeps, such as the access token of a consumed
 * adapter: entries of opaque bytes, keyed by a namespace (the consumed adapter's) and a key, each
 * with an optional expiry, in the store the durability mode opened, so every replica sharing the
 * store shares them.
 *
 * <p>An entry carries a version, drawn anew by each write and never reused, so a
 * {@link #compareAndSet} cannot mistake an entry rewritten since it was read for the one it read.
 * An expired entry is absent: {@link #get} does not return it, and a compare-and-set against
 * {@link #ABSENT} replaces it. Expiries are judged by the store's time, the database's on a
 * shared store, so the replicas' clocks do not matter. {@link #deleteExpired} removes expired
 * entries for good.</p>
 *
 * <p>Values are stored as given: the caller seals them. A lease ({@link #lease}) is an entry of
 * its own, under {@value #LEASE_PREFIX}{@code <name>}, so callers keep their keys out of that
 * prefix.</p>
 */
public interface ClientStateStore {

    /** The version {@link #compareAndSet} expects of an entry that is absent or expired. */
    long ABSENT = 0;

    /** The key prefix of the entries that hold leases. */
    String LEASE_PREFIX = "lease:";

    /** The entry under {@code namespace} and {@code key}, unless it is absent or expired. */
    Optional<ClientEntry> get(String namespace, String key);

    /**
     * Writes an entry, whatever is there.
     *
     * @param ttl how long the entry lives, from now in store time, or {@code null} for ever
     * @return the version of the entry written
     */
    long put(String namespace, String key, byte[] value, Duration ttl);

    /**
     * Writes an entry only if the one there has {@code expectedVersion}, or, for {@link #ABSENT},
     * only if there is none or it expired, atomically: two writers racing from the same version
     * get one success.
     *
     * @param ttl how long the entry lives, from now in store time, or {@code null} for ever
     * @return the version of the entry written, or empty when another write came first
     */
    OptionalLong compareAndSet(String namespace, String key, long expectedVersion, byte[] value,
            Duration ttl);

    /**
     * Deletes an entry only if it still has {@code expectedVersion}. Returns whether it deleted
     * one.
     */
    boolean delete(String namespace, String key, long expectedVersion);

    /**
     * Deletes up to {@code limit} entries that have expired, in store time, and returns how many
     * it deleted. Concurrent callers never fail: an entry rewritten since it expired is kept.
     */
    int deleteExpired(int limit);

    /**
     * The most writes that no caller waits on, such as a cached answer, this store can have in
     * flight at once and still serve the journal beside them, however slow they are: 0 for none.
     * A store that shares a bounded pool of connections with the journal says so here; the engine
     * may set a lower limit of its own, and drops the writes past it.
     */
    default int backgroundWrites() {
        return Integer.MAX_VALUE;
    }

    /**
     * Takes the lease {@code name} for {@code owner}, for {@code leaseFor}, unless another owner
     * holds it; an owner taking a lease it holds extends it. Several replicas racing for a free
     * lease get at most one.
     *
     * @return the lease, or empty when another owner holds it
     */
    default Optional<ClientLease> lease(String namespace, String name, String owner,
            Duration leaseFor) {
        String key = LEASE_PREFIX + name;
        byte[] holder = owner.getBytes(StandardCharsets.UTF_8);
        Optional<ClientEntry> held = get(namespace, key);
        long expected = ABSENT;
        if (held.isPresent()) {
            if (!Arrays.equals(holder, held.get().value())) {
                return Optional.empty();
            }
            expected = held.get().version();
        }
        OptionalLong version = compareAndSet(namespace, key, expected, holder, leaseFor);
        return version.isPresent()
                ? Optional.of(new ClientLease(namespace, name, owner, version.getAsLong()))
                : Optional.empty();
    }

    /**
     * Extends a lease for {@code leaseFor} from now.
     *
     * @return the extended lease, or empty when it was lost: expired and taken, or released
     */
    default Optional<ClientLease> renew(ClientLease lease, Duration leaseFor) {
        OptionalLong version = compareAndSet(lease.namespace(), LEASE_PREFIX + lease.name(),
                lease.version(), lease.owner().getBytes(StandardCharsets.UTF_8), leaseFor);
        return version.isPresent() ? Optional.of(new ClientLease(lease.namespace(), lease.name(),
                lease.owner(), version.getAsLong())) : Optional.empty();
    }

    /** Releases a lease, unless it was lost since. */
    default void release(ClientLease lease) {
        delete(lease.namespace(), LEASE_PREFIX + lease.name(), lease.version());
    }
}
