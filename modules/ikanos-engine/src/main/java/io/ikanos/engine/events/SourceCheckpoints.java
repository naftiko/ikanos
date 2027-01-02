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
package io.ikanos.engine.events;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

import io.ikanos.durable.store.StoredSubscription;
import io.ikanos.durable.store.SubscriptionStore;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Where each check source (a {@code poll} or {@code mcp} delivery) is up to: the upstream cursor
 * after the last page whose flows were started, kept as engine state (plan item 17), and the
 * lease that lets one replica at a time poll the source (review item B3).
 *
 * <p>In a store that keeps subscriptions (under {@code memory}, {@code local} and
 * {@code distributed}), a checkpoint is an entry of the {@link SubscriptionStore} named
 * {@value #NAME}, which no event name can be (they have no colon), with the identifier
 * {@code source:<namespace>.<source>}, no expiry and the subscription's delivery lease. Under
 * {@code none} it is kept in memory and every claim is granted: a restart starts the source from
 * its {@code startFrom} again (review item B5).</p>
 *
 * <p>A schedule ({@code on.schedule}) is a check source too, named
 * {@code <namespace>.<flow>.schedule}. Its checkpoint carries the capability it belongs to, the
 * <em>scope</em> ({@link #scopeOf}): its identifier is
 * {@code source:<scope>:<namespace>.<flow>.schedule}. That an operator paused it is kept beside
 * its checkpoint, as an entry named {@value #PAUSED_NAME} with the identifier
 * {@code schedule-paused:<scope>:<namespace>.<flow>.schedule}, so every replica sees it and a
 * restart keeps it; in memory when no store keeps subscriptions.</p>
 *
 * <p>The scope is what lets a capability remove the state of the schedules it no longer declares
 * ({@link #prune}) without touching another capability's (#1566): it acts on its own scope only.
 * An entry of another scope, or one without a scope (as written before #1566), is never used,
 * leased or removed here. The checkpoints of the other check sources carry no scope: their
 * cursors are positions in an upstream, which a capability whose title changes must keep, and
 * nothing removes them.</p>
 */
final class SourceCheckpoints {

    /** The name the checkpoints are kept under in the subscription store. */
    static final String NAME = "ikanos:source-checkpoint";

    /** The name the paused schedules are kept under in the subscription store. */
    static final String PAUSED_NAME = "ikanos:schedule-paused";

    private static final String ID_PREFIX = "source:";
    private static final String PAUSED_PREFIX = "schedule-paused:";
    /** How many hexadecimal digits of the digest of a capability's title make its scope. */
    private static final int SCOPE_LENGTH = 16;

    /**
     * How long the lease of a schedule a capability no longer declares must be seen free before
     * its state is removed: three times the longest wait of a reader after failed reads
     * ({@link CheckSource#MAX_BACKOFF_SECONDS}), fifteen minutes. A reader whose reads fail holds
     * no lease while it waits; it is seen again unless three attempts in a row fail at that
     * longest wait, or the store stays out of its reach for about a quarter of an hour while
     * the pruning replica reaches it.
     */
    static final Duration PRUNE_GRACE = Duration.ofSeconds(3 * CheckSource.MAX_BACKOFF_SECONDS);

    /**
     * The longest time between two looks at a lease for both to count in one row: the length
     * of a lease, so that a reader that holds it at all is seen.
     */
    static final Duration LOOK_GAP = CheckSource.LEASE;

    /** How long the lease is held while the state of a schedule is removed. */
    private static final Duration REMOVAL_LEASE = Duration.ofSeconds(10);

    private static final ObjectMapper MAPPER = IkanosMappers.json();
    private static final String CURSOR = "cursor";
    private static final String POLLED = "polled";

    private final SubscriptionStore store;
    private final Clock clock;
    private final String owner;
    /** The scope of the capability, then a colon: what its schedules' identifiers start with. */
    private final String scoped;
    private final Map<String, Optional<String>> memory = new ConcurrentHashMap<>();
    private final Set<String> pausedInMemory = ConcurrentHashMap.newKeySet();
    /** The schedules to remove whose lease the last look found free, by name. */
    private final Map<String, Free> seenFree = new ConcurrentHashMap<>();

    /**
     * The checkpoints of a capability without a title.
     *
     * @param store the store's subscriptions, or {@code null} to keep the checkpoints in memory
     * @param owner this process, as the holder of the leases it takes
     */
    SourceCheckpoints(SubscriptionStore store, Clock clock, String owner) {
        this(store, clock, owner, scopeOf(null));
    }

    /**
     * @param store the store's subscriptions, or {@code null} to keep the checkpoints in memory
     * @param owner this process, as the holder of the leases it takes
     * @param scope the capability the schedules belong to, as {@link #scopeOf} gives it
     */
    SourceCheckpoints(SubscriptionStore store, Clock clock, String owner, String scope) {
        this.store = store;
        this.clock = clock;
        this.owner = owner;
        this.scoped = scope + ":";
    }

    /**
     * The scope of a capability in the identifiers of its schedules' entries: the first
     * {@value #SCOPE_LENGTH} hexadecimal digits of the SHA-256 digest of its title
     * ({@code info.title}, the name the engine's metrics and telemetry already give it). The
     * replicas of a capability, and its successive versions, have the same; two capabilities
     * that share a store differ as long as their titles do. A digest, so that neither the
     * length of a title nor its characters reach the identifier.
     *
     * @param title the capability's title, or {@code null} when it has none
     */
    static String scopeOf(String title) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(
                    (title == null ? "" : title).getBytes(
                            java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest).substring(0, SCOPE_LENGTH);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /** Whether the checkpoints outlive the process. */
    boolean isStored() {
        return store != null;
    }

    /**
     * The identifier of the checkpoint of {@code source}: with the capability's scope for a
     * schedule, without for a consumed source.
     */
    String id(String source) {
        return ID_PREFIX + (EventsRuntime.isScheduleName(source) ? scoped : "") + source;
    }

    /** The identifier of the pause of the schedule {@code source}. */
    String pausedId(String source) {
        return PAUSED_PREFIX + scoped + source;
    }

    /** Whether an operator paused the schedule {@code source}. */
    boolean isPaused(String source) {
        return store == null ? pausedInMemory.contains(source)
                : store.get(pausedId(source)).isPresent();
    }

    /**
     * Pauses the schedule {@code source}, or resumes it.
     *
     * @return whether that changed anything
     */
    boolean pause(String source, boolean paused) {
        if (store == null) {
            return paused ? pausedInMemory.add(source) : pausedInMemory.remove(source);
        }
        String id = pausedId(source);
        if (!paused) {
            return store.delete(id);
        }
        if (store.get(id).isPresent()) {
            return false;
        }
        store.put(new StoredSubscription(id, PAUSED_NAME, new byte[0], null, clock.instant()));
        return true;
    }

    /**
     * What a {@link #prune} did.
     *
     * @param removed how many entries it removed
     * @param leased how many it left because a replica holds the lease of their checkpoint
     * @param waiting how many it left because their lease was not seen free for long enough
     *        yet: to look at again within {@link #LOOK_GAP}
     */
    record Pruned(int removed, int leased, int waiting) {
    }

    /** Since when, and when last, the lease of a schedule to remove was seen free. */
    private record Free(Instant since, Instant last) {
    }

    /**
     * Removes what the store keeps of the schedules of this capability for which {@code removed}
     * holds and that no replica reads: the checkpoint and the pause of a schedule whose flow is
     * gone. Only the entries of this capability's scope are looked at: those of another
     * capability on the same store, and those without a scope, stay.
     *
     * <p>A free lease alone does not say that no replica reads a schedule: a replica of another
     * version that still declares it is without the lease for a moment when it takes over from
     * one that stopped (it asks every quarter of {@link CheckSource#LEASE}), and while it waits
     * after failed reads. So a schedule is removed only once its lease was seen free at every
     * look of a row that spans {@code grace}, two looks of the row never more than
     * {@link #LOOK_GAP} apart: a look that finds the lease held, or that comes later than that,
     * starts the row again. A look takes nothing from a reader (a lease of no length). The
     * pause and the checkpoint of a schedule are removed under one decision, the lease held
     * for {@link #REMOVAL_LEASE}. What was seen is kept in this process: a restart starts the
     * rows again.</p>
     *
     * @param removed whether the schedule of this name is one the capability no longer declares
     * @param grace how long the lease of a schedule must have been seen free before it is
     *        removed; none removes it at the first look that finds it free
     */
    Pruned prune(Predicate<String> removed, Duration grace) {
        if (store == null) {
            return new Pruned(0, 0, 0);
        }
        // The entries of each schedule of this scope: its pause, its checkpoint, or both
        Map<String, Integer> entries = new java.util.LinkedHashMap<>();
        for (StoredSubscription entry : store.list(PAUSED_NAME)) {
            String source = scheduleOf(entry.id(), PAUSED_PREFIX);
            if (source != null) {
                entries.merge(source, 1, Integer::sum);
            }
        }
        for (StoredSubscription entry : store.list(NAME)) {
            String source = scheduleOf(entry.id(), ID_PREFIX);
            if (source != null) {
                entries.merge(source, 1, Integer::sum);
            }
        }
        seenFree.keySet().retainAll(entries.keySet());
        Instant now = clock.instant();
        int pruned = 0;
        int leased = 0;
        int waiting = 0;
        for (Map.Entry<String, Integer> entry : entries.entrySet()) {
            String source = entry.getKey();
            if (!removed.test(source)) {
                seenFree.remove(source);
                continue;
            }
            String id = id(source);
            boolean stored = store.get(id).isPresent();
            // A look: a lease of no length, granted only when no replica holds one
            if (stored && !store.claim(id, owner, Duration.ZERO)) {
                seenFree.remove(source);
                leased += entry.getValue();
                continue;
            }
            Free seen = seenFree.get(source);
            Instant since = seen == null || now.isAfter(seen.last().plus(LOOK_GAP)) ? now
                    : seen.since();
            if (now.isBefore(since.plus(grace))) {
                seenFree.put(source, new Free(since, now));
                waiting += entry.getValue();
                continue;
            }
            // Held while both are removed, so that no reader takes the schedule in between
            if (stored && !store.claim(id, owner, REMOVAL_LEASE)) {
                seenFree.remove(source);
                leased += entry.getValue();
                continue;
            }
            if (store.delete(pausedId(source))) {
                pruned++;
            }
            if (store.delete(id)) {
                pruned++;
            }
            seenFree.remove(source);
        }
        return new Pruned(pruned, leased, waiting);
    }

    /**
     * The schedule an entry of this capability's scope is about, or {@code null} for any other
     * entry: another capability's, a consumed source's, or one without a scope.
     */
    private String scheduleOf(String id, String prefix) {
        if (!id.startsWith(prefix) || !id.startsWith(scoped, prefix.length())) {
            return null;
        }
        String source = id.substring(prefix.length() + scoped.length());
        return EventsRuntime.isScheduleName(source) ? source : null;
    }

    /**
     * Takes or renews the lease to poll {@code source}: {@code false} while another replica
     * holds it.
     */
    boolean claim(String source, Duration leaseFor) {
        if (store == null) {
            return true;
        }
        String id = id(source);
        if (store.get(id).isEmpty()) {
            // Never polled: an entry without a checkpoint, so it can be leased
            store.put(new StoredSubscription(id, NAME, encode(null, false), null,
                    clock.instant()));
        }
        return store.claim(id, owner, leaseFor);
    }

    /**
     * Gives up the lease on {@code source}, if this process holds it: a lease of no length,
     * which the store lets any owner take at once.
     */
    void release(String source) {
        if (store != null) {
            store.claim(id(source), owner, Duration.ZERO);
        }
    }

    /**
     * Where {@code source} is up to: empty when it was never polled, else the cursor to poll
     * from, which may be {@code null} when the upstream gave none.
     */
    Optional<Optional<String>> read(String source) {
        if (store == null) {
            Optional<String> cursor = memory.get(source);
            return cursor == null ? Optional.empty() : Optional.of(cursor);
        }
        Optional<StoredSubscription> stored = store.get(id(source));
        if (stored.isEmpty()) {
            return Optional.empty();
        }
        JsonNode value = MAPPER.readTree(stored.get().value());
        if (!value.path(POLLED).asBoolean(false)) {
            return Optional.empty();
        }
        JsonNode cursor = value.get(CURSOR);
        return Optional.of(cursor == null || cursor.isNull() ? Optional.empty()
                : Optional.of(cursor.asString()));
    }

    /** Records that {@code source} is up to {@code cursor}, or polled without one. */
    void write(String source, String cursor) {
        if (store == null) {
            memory.put(source, Optional.ofNullable(cursor));
            return;
        }
        String id = id(source);
        Instant created = store.get(id).map(StoredSubscription::createdAt)
                .orElse(clock.instant());
        store.put(new StoredSubscription(id, NAME, encode(cursor, true), null, created));
    }

    private static byte[] encode(String cursor, boolean polled) {
        ObjectNode value = MAPPER.createObjectNode();
        value.put(POLLED, polled);
        if (cursor != null) {
            value.put(CURSOR, cursor);
        }
        return MAPPER.writeValueAsBytes(value);
    }
}
