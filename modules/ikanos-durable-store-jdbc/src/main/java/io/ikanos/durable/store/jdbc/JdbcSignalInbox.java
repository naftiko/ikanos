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
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.NodePath;
import io.ikanos.durable.store.SignalInbox;

/**
 * Signal inbox in the {@code inbox} table. A delivered update keeps its row once acknowledged,
 * so a second delivery for the same path is still refused, until purged; each row is dated
 * ({@code delivered_at}) by the store's time.
 */
final class JdbcSignalInbox implements SignalInbox {

    private final JdbcDatabase database;
    /** The clock that dates deliveries, or {@code null} for the database's own time. */
    private final Clock clock;

    JdbcSignalInbox(JdbcDatabase database, Clock clock) {
        this.database = database;
        this.clock = clock;
    }

    @Override
    public boolean deliver(ExecutionId executionId, NodePath path, byte[] payload) {
        JdbcDialect dialect = database.dialect();
        return database.call(c -> {
            // Shared: one atomic insert, so two replicas delivering the same update get one true.
            if (!dialect.isShared()) {
                try (PreparedStatement s = c.prepareStatement(
                        "SELECT 1 FROM inbox WHERE execution_id = ? AND path = ?")) {
                    s.setString(1, executionId.value());
                    s.setString(2, path.value());
                    try (ResultSet rs = s.executeQuery()) {
                        if (rs.next()) {
                            return false;
                        }
                    }
                }
            }
            Instant now = JdbcDatabase.timeOf(c, clock);
            try (PreparedStatement s = c.prepareStatement("INSERT INTO inbox (execution_id, "
                    + "path, delivered, payload, acknowledged, delivered_at) VALUES (?, ?, "
                    + dialect.nextValue("inbox_order") + ", ?, FALSE, ?)"
                    + (dialect.isShared() ? " ON CONFLICT (execution_id, path) DO NOTHING" : ""))) {
                s.setString(1, executionId.value());
                s.setString(2, path.value());
                s.setBytes(3, payload);
                JdbcDatabase.setInstant(s, 4, now);
                return s.executeUpdate() == 1;
            }
        });
    }

    @Override
    public Map<NodePath, byte[]> pending(ExecutionId executionId) {
        return database.call(c -> {
            Map<NodePath, byte[]> pending = new LinkedHashMap<>();
            try (PreparedStatement s = c.prepareStatement("SELECT path, payload FROM inbox "
                    + "WHERE execution_id = ? AND acknowledged = FALSE ORDER BY delivered")) {
                s.setString(1, executionId.value());
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        pending.put(new NodePath(rs.getString(1)), rs.getBytes(2));
                    }
                }
            }
            return pending;
        });
    }

    @Override
    public void acknowledge(ExecutionId executionId, NodePath path) {
        database.call(c -> {
            try (PreparedStatement s = c.prepareStatement("UPDATE inbox SET acknowledged = TRUE "
                    + "WHERE execution_id = ? AND path = ?")) {
                s.setString(1, executionId.value());
                s.setString(2, path.value());
                s.executeUpdate();
            }
            return null;
        });
    }

    @Override
    public List<Summary> summaries(String prefix, String after, int limit) {
        return database.call(c -> {
            List<Summary> summaries = new ArrayList<>();
            try (PreparedStatement s = c.prepareStatement("SELECT execution_id, "
                    + "SUM(CASE WHEN acknowledged THEN 0 ELSE 1 END), "
                    + "SUM(CASE WHEN acknowledged THEN 1 ELSE 0 END), "
                    + "MIN(CASE WHEN acknowledged THEN NULL ELSE delivered_at END), "
                    + "MAX(delivered_at) FROM inbox WHERE execution_id LIKE ? ESCAPE '!' "
                    + "AND execution_id >= ? AND execution_id > ? "
                    + "GROUP BY execution_id ORDER BY execution_id LIMIT ?")) {
                // The lower bound lets the primary key index skip the IDs before the prefix
                s.setString(1, like(prefix));
                s.setString(2, prefix);
                s.setString(3, after == null ? "" : after);
                s.setInt(4, limit);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        Instant last = JdbcDatabase.getInstant(rs, 5);
                        summaries.add(new Summary(new ExecutionId(rs.getString(1)),
                                rs.getLong(2), rs.getLong(3), JdbcDatabase.getInstant(rs, 4),
                                last == null ? Instant.EPOCH : last));
                    }
                }
            }
            return summaries;
        });
    }

    @Override
    public long purgeAcknowledged(String prefix, Instant before) {
        return database.call(c -> {
            try (PreparedStatement s = c.prepareStatement("DELETE FROM inbox WHERE "
                    + "execution_id LIKE ? ESCAPE '!' AND execution_id >= ? "
                    + "AND acknowledged = TRUE AND delivered_at < ?")) {
                s.setString(1, like(prefix));
                s.setString(2, prefix);
                JdbcDatabase.setInstant(s, 3, before);
                return (long) s.executeUpdate();
            }
        });
    }

    @Override
    public long clear(ExecutionId executionId) {
        return database.call(c -> {
            try (PreparedStatement s = c.prepareStatement(
                    "DELETE FROM inbox WHERE execution_id = ?")) {
                s.setString(1, executionId.value());
                return (long) s.executeUpdate();
            }
        });
    }

    /** The pattern matching the IDs that start with {@code prefix}, its wildcards escaped. */
    static String like(String prefix) {
        return prefix.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    }
}
