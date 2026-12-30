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
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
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
 * {@code none}, and a warning says so. A caller for which going on would be wrong, such as the
 * refresh of a rotating token, tells the two apart: {@link #lookUp} and {@link #swap} say whether
 * the store answered, and {@link Lease#confirmed()} whether the store granted the lease.</p>
 *
 * <p>After a failure the store is left alone for {@link #PAUSE}, then one background read tests it
 * ({@link #skip}), or a write of {@link #writeLater} itself, on its own thread: a store that cannot be reached costs a wait to the operations under way when it
 * goes, never again to the ones after.</p>
 */
public final class ClientState {

    /** How long a read is answered from the in-process cache. */
    static final Duration CACHE_TTL = Duration.ofSeconds(2);

    /** How long the store is left alone after a failure, before an operation tests it. */
    static final Duration PAUSE = Duration.ofSeconds(3);

    /**
     * How long the operation that starts the test of a failing store waits for it: a store that is
     * back answers within it, so that operation goes on, and one that is not costs no more.
     */
    static final Duration PROBE_WAIT = Duration.ofMillis(250);

    /** The key the test reads; never written. */
    private static final String PROBE_KEY = "probe";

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
     * The most writes {@link #writeLater} has in flight at once on a store, which may take fewer
     * ({@link ClientStateStore#backgroundWrites()}): past it a write is dropped (it is best
     * effort), so a slow store never piles up memory, and these writes leave connections to the
     * journal whatever the size of the store's pool.
     */
    static final int MAX_WRITES_IN_FLIGHT = 4;

    /** The writes each open store still takes: shared by its adapters, never by two stores. */
    private static final Map<ClientStateStore, Semaphore> WRITES =
            Collections.synchronizedMap(new WeakHashMap<>());

    /** Where {@link #writeLater} writes: a virtual thread per write. */
    private static final Executor WRITER = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("ikanos-client-state-write-", 0).factory());

    /** An entry read: its value and the version a compare-and-set presents. */
    public record Entry(JsonNode value, long version) {
    }

    /**
     * What the store said of a key: whether it answered at all, then the value there, or
     * {@code null} when there is none or it cannot be opened, and the version a {@link #swap}
     * presents ({@link ClientStateStore#ABSENT} when there is no entry).
     */
    public record Lookup(boolean answered, JsonNode value, long version) {

        private static final Lookup UNANSWERED = new Lookup(false, null, ClientStateStore.ABSENT);

        /** Whether an entry is there that this sealing key does not open. */
        public boolean unreadable() {
            return value == null && version != ClientStateStore.ABSENT;
        }
    }

    /**
     * What came of a {@link #swap}: whether the store answered, then the version written, or empty
     * when another write came first. Unanswered, the write may still have happened.
     */
    public record Swap(boolean answered, OptionalLong version) {

        private static final Swap UNANSWERED = new Swap(false, OptionalLong.empty());
    }

    /** A read kept: the entry, or {@code null} for absent, and when it was read. */
    private record Cached(Entry entry, long readAt) {
    }

    private final ClientStateStore store;
    /** The writes {@link #writeLater} may still start on {@link #store}. */
    private final Semaphore writes;
    private final String namespace;
    private final SecretKey key;
    private final String owner;
    private final Clock clock;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    /** The last lease taken under each name: the only one of this process that may take it back. */
    private final Map<String, Lease> leases = new ConcurrentHashMap<>();
    /** Whether the last store operation failed, so a failing store warns once. */
    private final AtomicBoolean failing = new AtomicBoolean();
    /** While {@link #failing}: when the store may be tested again ({@link System#nanoTime()}). */
    private volatile long pausedUntil;
    /** Whether a test of the failing store is under way: one at a time. */
    private final AtomicBoolean probing = new AtomicBoolean();
    /** How long a failing store is left alone. */
    private final Duration pause;
    /** Whether other replicas share the store, as under {@code distributed}. */
    private final boolean shared;
    /** Whether the store was closed for good, with its capability. */
    private final BooleanSupplier closed;

    ClientState(ClientStateStore store, String namespace, SecretKey key, String owner,
            Clock clock) {
        this(store, namespace, key, owner, clock, PAUSE);
    }

    ClientState(ClientStateStore store, String namespace, SecretKey key, String owner,
            Clock clock, Duration pause) {
        this(store, namespace, key, owner, clock, pause, true, () -> false);
    }

    private ClientState(ClientStateStore store, String namespace, SecretKey key, String owner,
            Clock clock, Duration pause, boolean shared, BooleanSupplier closed) {
        this.shared = shared;
        this.closed = closed;
        this.pause = Objects.requireNonNull(pause, "pause");
        this.store = Objects.requireNonNull(store, "store");
        this.writes = WRITES.computeIfAbsent(store,
                opened -> new Semaphore(writesInFlight(opened)));
        this.namespace = Objects.requireNonNull(namespace, "namespace");
        this.key = Objects.requireNonNull(key, "key");
        this.owner = Objects.requireNonNull(owner, "owner");
        this.clock = clock;
    }

    /** The most writes {@link #writeLater} has in flight at once on {@code store}, 0 for none. */
    static int writesInFlight(ClientStateStore store) {
        return Math.clamp(store.backgroundWrites(), 0, MAX_WRITES_IN_FLIGHT);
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

    /**
     * As {@link #outOfProcess}, but {@code null} too on a store that takes no background write
     * ({@link ClientStateStore#backgroundWrites()}), such as a PostgreSQL pool of one connection:
     * for what is only ever written with {@link #writeLater}, which would then keep nothing.
     */
    public static ClientState writtenLater(Capability capability, String namespace) {
        return writtenLater(outOfProcess(capability, namespace));
    }

    /** {@code state}, or {@code null} when there is none or its store takes no background write. */
    public static ClientState writtenLater(ClientState state) {
        return state == null || writesInFlight(state.store) == 0 ? null : state;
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
                durability.owner(), Clock.systemUTC(), PAUSE, durability.isShared(),
                durability::isClosed);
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
     * {@link #over(ClientStateStore, String, SecretKey, String, Duration)} for a store no other
     * process shares, as under {@code local}: for tests.
     */
    public static ClientState overOwn(ClientStateStore store, String namespace, SecretKey key,
            String owner, Duration pause) {
        return new ClientState(store, namespace, key, owner, Clock.systemUTC(), pause, false,
                () -> false);
    }

    /**
     * Whether other replicas share the store, as under {@code distributed}; otherwise this
     * process alone reads and writes it.
     */
    public boolean isShared() {
        return shared;
    }

    /** Whether the store was closed for good, with its capability. */
    public boolean isClosed() {
        return closed.getAsBoolean();
    }

    /** Who this process is to the store: unique to it, and held by its leases. */
    public String owner() {
        return owner;
    }

    /** Whether the last operation found the store failing. */
    public boolean isFailing() {
        return failing.get();
    }

    /** How long to wait before trying what a failing store prevented, in seconds, at least 1. */
    public long retryAfterSeconds() {
        if (!failing.get()) {
            return 1;
        }
        return Math.max(1, (pausedUntil - System.nanoTime() + 999_999_999L) / 1_000_000_000L);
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
        Lookup found = lookUp(key, false);
        return found.value() == null ? Optional.empty()
                : Optional.of(new Entry(found.value(), found.version()));
    }

    /**
     * What the store holds under {@code key}, telling "nothing" from "the store did not answer".
     *
     * @param insist whether to try a failing store too, waiting on it: for a background thread
     */
    public Lookup lookUp(String key, boolean insist) {
        if (!insist && skip()) {
            return Lookup.UNANSWERED;
        }
        Optional<ClientEntry> found;
        try {
            found = store.get(namespace, key);
            succeeded();
        } catch (RuntimeException e) {
            failed("read", e);
            return Lookup.UNANSWERED;
        }
        Entry entry = found.map(sealed -> open(key, sealed.value(), sealed.version()))
                .orElse(null);
        remember(key, entry, found.map(sealed -> sealed.value().length).orElse(0));
        return new Lookup(true, entry == null ? null : entry.value(),
                found.map(ClientEntry::version).orElse(ClientStateStore.ABSENT));
    }

    /**
     * Writes {@code value} under {@code key}, whatever is there.
     *
     * @param ttl how long it lives, or {@code null} for ever
     * @return whether the store kept it
     */
    public boolean write(String key, JsonNode value, Duration ttl) {
        if (skip()) {
            cache.remove(key);
            return false;
        }
        return put(key, value, ttl);
    }

    private boolean put(String key, JsonNode value, Duration ttl) {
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
     * has no reason to wait on the store for. Dropped, as a failed write is, when the store
     * already has as many of them in flight as it takes ({@link #MAX_WRITES_IN_FLIGHT} at most).
     *
     * @param ttl how long it lives, or {@code null} for ever
     * @return the write, completed with whether the store kept it
     */
    public CompletableFuture<Boolean> writeLater(String key, JsonNode value, Duration ttl) {
        if (!writes.tryAcquire()) {
            cache.remove(key);
            return CompletableFuture.completedFuture(false);
        }
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    if (isPaused()) {
                        cache.remove(key);
                        return false;
                    }
                    // Itself the test of a store that failed: a read of its own, as skip()
                    // starts, would hold a connection past the limit
                    return put(key, value, ttl);
                } finally {
                    writes.release();
                }
            }, WRITER);
        } catch (RuntimeException e) {
            writes.release();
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
        return swap(key, expectedVersion, value, ttl, false).version().isPresent();
    }

    /**
     * {@link #compareAndSet}, telling "another write came first" from "the store did not answer".
     *
     * @param insist whether to try a failing store too, waiting on it: for a background thread
     */
    public Swap swap(String key, long expectedVersion, JsonNode value, Duration ttl,
            boolean insist) {
        if (!insist && skip()) {
            cache.remove(key);
            return Swap.UNANSWERED;
        }
        try {
            byte[] sealed = seal(key, value);
            OptionalLong version = store.compareAndSet(namespace, key, expectedVersion,
                    sealed, ttl);
            succeeded();
            if (version.isPresent()) {
                remember(key, new Entry(value, version.getAsLong()), sealed.length);
            } else {
                cache.remove(key);
            }
            return new Swap(true, version);
        } catch (RuntimeException e) {
            failed("write", e);
            cache.remove(key);
            return Swap.UNANSWERED;
        }
    }

    /** Deletes the entry under {@code key}, whatever its version. */
    public void delete(String key) {
        cache.remove(key);
        if (skip()) {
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
     *         when the store fails ({@link Lease#confirmed()} is then false), so the work goes on
     *         as under {@code none}
     */
    public Lease tryLease(String name, Duration leaseFor) {
        if (skip()) {
            return new Lease(null, leaseFor, 0);
        }
        long asked = System.nanoTime();
        try {
            Optional<ClientLease> lease = store.lease(namespace, name, owner, leaseFor);
            succeeded();
            if (lease.isEmpty()) {
                return null;
            }
            Lease taken = new Lease(lease.get(), leaseFor, asked);
            leases.put(name, taken);
            taken.start();
            return taken;
        } catch (RuntimeException e) {
            failed("lease", e);
            return new Lease(null, leaseFor, 0);
        }
    }

    /** A lease of this adapter, released when closed. */
    public final class Lease implements AutoCloseable {

        /** The lease as last renewed, written by the renewer only. */
        private volatile ClientLease lease;
        // Counted down on close: never an interrupt, which could land inside the store's I/O
        private final CountDownLatch closed = new CountDownLatch(1);
        private final Thread renewer;
        /**
         * Until when the store lets no other replica take the lease ({@link System#nanoTime()}),
         * counted from before each request to it, so never later than the store's own expiry:
         * durations only, so the clocks of the replicas and of the store need not agree.
         */
        private volatile long heldUntil;
        private volatile boolean lost;

        private Lease(ClientLease lease, Duration leaseFor, long asked) {
            this.lease = lease;
            this.heldUntil = asked + leaseFor.toNanos();
            this.renewer = lease == null ? null
                    : Thread.ofVirtual().name("ikanos-client-lease")
                            .unstarted(() -> renew(leaseFor));
        }

        private void start() {
            renewer.start();
        }

        /** Whether the store granted it, rather than this replica alone while the store fails. */
        public boolean confirmed() {
            return renewer != null;
        }

        /**
         * Whether the store granted it to this replica alone ever since it was taken: false once
         * it expired without a renewal, as when the store went away or this process was stopped
         * for that long, even if it was taken back since.
         */
        public boolean held() {
            return confirmed() && !lost && System.nanoTime() - heldUntil < 0;
        }

        /**
         * Extends the lease every third of {@code leaseFor} until closed, and releases it once
         * closed. One that expired meanwhile, as in an outage of the store, is taken back unless
         * another replica has it: the work it covers is still going on. One thread
         * both renews and releases, so a renewal still in flight when the lease is closed is never
         * left holding it.
         */
        private void renew(Duration leaseFor) {
            long every = Math.max(1, leaseFor.toMillis() / 3);
            long next = every;
            while (true) {
                try {
                    if (closed.await(next, TimeUnit.MILLISECONDS)) {
                        release();
                        return;
                    }
                } catch (InterruptedException e) {
                    release();
                    return;
                }
                long asked = System.nanoTime();
                try {
                    Optional<ClientLease> renewed = store.renew(lease, leaseFor);
                    if (renewed.isEmpty()) {
                        lost = true;
                        renewed = leases.get(lease.name()) == this
                                ? store.lease(namespace, lease.name(), owner, leaseFor)
                                : Optional.empty();
                        if (renewed.isEmpty()) {
                            return;
                        }
                    }
                    lease = renewed.get();
                    heldUntil = asked + leaseFor.toNanos();
                    next = every;
                } catch (RuntimeException e) {
                    // Retried sooner; the lease expires on its own if the store stays down.
                    next = Math.min(every, 1_000);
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

    /** Whether the store failed and is still left alone. */
    private boolean isPaused() {
        return failing.get() && !pause.isZero() && System.nanoTime() - pausedUntil < 0;
    }

    private void succeeded() {
        failing.set(false);
    }

    /**
     * Whether to answer at once as the failing store would, without reaching it. A failing store
     * is left alone until {@link #pausedUntil}; then the first operation starts one read of it in
     * the background and waits for it a moment only ({@link #PROBE_WAIT}), while the others are
     * still answered at once. So a store that cannot be reached never holds the callers up again,
     * however long it takes to say so, and none of them meets it before that read went through.
     */
    private boolean skip() {
        if (!failing.get() || pause.isZero()) {
            return false;
        }
        if (System.nanoTime() - pausedUntil < 0 || !probing.compareAndSet(false, true)) {
            return true;
        }
        if (!failing.get() || System.nanoTime() - pausedUntil < 0) {
            // Another test ended in between
            probing.set(false);
            return failing.get();
        }
        CountDownLatch tested = new CountDownLatch(1);
        Thread.ofVirtual().name("ikanos-client-state-probe").start(() -> {
            try {
                store.get(namespace, PROBE_KEY);
                succeeded();
            } catch (RuntimeException e) {
                failed("read", e);
            } finally {
                probing.set(false);
                tested.countDown();
            }
        });
        try {
            tested.await(PROBE_WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return failing.get();
    }

    private void failed(String operation, RuntimeException e) {
        failed(operation, e, true);
    }

    /**
     * @param pause whether to leave the store alone for {@link #PAUSE}: not for the background
     *        renewal and release of a lease, after which the next operation tests the store
     */
    private void failed(String operation, RuntimeException e, boolean pause) {
        if (Thread.currentThread().isInterrupted()) {
            // The caller was cancelled: that says nothing of the store
            return;
        }
        // The class only: a driver message may quote a value or the store's URL.
        if (pause) {
            pausedUntil = System.nanoTime() + this.pause.toNanos();
        } else if (!failing.get()) {
            pausedUntil = System.nanoTime();
        }
        Level level = failing.getAndSet(true) ? Level.FINE : Level.WARNING;
        LOGGER.log(level, "client state '" + namespace + "': the durability store failed a "
                + operation + " (" + e.getClass().getSimpleName() + "); this replica carries on "
                + "without it, with what it keeps in memory if anything");
    }
}
