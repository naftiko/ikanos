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
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import io.ikanos.durable.store.StoreFeature;
import io.ikanos.durable.store.StoredSubscription;
import io.ikanos.durable.store.SubscriptionStore;

/** Webhook subscriptions in process memory; leases expire on the given clock. */
final class MemorySubscriptionStore implements SubscriptionStore {

    private record Lease(String owner, Instant until) {
    }

    private final Clock clock;
    private final Map<String, StoredSubscription> subscriptions = new LinkedHashMap<>();
    private final Map<String, Lease> leases = new LinkedHashMap<>();

    MemorySubscriptionStore(Clock clock) {
        this.clock = clock;
    }

    @Override
    public Set<StoreFeature> features() {
        return EnumSet.of(StoreFeature.CONDITIONAL_WRITES);
    }

    @Override
    public synchronized Optional<StoredSubscription> get(String id) {
        return Optional.ofNullable(subscriptions.get(id));
    }

    @Override
    public synchronized void put(StoredSubscription subscription) {
        StoredSubscription stored = subscriptions.get(subscription.id());
        if (stored != null && stored.cursor() != null
                && stored.createdAt().equals(subscription.createdAt())) {
            // The cursor saved apart stays: the one given was read before it moved
            subscription = new StoredSubscription(subscription.id(), subscription.name(),
                    subscription.value(), subscription.expiresAt(), subscription.createdAt(),
                    stored.cursor());
        }
        subscriptions.put(subscription.id(), subscription);
    }

    @Override
    public synchronized boolean updateCursor(String id, String owner, String cursor) {
        StoredSubscription stored = subscriptions.get(id);
        Lease held = leases.get(id);
        if (stored == null || held != null && !held.owner().equals(owner)) {
            return false;
        }
        subscriptions.put(id, new StoredSubscription(id, stored.name(), stored.value(),
                stored.expiresAt(), stored.createdAt(), cursor));
        return true;
    }

    @Override
    public synchronized boolean delete(String id) {
        leases.remove(id);
        return subscriptions.remove(id) != null;
    }

    @Override
    public synchronized List<StoredSubscription> list(String name) {
        return subscriptions.values().stream().filter(s -> s.name().equals(name))
                .sorted(Comparator.comparing(StoredSubscription::createdAt)
                        .thenComparing(StoredSubscription::id))
                .toList();
    }

    @Override
    public synchronized boolean claim(String id, String owner, Duration leaseFor) {
        if (!subscriptions.containsKey(id)) {
            return false;
        }
        Instant now = clock.instant();
        Lease held = leases.get(id);
        if (held != null && !held.owner().equals(owner) && held.until().isAfter(now)) {
            return false;
        }
        leases.put(id, new Lease(owner, now.plus(leaseFor)));
        return true;
    }

    @Override
    public synchronized long purgeExpired(Instant before) {
        List<String> expired = subscriptions.values().stream()
                .filter(s -> s.expiresAt() != null && s.expiresAt().isBefore(before))
                .map(StoredSubscription::id).toList();
        expired.forEach(this::delete);
        return expired.size();
    }
}
