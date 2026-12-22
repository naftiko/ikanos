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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.store.ExecutionIndex;
import io.ikanos.durable.store.ExecutionRecord;
import io.ikanos.durable.store.ExecutionStatus;

/** Execution index in the {@code executions} and {@code execution_labels} tables. */
final class JdbcExecutionIndex implements ExecutionIndex {

    private static final String COLUMNS =
            "execution_id, spec_digest, entry, status, created_at, deadline";

    private static final String INSERT_COLUMNS = COLUMNS + ", updated_at";

    /** The terminal statuses, as the {@code status} column holds them. */
    private static final String TERMINAL = "('COMPLETED', 'FAILED', 'CANCELLED')";

    private final JdbcDatabase database;
    /** The clock the leases are judged by, or {@code null} for the database's own time. */
    private final Clock clock;

    JdbcExecutionIndex(JdbcDatabase database, Clock clock) {
        this.database = database;
        this.clock = clock;
    }

    @Override
    public boolean create(ExecutionRecord record) {
        JdbcDialect dialect = database.dialect();
        return database.call(c -> {
            // Shared: one atomic insert, so two replicas creating the same ID get one true.
            if (!dialect.isShared() && exists(c, record.executionId())) {
                return false;
            }
            String insert = dialect.isShared()
                    ? dialect.insertIfAbsent("executions", List.of("execution_id"),
                            INSERT_COLUMNS.split(", "))
                    : "INSERT INTO executions (" + INSERT_COLUMNS
                            + ") VALUES (?, ?, ?, ?, ?, ?, ?)";
            try (PreparedStatement s = c.prepareStatement(insert)) {
                s.setString(1, record.executionId().value());
                s.setString(2, record.specDigest());
                s.setString(3, record.entry());
                s.setString(4, record.status().name());
                JdbcDatabase.setInstant(s, 5, record.createdAt());
                JdbcDatabase.setInstant(s, 6, record.deadline());
                JdbcDatabase.setInstant(s, 7, record.createdAt());
                if (s.executeUpdate() == 0) {
                    return false;
                }
            }
            try (PreparedStatement s = c.prepareStatement("INSERT INTO execution_labels "
                    + "(execution_id, label_key, label_value) VALUES (?, ?, ?)")) {
                for (Map.Entry<String, String> label : record.labels().entrySet()) {
                    s.setString(1, record.executionId().value());
                    s.setString(2, label.getKey());
                    s.setString(3, label.getValue());
                    s.addBatch();
                }
                s.executeBatch();
            }
            return true;
        });
    }

    private static boolean exists(Connection c, ExecutionId id) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "SELECT 1 FROM executions WHERE execution_id = ?")) {
            s.setString(1, id.value());
            try (ResultSet rs = s.executeQuery()) {
                return rs.next();
            }
        }
    }

    @Override
    public Optional<ExecutionRecord> find(ExecutionId executionId) {
        return database.call(c -> {
            List<ExecutionRecord> found = select(c,
                    "SELECT " + COLUMNS + " FROM executions WHERE execution_id = ?",
                    s -> s.setString(1, executionId.value()));
            return found.stream().findFirst();
        });
    }

    @Override
    public Optional<Instant> updatedAt(ExecutionId executionId) {
        return database.call(c -> {
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT created_at, updated_at FROM executions WHERE execution_id = ?")) {
                s.setString(1, executionId.value());
                try (ResultSet rs = s.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.<Instant>empty();
                    }
                    Instant updated = JdbcDatabase.getInstant(rs, "updated_at");
                    return Optional.of(updated != null ? updated
                            : JdbcDatabase.getInstant(rs, "created_at"));
                }
            }
        });
    }

    @Override
    public void updateStatus(ExecutionId executionId, ExecutionStatus status) {
        database.call(c -> {
            try (PreparedStatement s = c.prepareStatement(
                    "UPDATE executions SET status = ?, updated_at = " + now()
                            + " WHERE execution_id = ?")) {
                int i = 1;
                s.setString(i++, status.name());
                if (clock != null) {
                    JdbcDatabase.setInstant(s, i++, clock.instant());
                }
                s.setString(i, executionId.value());
                s.executeUpdate();
            }
            return null;
        });
    }

    /**
     * The time a status change records: the clock's when one is given, so the retention sweep
     * reads the same time it judges by, or the database's.
     */
    private String now() {
        return clock == null ? "CURRENT_TIMESTAMP" : "?";
    }

    @Override
    public boolean compareAndSetStatus(ExecutionId executionId, ExecutionStatus expected,
            ExecutionStatus status) {
        return database.call(c -> {
            try (PreparedStatement s = c.prepareStatement(
                    "UPDATE executions SET status = ?, updated_at = " + now()
                            + " WHERE execution_id = ? AND status = ?")) {
                int i = 1;
                s.setString(i++, status.name());
                if (clock != null) {
                    JdbcDatabase.setInstant(s, i++, clock.instant());
                }
                s.setString(i++, executionId.value());
                s.setString(i, expected.name());
                return s.executeUpdate() == 1;
            }
        });
    }

    @Override
    public List<ExecutionRecord> list(ExecutionStatus status, int limit) {
        return database.call(c -> select(c, "SELECT " + COLUMNS + " FROM executions "
                + "WHERE status = ? ORDER BY created_at, execution_id LIMIT ?", s -> {
                    s.setString(1, status.name());
                    s.setInt(2, limit);
                }));
    }

    @Override
    public List<ExecutionRecord> listUnder(String prefix, ExecutionStatus status) {
        // The prefix is matched literally: its LIKE wildcards are escaped.
        String pattern = escapeLike(prefix) + "%";
        return database.call(c -> select(c, "SELECT " + COLUMNS + " FROM executions "
                + "WHERE status = ? AND execution_id LIKE ? ESCAPE '!' "
                + "ORDER BY created_at, execution_id", s -> {
                    s.setString(1, status.name());
                    s.setString(2, pattern);
                }));
    }

    @Override
    public List<ExecutionRecord> listLabelled(ExecutionStatus status, String key, String value,
            Instant createdBefore, int limit) {
        // Filtered and limited in the query, so labels are read for the listed executions only.
        String sql = "SELECT " + COLUMNS + " FROM executions e WHERE status = ? AND EXISTS "
                + "(SELECT 1 FROM execution_labels l WHERE l.execution_id = e.execution_id "
                + "AND l.label_key = ?" + (value != null ? " AND l.label_value = ?" : "") + ")"
                + (createdBefore != null ? " AND created_at < ?" : "")
                + " ORDER BY created_at, execution_id LIMIT ?";
        return database.call(c -> select(c, sql, s -> {
            int i = 1;
            s.setString(i++, status.name());
            s.setString(i++, key);
            if (value != null) {
                s.setString(i++, value);
            }
            if (createdBefore != null) {
                JdbcDatabase.setInstant(s, i++, createdBefore);
            }
            s.setInt(i, limit);
        }));
    }

    @Override
    public List<ExecutionRecord> listUnleased(ExecutionStatus status, String key, Instant now,
            int limit) {
        return unleased(status, key, now, limit, false);
    }

    @Override
    public List<ExecutionRecord> listUnleasedWithUpdates(ExecutionStatus status, String key,
            Instant now, int limit) {
        return unleased(status, key, now, limit, true);
    }

    private List<ExecutionRecord> unleased(ExecutionStatus status, String key, Instant now,
            int limit, boolean withUpdates) {
        // The leases and the inbox live in the same database: filtered in the query, so the
        // executions left out, however many, never take the place of one kept.
        String sql = "SELECT " + COLUMNS + " FROM executions e WHERE status = ? AND EXISTS "
                + "(SELECT 1 FROM execution_labels l WHERE l.execution_id = e.execution_id "
                + "AND l.label_key = ?) AND NOT EXISTS (SELECT 1 FROM leases s "
                + "WHERE s.execution_id = e.execution_id AND s.expires_at > ?)"
                + (withUpdates ? " AND EXISTS (SELECT 1 FROM inbox i WHERE i.execution_id = "
                        + "e.execution_id AND i.acknowledged = FALSE)" : "")
                + " ORDER BY created_at, execution_id LIMIT ?";
        return database.call(c -> {
            // Leases are judged by the store's time, as in the work queue: on a shared store
            // that is the database's, not the caller's, so a replica with a slow clock does
            // not delay a takeover.
            Instant at = clock == null ? JdbcDatabase.timeOf(c, null) : now;
            return select(c, sql, s -> {
                s.setString(1, status.name());
                s.setString(2, key);
                JdbcDatabase.setInstant(s, 3, at);
                s.setInt(4, limit);
            });
        });
    }

    @Override
    public List<ExecutionRecord> findByLabel(String key, String value) {
        return database.call(c -> select(c, "SELECT " + COLUMNS + " FROM executions e WHERE "
                + "EXISTS (SELECT 1 FROM execution_labels l WHERE l.execution_id = e.execution_id "
                + "AND l.label_key = ? AND l.label_value = ?) ORDER BY created_at, execution_id",
                s -> {
                    s.setString(1, key);
                    s.setString(2, value);
                }));
    }

    @Override
    public List<ExecutionId> listEnded(Duration retention, int limit) {
        return database.call(c -> {
            Instant cutoff = JdbcDatabase.timeOf(c, clock).minus(retention);
            List<ExecutionId> ended = new ArrayList<>();
            try (PreparedStatement s = c.prepareStatement("SELECT execution_id FROM executions "
                    + "WHERE status IN " + TERMINAL + " AND updated_at < ? "
                    + "AND execution_id NOT LIKE '%/%' ORDER BY updated_at, execution_id "
                    + "LIMIT ?")) {
                JdbcDatabase.setInstant(s, 1, cutoff);
                s.setInt(2, limit);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        ended.add(new ExecutionId(rs.getString(1)));
                    }
                }
            }
            return ended;
        });
    }

    @Override
    public boolean deleteEnded(ExecutionId root, Duration retention) {
        // The nested executions' IDs, matched literally: LIKE wildcards are escaped.
        String nested = escapeLike(root.value() + "/") + "%";
        return database.call(c -> {
            Instant cutoff = JdbcDatabase.timeOf(c, clock).minus(retention);
            // Conditional on status and end time: of two sweepers, one deletes the root.
            try (PreparedStatement s = c.prepareStatement("DELETE FROM executions "
                    + "WHERE execution_id = ? AND status IN " + TERMINAL + " AND updated_at < ?")) {
                s.setString(1, root.value());
                JdbcDatabase.setInstant(s, 2, cutoff);
                if (s.executeUpdate() == 0) {
                    return false;
                }
            }
            for (String table : List.of("execution_labels", "executions")) {
                try (PreparedStatement s = c.prepareStatement("DELETE FROM " + table
                        + " WHERE execution_id = ? OR execution_id LIKE ? ESCAPE '!'")) {
                    s.setString(1, root.value());
                    s.setString(2, nested);
                    s.executeUpdate();
                }
            }
            return true;
        });
    }

    private static String escapeLike(String value) {
        return value.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    @FunctionalInterface
    private interface Binder {
        void bind(PreparedStatement statement) throws SQLException;
    }

    private static List<ExecutionRecord> select(Connection c, String sql, Binder binder)
            throws SQLException {
        List<ExecutionRecord> records = new ArrayList<>();
        try (PreparedStatement s = c.prepareStatement(sql)) {
            binder.bind(s);
            try (ResultSet rs = s.executeQuery()) {
                while (rs.next()) {
                    ExecutionId id = new ExecutionId(rs.getString("execution_id"));
                    records.add(new ExecutionRecord(id, rs.getString("spec_digest"),
                            rs.getString("entry"), ExecutionStatus.valueOf(rs.getString("status")),
                            JdbcDatabase.getInstant(rs, "created_at"),
                            JdbcDatabase.getInstant(rs, "deadline"), null));
                }
            }
        }
        List<ExecutionRecord> withLabels = new ArrayList<>(records.size());
        for (ExecutionRecord r : records) {
            withLabels.add(new ExecutionRecord(r.executionId(), r.specDigest(), r.entry(),
                    r.status(), r.createdAt(), r.deadline(), labels(c, r.executionId())));
        }
        return withLabels;
    }

    private static Map<String, String> labels(Connection c, ExecutionId id) throws SQLException {
        Map<String, String> labels = new HashMap<>();
        try (PreparedStatement s = c.prepareStatement("SELECT label_key, label_value "
                + "FROM execution_labels WHERE execution_id = ?")) {
            s.setString(1, id.value());
            try (ResultSet rs = s.executeQuery()) {
                while (rs.next()) {
                    labels.put(rs.getString(1), rs.getString(2));
                }
            }
        }
        return labels;
    }
}
