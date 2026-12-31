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

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

import io.ikanos.durable.store.ClientEntry;
import io.ikanos.durable.store.ClientStateStore;

/**
 * Client state in the {@code client_state} table. Each write draws its version from the
 * {@code client_state_versions} sequence, so a version is never reused. Expiries are judged by the
 * clock given, or by the database's time when none is ({@link JdbcDatabase#timeOf}).
 */
final class JdbcClientStateStore implements ClientStateStore {

    private static final String COLUMNS = "namespace, state_key, payload, version, expires_at";

    private final JdbcDatabase database;
    /** The clock expiries are judged by, or {@code null} for the database's own time. */
    private final Clock clock;

    JdbcClientStateStore(JdbcDatabase database, Clock clock) {
        this.database = database;
        this.clock = clock;
    }

    @Override
    public Optional<ClientEntry> get(String namespace, String key) {
        return database.callSoon(c -> {
            Instant now = JdbcDatabase.timeOf(c, clock);
            try (PreparedStatement s = c.prepareStatement("SELECT payload, version, expires_at "
                    + "FROM client_state WHERE namespace = ? AND state_key = ? "
                    + "AND (expires_at IS NULL OR expires_at > ?)")) {
                s.setString(1, namespace);
                s.setString(2, key);
                JdbcDatabase.setInstant(s, 3, now);
                try (ResultSet rs = s.executeQuery()) {
                    return rs.next() ? Optional.of(new ClientEntry(rs.getBytes(1), rs.getLong(2),
                            JdbcDatabase.getInstant(rs, 3))) : Optional.<ClientEntry>empty();
                }
            }
        });
    }

    @Override
    public long put(String namespace, String key, byte[] value, Duration ttl) {
        return database.callSoon(c -> {
            Instant now = JdbcDatabase.timeOf(c, clock);
            long version = nextVersion(c);
            try (PreparedStatement s = c.prepareStatement(database.dialect().upsert(
                    "client_state", List.of("namespace", "state_key"), COLUMNS.split(", ")))) {
                bind(s, namespace, key, value, version, expiry(now, ttl));
                s.executeUpdate();
            }
            return version;
        });
    }

    @Override
    public OptionalLong compareAndSet(String namespace, String key, long expectedVersion,
            byte[] value, Duration ttl) {
        return database.callSoon(c -> {
            Instant now = JdbcDatabase.timeOf(c, clock);
            long version = nextVersion(c);
            Instant expiresAt = expiry(now, ttl);
            boolean written = expectedVersion == ABSENT
                    ? writeIfAbsent(c, namespace, key, value, version, expiresAt, now)
                    : replace(c, namespace, key, expectedVersion, value, version, expiresAt, now);
            return written ? OptionalLong.of(version) : OptionalLong.empty();
        });
    }

    /** Writes the entry if there is none or it expired, in one statement on a shared store. */
    private boolean writeIfAbsent(Connection c, String namespace, String key, byte[] value,
            long version, Instant expiresAt, Instant now) throws SQLException {
        if (database.dialect().isShared()) {
            try (PreparedStatement s = c.prepareStatement("INSERT INTO client_state (" + COLUMNS
                    + ") VALUES (?, ?, ?, ?, ?) ON CONFLICT (namespace, state_key) DO UPDATE SET "
                    + "payload = EXCLUDED.payload, version = EXCLUDED.version, "
                    + "expires_at = EXCLUDED.expires_at WHERE client_state.expires_at IS NOT NULL "
                    + "AND client_state.expires_at <= ?")) {
                bind(s, namespace, key, value, version, expiresAt);
                JdbcDatabase.setInstant(s, 6, now);
                return s.executeUpdate() == 1;
            }
        }
        // H2: one connection under a lock, so the read and the write never race.
        Long found = null;
        Instant foundExpiry = null;
        try (PreparedStatement s = c.prepareStatement("SELECT version, expires_at FROM "
                + "client_state WHERE namespace = ? AND state_key = ?")) {
            s.setString(1, namespace);
            s.setString(2, key);
            try (ResultSet rs = s.executeQuery()) {
                if (rs.next()) {
                    found = rs.getLong(1);
                    foundExpiry = JdbcDatabase.getInstant(rs, 2);
                }
            }
        }
        if (found == null) {
            try (PreparedStatement s = c.prepareStatement("INSERT INTO client_state (" + COLUMNS
                    + ") VALUES (?, ?, ?, ?, ?)")) {
                bind(s, namespace, key, value, version, expiresAt);
                return s.executeUpdate() == 1;
            }
        }
        if (foundExpiry == null || foundExpiry.isAfter(now)) {
            return false;
        }
        return replaceVersion(c, namespace, key, found, value, version, expiresAt);
    }

    /** Replaces the entry if it is live and still has {@code expectedVersion}. */
    private static boolean replace(Connection c, String namespace, String key,
            long expectedVersion, byte[] value, long version, Instant expiresAt, Instant now)
            throws SQLException {
        try (PreparedStatement s = c.prepareStatement("UPDATE client_state SET payload = ?, "
                + "version = ?, expires_at = ? WHERE namespace = ? AND state_key = ? "
                + "AND version = ? AND (expires_at IS NULL OR expires_at > ?)")) {
            s.setBytes(1, value);
            s.setLong(2, version);
            JdbcDatabase.setInstant(s, 3, expiresAt);
            s.setString(4, namespace);
            s.setString(5, key);
            s.setLong(6, expectedVersion);
            JdbcDatabase.setInstant(s, 7, now);
            return s.executeUpdate() == 1;
        }
    }

    private static boolean replaceVersion(Connection c, String namespace, String key,
            long expectedVersion, byte[] value, long version, Instant expiresAt)
            throws SQLException {
        try (PreparedStatement s = c.prepareStatement("UPDATE client_state SET payload = ?, "
                + "version = ?, expires_at = ? WHERE namespace = ? AND state_key = ? "
                + "AND version = ?")) {
            s.setBytes(1, value);
            s.setLong(2, version);
            JdbcDatabase.setInstant(s, 3, expiresAt);
            s.setString(4, namespace);
            s.setString(5, key);
            s.setLong(6, expectedVersion);
            return s.executeUpdate() == 1;
        }
    }

    @Override
    public boolean delete(String namespace, String key, long expectedVersion) {
        return database.callSoon(c -> {
            try (PreparedStatement s = c.prepareStatement("DELETE FROM client_state "
                    + "WHERE namespace = ? AND state_key = ? AND version = ?")) {
                s.setString(1, namespace);
                s.setString(2, key);
                s.setLong(3, expectedVersion);
                return s.executeUpdate() == 1;
            }
        });
    }

    @Override
    public int deleteExpired(int limit) {
        return database.callSoon(c -> {
            Instant now = JdbcDatabase.timeOf(c, clock);
            List<Object[]> expired = new ArrayList<>();
            try (PreparedStatement s = c.prepareStatement("SELECT namespace, state_key, version "
                    + "FROM client_state WHERE expires_at <= ? ORDER BY expires_at LIMIT ?")) {
                JdbcDatabase.setInstant(s, 1, now);
                s.setInt(2, limit);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        expired.add(new Object[] {rs.getString(1), rs.getString(2), rs.getLong(3)});
                    }
                }
            }
            int deleted = 0;
            // By version: an entry rewritten since it was listed is live again and stays.
            try (PreparedStatement s = c.prepareStatement("DELETE FROM client_state "
                    + "WHERE namespace = ? AND state_key = ? AND version = ?")) {
                for (Object[] entry : expired) {
                    s.setString(1, (String) entry[0]);
                    s.setString(2, (String) entry[1]);
                    s.setLong(3, (Long) entry[2]);
                    deleted += s.executeUpdate();
                }
            }
            return deleted;
        });
    }

    @Override
    public int backgroundWrites() {
        return database.backgroundWrites();
    }

    private long nextVersion(Connection c) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(
                "SELECT " + database.dialect().nextValue("client_state_versions"))) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static Instant expiry(Instant now, Duration ttl) {
        return ttl == null ? null : now.plus(ttl);
    }

    private static void bind(PreparedStatement s, String namespace, String key, byte[] value,
            long version, Instant expiresAt) throws SQLException {
        s.setString(1, namespace);
        s.setString(2, key);
        s.setBytes(3, value);
        s.setLong(4, version);
        JdbcDatabase.setInstant(s, 5, expiresAt);
    }
}
