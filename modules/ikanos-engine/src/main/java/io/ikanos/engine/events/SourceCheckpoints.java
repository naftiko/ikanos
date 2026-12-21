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
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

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
 */
final class SourceCheckpoints {

    /** The name the checkpoints are kept under in the subscription store. */
    static final String NAME = "ikanos:source-checkpoint";

    private static final ObjectMapper MAPPER = IkanosMappers.json();
    private static final String CURSOR = "cursor";
    private static final String POLLED = "polled";

    private final SubscriptionStore store;
    private final Clock clock;
    private final String owner;
    private final Map<String, Optional<String>> memory = new ConcurrentHashMap<>();

    /**
     * @param store the store's subscriptions, or {@code null} to keep the checkpoints in memory
     * @param owner this process, as the holder of the leases it takes
     */
    SourceCheckpoints(SubscriptionStore store, Clock clock, String owner) {
        this.store = store;
        this.clock = clock;
        this.owner = owner;
    }

    /** Whether the checkpoints outlive the process. */
    boolean isStored() {
        return store != null;
    }

    static String id(String source) {
        return "source:" + source;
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
        java.time.Instant created = store.get(id).map(StoredSubscription::createdAt)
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
