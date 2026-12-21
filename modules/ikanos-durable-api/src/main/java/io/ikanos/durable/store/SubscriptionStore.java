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

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The webhook subscriptions of the events a capability serves (MCP Events, {@code
 * events/subscribe}), kept so that a subscription and its delivery position outlive the process
 * that took it.
 *
 * <p>A subscription is opaque bytes to the store, which the engine encodes and encrypts: it holds
 * the subscriber's signing secret. The store indexes it by identifier and event name, and keeps
 * its expiry so that expired ones can be dropped.</p>
 *
 * <p><b>Delivery lease.</b> One replica at a time delivers a subscription: {@link #claim} takes or
 * renews a time-bound lease on it, which another replica can take only once it expired. A store
 * of a single process grants every claim.</p>
 */
public interface SubscriptionStore {

    /** The features this store supports. */
    Set<StoreFeature> features();

    /** The subscription {@code id}, expired or not. */
    Optional<StoredSubscription> get(String id);

    /** Creates or replaces the subscription of its identifier; its lease, if any, stays. */
    void put(StoredSubscription subscription);

    /**
     * Removes a subscription and its lease.
     *
     * @return whether it was there
     */
    boolean delete(String id);

    /** The subscriptions to the event {@code name}, expired or not, oldest first. */
    List<StoredSubscription> list(String name);

    /**
     * Takes or renews the delivery lease of subscription {@code id} for {@code owner}, unless
     * another owner holds it past the store's current time.
     *
     * @param leaseFor how long the lease lasts from the store's current time
     * @return whether {@code owner} holds the lease now; {@code false} for an unknown subscription
     */
    boolean claim(String id, String owner, Duration leaseFor);

    /**
     * Removes the subscriptions that expired before {@code before}.
     *
     * @return how many were removed
     */
    long purgeExpired(Instant before);

    /**
     * A store for store sets that keep no subscriptions: every call fails, saying why.
     */
    static SubscriptionStore unsupported(String reason) {
        return new SubscriptionStore() {
            @Override
            public Set<StoreFeature> features() {
                return Set.of();
            }

            @Override
            public Optional<StoredSubscription> get(String id) {
                throw new UnsupportedOperationException(reason);
            }

            @Override
            public void put(StoredSubscription subscription) {
                throw new UnsupportedOperationException(reason);
            }

            @Override
            public boolean delete(String id) {
                throw new UnsupportedOperationException(reason);
            }

            @Override
            public List<StoredSubscription> list(String name) {
                throw new UnsupportedOperationException(reason);
            }

            @Override
            public boolean claim(String id, String owner, Duration leaseFor) {
                throw new UnsupportedOperationException(reason);
            }

            @Override
            public long purgeExpired(Instant before) {
                throw new UnsupportedOperationException(reason);
            }
        };
    }
}
