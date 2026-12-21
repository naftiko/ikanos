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

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

import org.restlet.ext.mcp.McpEventSubscription;
import org.restlet.ext.mcp.McpEventSubscriptionStore;

import io.ikanos.durable.store.StoredSubscription;
import io.ikanos.durable.store.SubscriptionStore;
import io.ikanos.spec.util.IkanosMappers;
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
 * its client subscribes again on its next refresh.</p>
 *
 * <p>One replica at a time delivers a subscription. Restlet's events extension picks up the
 * stored subscriptions no pump of its delivers ({@link #list}); this store lists only those
 * whose delivery lease this replica holds or can take, and takes the lease of a subscription it
 * stores, so the replica that took a subscription delivers it until it stops, and another one
 * takes it over once the lease expired.</p>
 */
public final class StoredSubscriptions implements McpEventSubscriptionStore {

    /** How long a delivery lease lasts; renewed each time the subscriptions are listed. */
    static final Duration LEASE = Duration.ofMinutes(3);

    private static final Logger LOGGER = Logger.getLogger(StoredSubscriptions.class.getName());
    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SubscriptionStore store;
    private final SecretKey key;
    private final String owner;
    private final EventAccess access;

    /**
     * @param key the capability's sealing key
     * @param owner this replica, the owner of the delivery leases it takes
     * @param access the grants a subscription keeps, restored when it is read
     */
    public StoredSubscriptions(SubscriptionStore store, SecretKey key, String owner,
            EventAccess access) {
        this.store = store;
        this.key = key;
        this.owner = owner;
        this.access = access;
    }

    @Override
    public boolean isDurable() {
        return true;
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
                    seal(subscription), subscription.expiresAt(), subscription.createdAt()));
            store.claim(subscription.id(), owner, LEASE);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public Mono<Boolean> delete(String id) {
        return Mono.fromCallable(() -> store.delete(id)).subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public Flux<McpEventSubscription> list(String name) {
        return Mono.fromCallable(() -> {
            List<McpEventSubscription> delivered = new ArrayList<>();
            for (StoredSubscription stored : store.list(name)) {
                if (store.claim(stored.id(), owner, LEASE)) {
                    open(stored).ifPresent(delivered::add);
                }
            }
            return delivered;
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
        try {
            byte[] iv = new byte[IV_BYTES];
            RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(aad(subscription.id()));
            byte[] sealed = cipher.doFinal(JSON.writeValueAsBytes(fields));
            return ByteBuffer.allocate(iv.length + sealed.length).put(iv).put(sealed).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot seal an event subscription", e);
        }
    }

    /** The subscription a stored record holds, or empty when it cannot be opened. */
    @SuppressWarnings("unchecked")
    Optional<McpEventSubscription> open(StoredSubscription stored) {
        JsonNode fields;
        try {
            byte[] bytes = stored.value();
            if (bytes.length <= IV_BYTES) {
                throw new GeneralSecurityException("Too short");
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, bytes, 0,
                    IV_BYTES));
            cipher.updateAAD(aad(stored.id()));
            fields = JSON.readTree(cipher.doFinal(bytes, IV_BYTES, bytes.length - IV_BYTES));
        } catch (GeneralSecurityException | RuntimeException e) {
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
                instant(fields, "createdAt"), text(fields, "cursor"));
        access.restore(subscription.principal(), subscription.name(),
                instant(fields, "grantUntil"));
        return Optional.of(subscription);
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
