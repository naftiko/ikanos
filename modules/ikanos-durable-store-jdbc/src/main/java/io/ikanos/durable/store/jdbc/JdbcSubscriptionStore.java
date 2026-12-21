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
package io.ikanos.durable.store.jdbc;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import io.ikanos.durable.store.StoreFeature;
import io.ikanos.durable.store.StoredSubscription;
import io.ikanos.durable.store.SubscriptionStore;

/**
 * Webhook subscriptions in the {@code event_subscriptions} table. A put keeps the row's lease; a
 * claim takes the lease in one conditional update, so two replicas never both hold it.
 */
final class JdbcSubscriptionStore implements SubscriptionStore {

    private static final String COLUMNS = "id, name, data, expires_at, created_at";

    private final JdbcDatabase database;
    /** The clock to read time from, or {@code null} to read the database's own. */
    private final Clock clock;

    JdbcSubscriptionStore(JdbcDatabase database, Clock clock) {
        this.database = database;
        this.clock = clock;
    }

    @Override
    public Set<StoreFeature> features() {
        return EnumSet.of(StoreFeature.TRANSACTIONAL, StoreFeature.CONDITIONAL_WRITES,
                StoreFeature.DURABLE);
    }

    @Override
    public Optional<StoredSubscription> get(String id) {
        return database.call(c -> {
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT " + COLUMNS + " FROM event_subscriptions WHERE id = ?")) {
                s.setString(1, id);
                try (ResultSet rs = s.executeQuery()) {
                    return rs.next() ? Optional.of(read(rs)) : Optional.<StoredSubscription>empty();
                }
            }
        });
    }

    @Override
    public void put(StoredSubscription subscription) {
        database.call(c -> {
            // Only the subscription's own columns: the lease stays with whoever holds it
            try (PreparedStatement s = c.prepareStatement(database.dialect().upsert(
                    "event_subscriptions", List.of("id"), "id", "name", "data", "expires_at",
                    "created_at"))) {
                s.setString(1, subscription.id());
                s.setString(2, subscription.name());
                s.setBytes(3, subscription.value());
                JdbcDatabase.setInstant(s, 4, subscription.expiresAt());
                JdbcDatabase.setInstant(s, 5, subscription.createdAt());
                s.executeUpdate();
            }
            return null;
        });
    }

    @Override
    public boolean delete(String id) {
        return database.call(c -> {
            try (PreparedStatement s = c.prepareStatement(
                    "DELETE FROM event_subscriptions WHERE id = ?")) {
                s.setString(1, id);
                return s.executeUpdate() > 0;
            }
        });
    }

    @Override
    public List<StoredSubscription> list(String name) {
        return database.call(c -> {
            try (PreparedStatement s = c.prepareStatement("SELECT " + COLUMNS
                    + " FROM event_subscriptions WHERE name = ? ORDER BY created_at, id")) {
                s.setString(1, name);
                List<StoredSubscription> found = new ArrayList<>();
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        found.add(read(rs));
                    }
                }
                return found;
            }
        });
    }

    @Override
    public boolean claim(String id, String owner, Duration leaseFor) {
        return database.call(c -> {
            Instant now = JdbcDatabase.timeOf(c, clock);
            try (PreparedStatement s = c.prepareStatement("UPDATE event_subscriptions SET "
                    + "lease_owner = ?, lease_until = ? WHERE id = ? AND (lease_owner IS NULL "
                    + "OR lease_owner = ? OR lease_until <= ?)")) {
                s.setString(1, owner);
                JdbcDatabase.setInstant(s, 2, now.plus(leaseFor));
                s.setString(3, id);
                s.setString(4, owner);
                JdbcDatabase.setInstant(s, 5, now);
                return s.executeUpdate() > 0;
            }
        });
    }

    @Override
    public long purgeExpired(Instant before) {
        return database.call(c -> {
            try (PreparedStatement s = c.prepareStatement("DELETE FROM event_subscriptions "
                    + "WHERE expires_at IS NOT NULL AND expires_at < ?")) {
                JdbcDatabase.setInstant(s, 1, before);
                return (long) s.executeUpdate();
            }
        });
    }

    private static StoredSubscription read(ResultSet rs) throws SQLException {
        return new StoredSubscription(rs.getString("id"), rs.getString("name"),
                rs.getBytes("data"), JdbcDatabase.getInstant(rs, "expires_at"),
                JdbcDatabase.getInstant(rs, "created_at"));
    }
}
