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

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.crypto.SecretKey;

import org.restlet.ext.mcp.McpEventSubscription;
import org.restlet.ext.mcp.McpEventSubscriptionStore;

import io.ikanos.durable.store.StoredSubscription;
import io.ikanos.durable.store.SubscriptionStore;
import io.ikanos.engine.util.Sealing;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.validation.EventCompatibility;
import io.ikanos.validation.EventCompatibility.Change;
import io.ikanos.validation.EventCompatibility.Direction;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The webhook subscriptions of the exposed MCP events (plan item 8), kept in the durability
 * store under {@code local} and {@code distributed}, so that a subscription and its delivery
 * position outlive the process that took it, and a client may be granted one without expiry.
 *
 * <p>Each subscription is stored sealed with AES-GCM under the capability's sealing key, bound
 * to its identifier: it holds the subscriber's signing secrets. A store written under another
 * key, as after a restart without {@code durability.sealingKey}, reads as no subscription, and
 * its client subscribes again on its next refresh. Without a declared key this store does not
 * call itself durable, so Restlet grants no subscription without expiry: every client
 * refreshes, and finds out.</p>
 *
 * <p>One replica at a time delivers a subscription. Restlet's events extension asks
 * {@link #claim} before it starts delivering one, on a subscribe, a refresh or a recovery pass,
 * and again on each recovery pass (every minute) for those it delivers, stopping on false: a
 * claim takes or renews this replica's delivery lease in one conditional write, and says no
 * while another replica holds it. This store also takes the lease of a subscription it stores,
 * so the replica that took a subscription delivers it until it stops, and another one takes it
 * over once the lease expired; listing ({@link #list}) takes no lease. When the store fails, a
 * claim fails too, which keeps a running delivery, until a lease has gone by, less two recovery
 * periods ({@link #CLAIM_MARGIN}), since this replica last held the lease: the claim then says
 * no, so the delivery stops before another replica may take the subscription over. Restlet
 * 3.0.0-m5 reads the subscription ({@link #get}) before that claim on a recovery pass and keeps
 * the pump when the read fails, so a replica cut off from the store keeps delivering through the
 * outage, and alongside the new holder until its first pass once reconnected (at least once,
 * never losing an acknowledged event): Restlet asking the claim even when the read fails would
 * close it.</p>
 *
 * <p>The delivery cursor is kept apart from the sealed value ({@link #updateCursor}), saved alone
 * by the replica holding the lease, so that a refresh another replica stores meanwhile keeps its
 * expiry and secret, and a cursor that refresh read before does not undo the one saved.</p>
 */
public final class StoredSubscriptions implements McpEventSubscriptionStore {

    /**
     * How long a delivery lease lasts; renewed on each claim, which Restlet makes on every
     * recovery pass (each minute) for the subscriptions it delivers.
     */
    static final Duration LEASE = Duration.ofMinutes(5);
    /**
     * How long before its lease would end a replica that cannot reach the store stops claiming
     * a subscription: two recovery periods, since Restlet runs its passes a minute apart from the
     * end of the previous one, and a claim against a failing store blocks until it fails. The
     * replica so stops delivering, on the first pass after a lease less this margin went by,
     * before another replica may take the lease.
     */
    static final Duration CLAIM_MARGIN = Duration.ofMinutes(2);

    private static final Logger LOGGER = Logger.getLogger(StoredSubscriptions.class.getName());
    private static final ObjectMapper JSON = IkanosMappers.json();

    private final SubscriptionStore store;
    private final SecretKey key;
    private final String owner;
    private final EventAccess access;
    private final boolean keyed;

    /** The schemas of an event type: its subscription arguments and its payload. */
    public record Schemas(JsonNode input, JsonNode payload) {
    }

    /**
     * A stored subscription made against schemas that changed incompatibly since (plan item 26).
     *
     * @param feature {@code payloadSchema} or {@code inputSchema}, the one that broke first
     */
    record Broken(String id, String name, String principal, String feature, List<Change> changes) {
    }

    /** The current schemas of each event type, sealed with a new subscription. */
    private volatile Map<String, Schemas> current = Map.of();
    /**
     * The schemas each subscription read from the store was made against, sealed again with it
     * when its cursor or expiry is written back, so they stay the ones its client saw.
     */
    private final Map<String, Sealed> sealedWith = new ConcurrentHashMap<>();
    /**
     * When each subscription found broken was told, so it is told again only once a lease went
     * by (Restlet's terminate runs apart and may fail), until it is deleted.
     */
    private final Map<String, Instant> ending = new ConcurrentHashMap<>();

    /**
     * The schemas a subscription was made against, with its creation: a subscription made again
     * under the same ID (Restlet derives it from the principal, callback, name and arguments)
     * is a new one, sealed with the current schemas.
     */
    private record Sealed(Instant createdAt, Schemas schemas) {
    }
    private volatile Consumer<Broken> onBroken = broken -> {
    };
    /** When this replica last asked for each lease it then held, by subscription. */
    private final Map<String, Instant> leasedAt = new ConcurrentHashMap<>();
    private volatile Clock clock = Clock.systemUTC();

    /**
     * @param key the capability's sealing key
     * @param keyed whether that key is declared ({@code durability.sealingKey}), so the next
     *        process opens what this one seals
     * @param owner this replica, the owner of the delivery leases it takes
     * @param access the grants a subscription keeps, restored when it is read; this store
     *        reloads them for it ({@link EventAccess#setReloader})
     */
    public StoredSubscriptions(SubscriptionStore store, SecretKey key, boolean keyed,
            String owner, EventAccess access) {
        this.store = store;
        this.key = key;
        this.keyed = keyed;
        this.owner = owner;
        this.access = access;
        access.setReloader(this::reloadGrants);
    }

    /**
     * Sets what is told each subscription found broken when this replica claims it for delivery:
     * the events runtime ends it with {@code schema_changed}.
     */
    void onBroken(Consumer<Broken> listener) {
        this.onBroken = listener;
    }

    /** Sets the clock that times the leases this replica holds, for tests. */
    void setClock(Clock clock) {
        this.clock = clock;
    }

    /** Sets the current schemas of the event types, by name. */
    void setSchemas(Map<String, Schemas> schemas) {
        this.current = Map.copyOf(schemas);
    }

    /** Whether a subscription outlives the process: only under a declared sealing key. */
    @Override
    public boolean isDurable() {
        return keyed;
    }

    /**
     * Restores the grants kept with the stored subscriptions of {@code principal} to event
     * {@code name}: a refresh another replica served stored a later one than this replica
     * holds.
     */
    void reloadGrants(String principal, String name) {
        for (StoredSubscription stored : store.list(name)) {
            open(stored);
        }
    }

    @Override
    public Mono<McpEventSubscription> get(String id) {
        return Mono.fromCallable(() -> store.get(id).flatMap(this::open).orElse(null))
                .subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public Mono<Void> put(McpEventSubscription subscription) {
        return Mono.<Void>fromRunnable(() -> {
            store.put(new StoredSubscription(subscription.id(), subscription.name(),
                    seal(subscription), subscription.expiresAt(), subscription.createdAt(),
                    subscription.cursor()));
            lease(subscription.id());
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Saves the cursor alone, in one conditional write, unless another replica took the
     * subscription over: it saves its own.
     */
    @Override
    public Mono<Void> updateCursor(String id, String cursor) {
        return Mono.<Void>fromRunnable(() -> {
            if (!store.updateCursor(id, owner, cursor)) {
                LOGGER.log(Level.FINE, () -> "The cursor of event subscription '" + id
                        + "' was not saved: it is gone or another replica delivers it");
            }
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Whether this replica delivers subscription {@code id}: it takes or renews the delivery
     * lease, and says no while another replica holds it. A subscription not stored yet is
     * claimed by the replica storing it, which takes its lease once stored ({@link #put}). When
     * the store fails, the claim fails, which keeps a running delivery, until this replica can
     * no longer be sure it still holds the lease: it then says no. A subscription this replica
     * holds is judged against the current schemas, whoever delivered it before, and told when it
     * broke ({@link #onBroken}).
     */
    @Override
    public Mono<Boolean> claim(String id) {
        return Mono.fromCallable(() -> claimed(id)).subscribeOn(Schedulers.boundedElastic());
    }

    boolean claimed(String id) {
        try {
            if (lease(id)) {
                judge(id);
                return true;
            }
            return store.get(id).isEmpty();
        } catch (RuntimeException e) {
            Instant at = leasedAt.get(id);
            if (at == null || !clock.instant().isBefore(at.plus(LEASE).minus(CLAIM_MARGIN))) {
                leasedAt.remove(id);
                LOGGER.log(Level.WARNING, e, () -> "Unable to renew the delivery lease of event"
                        + " subscription '" + id + "'; it is no longer delivered here");
                return false;
            }
            throw e;
        }
    }

    /**
     * Tells a subscription this replica delivers when it was made against schemas that changed
     * incompatibly since; a store failure here leaves it to the next claim.
     */
    private void judge(String id) {
        try {
            store.get(id).ifPresent(stored -> {
                JsonNode fields = fields(stored);
                Broken broken = fields == null ? null : judge(stored, fields);
                if (broken != null && tell(id)) {
                    onBroken.accept(broken);
                }
            });
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, e, () -> "Event subscription '" + id + "' not judged");
        }
    }

    /**
     * Gives up the delivery leases this replica holds, as it stops: a lease of no length, which
     * another replica takes on its next recovery pass instead of once the lease expired. A store
     * failure leaves the rest to expire.
     */
    void release() {
        for (String id : List.copyOf(leasedAt.keySet())) {
            try {
                store.claim(id, owner, Duration.ZERO);
                leasedAt.remove(id);
            } catch (RuntimeException e) {
                LOGGER.log(Level.FINE, e, () -> "The delivery lease of event subscription '" + id
                        + "' is left to expire");
                return;
            }
        }
    }

    /** Takes or renews the delivery lease of a subscription, and notes when, if held. */
    private boolean lease(String id) {
        Instant asked = clock.instant();
        if (store.claim(id, owner, LEASE)) {
            leasedAt.put(id, asked);
            return true;
        }
        leasedAt.remove(id);
        return false;
    }

    @Override
    public Mono<Boolean> delete(String id) {
        return Mono.fromCallable(() -> {
            sealedWith.remove(id);
            ending.remove(id);
            leasedAt.remove(id);
            return store.delete(id);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * The stored subscriptions to event {@code name} this store can open, whoever delivers them:
     * Restlet claims each one before delivering it ({@link #claim}).
     */
    @Override
    public Flux<McpEventSubscription> list(String name) {
        return Mono.fromCallable(() -> {
            List<McpEventSubscription> listed = new ArrayList<>();
            for (StoredSubscription stored : store.list(name)) {
                open(stored).ifPresent(listed::add);
            }
            return listed;
        }).subscribeOn(Schedulers.boundedElastic()).flatMapMany(Flux::fromIterable);
    }

    /** The subscription sealed for the store, with the grant of its principal. */
    byte[] seal(McpEventSubscription subscription) {
        ObjectNode fields = JSON.createObjectNode();
        fields.put("id", subscription.id());
        fields.put("principal", subscription.principal());
        fields.put("name", subscription.name());
        fields.set("arguments", JSON.valueToTree(subscription.arguments()));
        fields.put("url", subscription.url());
        fields.put("secret", subscription.secret());
        fields.put("previousSecret", subscription.previousSecret());
        putInstant(fields, "previousSecretUntil", subscription.previousSecretUntil());
        putInstant(fields, "expiresAt", subscription.expiresAt());
        putInstant(fields, "createdAt", subscription.createdAt());
        fields.put("cursor", subscription.cursor());
        putInstant(fields, "grantUntil",
                access.grantOf(subscription.principal(), subscription.name()));
        Sealed kept = sealedWith.get(subscription.id());
        Schemas schemas = kept != null && Objects.equals(kept.createdAt(), subscription.createdAt())
                ? kept.schemas() : current.get(subscription.name());
        if (schemas != null) {
            fields.set("inputSchema", schemas.input());
            fields.set("payloadSchema", schemas.payload());
        }
        return Sealing.seal(key, aad(subscription.id()), JSON.writeValueAsBytes(fields));
    }

    /** The subscription a stored record holds, or empty when it cannot be opened. */
    @SuppressWarnings("unchecked")
    Optional<McpEventSubscription> open(StoredSubscription stored) {
        JsonNode fields = fields(stored);
        if (fields == null) {
            // Never the value: it holds a secret
            LOGGER.log(Level.WARNING, () -> "Event subscription '" + stored.id() + "' cannot be"
                    + " opened with this capability's sealing key; it is not delivered");
            return Optional.empty();
        }
        McpEventSubscription subscription = new McpEventSubscription(text(fields, "id"),
                text(fields, "principal"), text(fields, "name"),
                JSON.convertValue(fields.path("arguments"), LinkedHashMap.class),
                text(fields, "url"), text(fields, "secret"), text(fields, "previousSecret"),
                instant(fields, "previousSecretUntil"), instant(fields, "expiresAt"),
                instant(fields, "createdAt"), cursor(stored, fields));
        access.restore(subscription.principal(), subscription.name(),
                instant(fields, "grantUntil"));
        Schemas schemas = schemasOf(fields);
        if (schemas != null) {
            sealedWith.put(subscription.id(), new Sealed(subscription.createdAt(), schemas));
        }
        return Optional.of(subscription);
    }

    /** Whether a broken subscription is to be told now: never yet, or a lease ago. */
    private boolean tell(String id) {
        Instant now = Instant.now();
        boolean[] told = {false};
        ending.compute(id, (key, at) -> {
            if (at == null || !now.isBefore(at.plus(LEASE))) {
                told[0] = true;
                return now;
            }
            return at;
        });
        return told[0];
    }

    /** The fields a stored record seals, or {@code null} when it cannot be opened. */
    private JsonNode fields(StoredSubscription stored) {
        try {
            return Sealing.open(key, aad(stored.id()), stored.value()).map(JSON::readTree)
                    .orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The schemas sealed with a subscription, or {@code null} for one made before they were. */
    private static Schemas schemasOf(JsonNode fields) {
        JsonNode input = fields.get("inputSchema");
        JsonNode payload = fields.get("payloadSchema");
        if (input == null || payload == null || !input.isObject() || !payload.isObject()) {
            return null;
        }
        return new Schemas(input, payload);
    }

    /**
     * Whether a stored subscription's event type changed incompatibly since it was made: its
     * payload (checked first) or its subscription arguments. A subscription made before the
     * schemas were sealed with it is not judged.
     *
     * @return the breaking change, or {@code null}
     */
    Broken judge(StoredSubscription stored, JsonNode fields) {
        Schemas now = current.get(stored.name());
        Schemas made = schemasOf(fields);
        if (now == null || made == null) {
            return null;
        }
        List<Change> payload = EventCompatibility.breaking(made.payload(), now.payload(),
                Direction.PAYLOAD);
        List<Change> input = payload.isEmpty() ? EventCompatibility.breaking(made.input(),
                now.input(), Direction.INPUT) : List.of();
        if (payload.isEmpty() && input.isEmpty()) {
            return null;
        }
        return new Broken(stored.id(), stored.name(), text(fields, "principal"),
                payload.isEmpty() ? "inputSchema" : "payloadSchema",
                payload.isEmpty() ? input : payload);
    }

    /**
     * The stored subscriptions to event {@code name}, as the control port lists them: their
     * identity, principal, callback origin (scheme, host and port only: a path or query may hold
     * a token), times and cursor, never their secrets. One that cannot be opened is listed with
     * {@code "sealed": true}.
     */
    List<ObjectNode> describe(String name) {
        List<ObjectNode> views = new ArrayList<>();
        for (StoredSubscription stored : store.list(name)) {
            ObjectNode view = JSON.createObjectNode();
            view.put("id", stored.id());
            view.put("name", stored.name());
            view.put("createdAt", stored.createdAt().toString());
            if (stored.expiresAt() != null) {
                view.put("expiresAt", stored.expiresAt().toString());
            }
            JsonNode fields = fields(stored);
            if (fields == null) {
                view.put("sealed", true);
            } else {
                view.put("principal", text(fields, "principal"));
                view.put("callbackOrigin", origin(text(fields, "url")));
                view.put("cursor", cursor(stored, fields));
            }
            views.add(view);
        }
        return views;
    }

    /** The number of stored subscriptions to event {@code name}. */
    long count(String name) {
        return store.list(name).size();
    }

    /** The {@code scheme://host[:port]} of a callback URL, or {@code null}. */
    static String origin(String url) {
        if (url == null) {
            return null;
        }
        try {
            URI uri = URI.create(url);
            if (uri.getScheme() == null || uri.getHost() == null) {
                return null;
            }
            return uri.getScheme() + "://" + uri.getHost()
                    + (uri.getPort() < 0 ? "" : ":" + uri.getPort());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * The delivery cursor of a stored subscription: the one saved apart, else the one sealed, as
     * in a subscription stored before the cursor was kept apart.
     */
    private static String cursor(StoredSubscription stored, JsonNode fields) {
        return stored.cursor() != null ? stored.cursor() : text(fields, "cursor");
    }

    private static byte[] aad(String id) {
        return ("ikanos event subscription\n" + id).getBytes(StandardCharsets.UTF_8);
    }

    private static void putInstant(ObjectNode fields, String name, Instant value) {
        if (value != null) {
            fields.put(name, value.toString());
        }
    }

    private static String text(JsonNode fields, String name) {
        JsonNode value = fields.get(name);
        return value == null || value.isNull() ? null : value.asString();
    }

    private static Instant instant(JsonNode fields, String name) {
        String value = text(fields, name);
        return value == null ? null : Instant.parse(value);
    }
}
