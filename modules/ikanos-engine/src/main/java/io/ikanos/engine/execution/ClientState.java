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

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.crypto.SecretKey;
import io.ikanos.Capability;
import io.ikanos.durable.store.ClientEntry;
import io.ikanos.durable.store.ClientLease;
import io.ikanos.durable.store.ClientStateStore;
import io.ikanos.engine.util.AesGcm;
import io.ikanos.spec.exposes.control.DurabilitySpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * What one consumed adapter keeps in the durability store ({@link ClientStateStore}), such as its
 * access token: JSON values under the adapter's namespace, sealed with AES-GCM under the
 * capability's sealing key and bound to the namespace and the key, so the store never holds them
 * in clear and an entry cannot be opened under another namespace or key.
 *
 * <p>There is none under durability {@code none} ({@link #of} returns {@code null}): the adapter
 * then keeps its state in its own fields, as it always did.</p>
 *
 * <p>A read goes through a short in-process cache ({@link #CACHE_TTL}), so a busy adapter does not
 * read the store on every call; {@link #readFresh} skips it, for a decision that must see what
 * another replica wrote, such as whether a refresh is still needed. An entry that cannot be opened
 * (sealed under another key) reads as absent. The store failing never fails the caller: a read
 * finds nothing, a write is lost and a lease is granted locally, so the adapter carries on as under
 * {@code none}, and a warning says so.</p>
 */
public final class ClientState {

    /** How long a read is answered from the in-process cache. */
    static final Duration CACHE_TTL = Duration.ofSeconds(2);

    /** How long the store is left alone after a failure. */
    static final Duration PAUSE = Duration.ofSeconds(10);

    /** The most reads kept in the cache at once. */
    static final int MAX_CACHED = 256;

    /**
     * The largest sealed entry kept in the cache: a larger one, such as a cached answer, is read
     * from the store each time, so the cache holds at most {@link #MAX_CACHED} times this.
     */
    static final int MAX_CACHED_BYTES = 64 * 1024;

    private static final Logger LOGGER = Logger.getLogger(ClientState.class.getName());
    private static final ObjectMapper JSON = IkanosMappers.json();
    /**
     * The most writes {@link #writeLater} has in flight at once, in this process: past it a
     * write is dropped (it is best effort), so a slow store never piles up memory, and these
     * writes hold at most this many connections: well under the PostgreSQL pool's default 10,
     * leaving the rest to the journal.
     */
    static final int MAX_WRITES_IN_FLIGHT = 4;

    private static final java.util.concurrent.Semaphore WRITES =
            new java.util.concurrent.Semaphore(MAX_WRITES_IN_FLIGHT);

    /** Where {@link #writeLater} writes: a virtual thread per write. */
    private static final Executor WRITER = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("ikanos-client-state-write-", 0).factory());

    /** An entry read: its value and the version a compare-and-set presents. */
    public record Entry(JsonNode value, long version) {
    }

    /** A read kept: the entry, or {@code null} for absent, and when it was read. */
    private record Cached(Entry entry, long readAt) {
    }

    private final ClientStateStore store;
    private final String namespace;
    private final SecretKey key;
    private final String owner;
    private final Clock clock;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    /** Whether the last store operation failed, so a failing store warns once. */
    private final AtomicBoolean failing = new AtomicBoolean();
    /**
     * When the store may be tried again ({@link System#nanoTime()}), after a failure, or 0: until
     * then every operation answers as the failing store would, at once, so a database that cannot
     * be reached does not cost each call its connection timeout.
     */
    private volatile long pausedUntil;
    /** How long a failing store is left alone. */
    private final Duration pause;

    ClientState(ClientStateStore store, String namespace, SecretKey key, String owner,
            Clock clock) {
        this(store, namespace, key, owner, clock, PAUSE);
    }

    ClientState(ClientStateStore store, String namespace, SecretKey key, String owner,
            Clock clock, Duration pause) {
        this.pause = Objects.requireNonNull(pause, "pause");
        this.store = Objects.requireNonNull(store, "store");
        this.namespace = Objects.requireNonNull(namespace, "namespace");
        this.key = Objects.requireNonNull(key, "key");
        this.owner = Objects.requireNonNull(owner, "owner");
        this.clock = clock;
    }

    /**
     * The state of the consumed adapter {@code namespace}, or {@code null} when the capability's
     * durability is {@code none}, or there is no capability.
     */
    public static ClientState of(Capability capability, String namespace) {
        return of(capability, namespace, true);
    }

    /**
     * As {@link #of}, but {@code null} under {@code memory} too: for what is large and only worth
     * keeping when it outlives the process or is shared (answers, reads, listings), since the
     * {@code memory} store is unbounded and the caller's own in-process copy is bounded.
     */
    public static ClientState outOfProcess(Capability capability, String namespace) {
        return of(capability, namespace, false);
    }

    private static ClientState of(Capability capability, String namespace, boolean inMemory) {
        if (capability == null || namespace == null) {
            return null;
        }
        Durability durability = capability.getDurability();
        if (durability == null || durability.clients() == null
                || (!inMemory && DurabilitySpec.MODE_MEMORY.equals(durability.mode()))) {
            return null;
        }
        return new ClientState(durability.clients(), namespace, capability.getSealingKey(),
                durability.owner(), Clock.systemUTC(), PAUSE);
    }

    /**
     * The state of the consumed adapter {@code namespace} in {@code store}, sealed under
     * {@code key}, its leases held as {@code owner}: what {@link #of} builds from a capability,
     * for the tests of the adapters that keep state.
     */
    public static ClientState over(ClientStateStore store, String namespace, SecretKey key,
            String owner) {
        return over(store, namespace, key, owner, PAUSE);
    }

    /**
     * {@link #over(ClientStateStore, String, SecretKey, String)}, leaving a failing store alone
     * for {@code pause} rather than {@link #PAUSE}: for tests that need the store again at once.
     */
    public static ClientState over(ClientStateStore store, String namespace, SecretKey key,
            String owner, Duration pause) {
        return new ClientState(store, namespace, key, owner, Clock.systemUTC(), pause);
    }

    /**
     * A store key naming {@code value}: an HMAC-SHA256 under the sealing key, in hex, as keys are
     * stored in clear and a value (a URI, a caller and their arguments) may be guessable.
     */
    public String keyDigest(String value) {
        return io.ikanos.engine.util.Digests.hmacSha256Hex(key, "client-state-key\n" + value);
    }

    /** The consumed adapter's namespace. */
    public String namespace() {
        return namespace;
    }

    /** The entry under {@code key}, from the cache when it was read less than a moment ago. */
    public Optional<Entry> read(String key) {
        Cached cached = cache.get(key);
        if (cached != null && clock.millis() - cached.readAt() < CACHE_TTL.toMillis()) {
            return Optional.ofNullable(cached.entry());
        }
        return readFresh(key);
    }

    /** The entry under {@code key}, read from the store. */
    public Optional<Entry> readFresh(String key) {
        if (paused()) {
            return Optional.empty();
        }
        Entry entry;
        int size;
        try {
            Optional<ClientEntry> found = store.get(namespace, key);
            entry = found.map(stored -> open(key, stored.value(), stored.version()))
                    .orElse(null);
            size = found.map(stored -> stored.value().length).orElse(0);
            succeeded();
        } catch (RuntimeException e) {
            failed("read", e);
            return Optional.empty();
        }
        remember(key, entry, size);
        return Optional.ofNullable(entry);
    }

    /**
     * Writes {@code value} under {@code key}, whatever is there.
     *
     * @param ttl how long it lives, or {@code null} for ever
     * @return whether the store kept it
     */
    public boolean write(String key, JsonNode value, Duration ttl) {
        if (paused()) {
            cache.remove(key);
            return false;
        }
        try {
            byte[] sealed = seal(key, value);
            long version = store.put(namespace, key, sealed, ttl);
            succeeded();
            remember(key, new Entry(value, version), sealed.length);
            return true;
        } catch (RuntimeException e) {
            failed("write", e);
            cache.remove(key);
            return false;
        }
    }

    /**
     * Writes {@code value} under {@code key} as {@link #write} does, off the caller's thread: for
     * what a call keeps for later calls, such as a listing or an answer, which the call itself
     * has no reason to wait on the store for. Dropped, as a failed write is, when
     * {@link #MAX_WRITES_IN_FLIGHT} writes are already in flight.
     *
     * @param ttl how long it lives, or {@code null} for ever
     * @return the write, completed with whether the store kept it
     */
    public CompletableFuture<Boolean> writeLater(String key, JsonNode value, Duration ttl) {
        if (!WRITES.tryAcquire()) {
            cache.remove(key);
            return CompletableFuture.completedFuture(false);
        }
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return write(key, value, ttl);
                } finally {
                    WRITES.release();
                }
            }, WRITER);
        } catch (RuntimeException e) {
            WRITES.release();
            throw e;
        }
    }

    /**
     * Writes {@code value} under {@code key} only if the entry there still has
     * {@code expectedVersion}, or, for {@link ClientStateStore#ABSENT}, if there is none.
     *
     * @return whether it wrote
     */
    public boolean compareAndSet(String key, long expectedVersion, JsonNode value,
            Duration ttl) {
        if (paused()) {
            cache.remove(key);
            return false;
        }
        try {
            byte[] sealed = seal(key, value);
            OptionalLong version = store.compareAndSet(namespace, key, expectedVersion,
                    sealed, ttl);
            succeeded();
            if (version.isPresent()) {
                remember(key, new Entry(value, version.getAsLong()), sealed.length);
                return true;
            }
            cache.remove(key);
            return false;
        } catch (RuntimeException e) {
            failed("write", e);
            cache.remove(key);
            return false;
        }
    }

    /** Deletes the entry under {@code key}, whatever its version. */
    public void delete(String key) {
        cache.remove(key);
        if (paused()) {
            return;
        }
        try {
            store.get(namespace, key)
                    .ifPresent(found -> store.delete(namespace, key, found.version()));
            succeeded();
        } catch (RuntimeException e) {
            failed("delete", e);
        }
    }

    /**
     * Takes the lease {@code name} of this adapter for this process, unless another replica holds
     * it. Renewed every third of {@code leaseFor} while held, so work that outlasts it keeps it,
     * and released by {@link Lease#close()}.
     *
     * @return the lease, or {@code null} when another replica holds it; a lease granted locally
     *         when the store fails, so the work goes on as under {@code none}
     */
    public Lease tryLease(String name, Duration leaseFor) {
        if (paused()) {
            return new Lease(null, leaseFor);
        }
        try {
            Optional<ClientLease> lease = store.lease(namespace, name, owner, leaseFor);
            succeeded();
            return lease.map(held -> new Lease(held, leaseFor)).orElse(null);
        } catch (RuntimeException e) {
            failed("lease", e);
            return new Lease(null, leaseFor);
        }
    }

    /** A lease of this adapter, released when closed. */
    public final class Lease implements AutoCloseable {

        /** The lease as last renewed, written by the renewer only. */
        private volatile ClientLease lease;
        // Counted down on close: never an interrupt, which could land inside the store's I/O
        private final CountDownLatch closed = new CountDownLatch(1);
        private final Thread renewer;

        private Lease(ClientLease lease, Duration leaseFor) {
            this.lease = lease;
            this.renewer = lease == null ? null
                    : Thread.ofVirtual().name("ikanos-client-lease").start(() -> renew(leaseFor));
        }

        /**
         * Extends the lease every third of {@code leaseFor} until lost or closed, and releases it
         * once closed: one thread both renews and releases, so a renewal still in flight when the
         * lease is closed is never left holding it.
         */
        private void renew(Duration leaseFor) {
            long every = Math.max(1, leaseFor.toMillis() / 3);
            while (true) {
                try {
                    if (closed.await(every, TimeUnit.MILLISECONDS)) {
                        release();
                        return;
                    }
                } catch (InterruptedException e) {
                    release();
                    return;
                }
                try {
                    Optional<ClientLease> renewed = store.renew(lease, leaseFor);
                    if (renewed.isEmpty()) {
                        return;
                    }
                    lease = renewed.get();
                } catch (RuntimeException e) {
                    // Retried at the next period; the lease expires on its own if the store stays down.
                    failed("lease renewal", e, false);
                }
            }
        }

        private void release() {
            try {
                store.release(lease);
            } catch (RuntimeException e) {
                // Expires on its own.
                failed("lease release", e, false);
            }
        }

        /** Releases the lease, waiting a moment for the store to confirm it. */
        @Override
        public void close() {
            closed.countDown();
            if (renewer == null) {
                return;
            }
            try {
                renewer.join(1_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void remember(String key, Entry entry, int size) {
        if (size > MAX_CACHED_BYTES) {
            cache.remove(key);
            return;
        }
        if (cache.size() >= MAX_CACHED && !cache.containsKey(key)) {
            cache.clear();
        }
        cache.put(key, new Cached(entry, clock.millis()));
    }

    private byte[] seal(String key, JsonNode value) {
        return AesGcm.seal(this.key, aad(key), JSON.writeValueAsBytes(value));
    }

    /** The entry opened, or {@code null} when it cannot be: sealed under another key. */
    private Entry open(String key, byte[] sealed, long version) {
        try {
            return new Entry(JSON.readTree(AesGcm.open(this.key, aad(key), sealed, 0)), version);
        } catch (GeneralSecurityException | JacksonException e) {
            // Names the entry only: never a value.
            LOGGER.fine("client state '" + namespace + "': the stored entry '" + key + "' cannot be "
                    + "opened with this sealing key, and reads as absent");
            return null;
        }
    }

    private byte[] aad(String key) {
        return ("ikanos client state\n" + namespace + "\n" + key)
                .getBytes(StandardCharsets.UTF_8);
    }

    private void succeeded() {
        failing.set(false);
    }

    private boolean paused() {
        long until = pausedUntil;
        return until != 0 && System.nanoTime() - until < 0;
    }

    private void failed(String operation, RuntimeException e) {
        failed(operation, e, true);
    }

    /**
     * @param pause whether to leave the store alone for {@link #PAUSE}: not for the background
     *        renewal and release of a lease, which no caller waits on
     */
    private void failed(String operation, RuntimeException e, boolean pause) {
        // The class only: a driver message may quote a value or the store's URL.
        if (pause && !this.pause.isZero()) {
            long until = System.nanoTime() + this.pause.toNanos();
            pausedUntil = until == 0 ? 1 : until;
        }
        Level level = failing.getAndSet(true) ? Level.FINE : Level.WARNING;
        LOGGER.log(level, "client state '" + namespace + "': the durability store failed a "
                + operation + " (" + e.getClass().getSimpleName() + "); this replica carries on "
                + "without it, with what it keeps in memory if anything");
    }
}
