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

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import io.ikanos.durable.store.ScheduleStore;
import io.ikanos.durable.store.StoreFeature;
import io.ikanos.durable.store.StoredSchedule;

/**
 * The schedules callers created, in the {@code schedules} table. A schedule is counted against
 * its owner's limit and inserted in one transaction, which on PostgreSQL first takes an advisory
 * lock on the owner and the flow, so replicas creating at once never pass the limit together. A
 * schedule moves to its next time in one conditional update.
 */
final class JdbcScheduleStore implements ScheduleStore {

    private static final String COLUMNS = "id, flow, owner, subject, client_id, form, expression,"
            + " timezone, next_at, expires_at, created_at, last_at, last_status, data";

    private final JdbcDatabase database;

    JdbcScheduleStore(JdbcDatabase database) {
        this.database = database;
    }

    @Override
    public Set<StoreFeature> features() {
        return EnumSet.of(StoreFeature.TRANSACTIONAL, StoreFeature.CONDITIONAL_WRITES,
                StoreFeature.DURABLE);
    }

    @Override
    public boolean create(StoredSchedule schedule, int maxPerOwner) {
        return database.call(c -> {
            if (database.dialect().isShared()) {
                // Held until this transaction ends: the count below is the one the insert goes by
                try (PreparedStatement s = c.prepareStatement(
                        "SELECT pg_advisory_xact_lock(?)")) {
                    s.setLong(1, lockKey(schedule.owner(), schedule.flow()));
                    s.execute();
                }
            }
            if (count(c, schedule.owner(), schedule.flow()) >= maxPerOwner
                    || exists(c, schedule.id())) {
                return false;
            }
            try (PreparedStatement s = c.prepareStatement("INSERT INTO schedules (" + COLUMNS
                    + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                s.setString(1, schedule.id());
                s.setString(2, schedule.flow());
                s.setString(3, schedule.owner());
                s.setString(4, schedule.subject());
                s.setString(5, schedule.clientId());
                s.setString(6, schedule.form());
                s.setString(7, schedule.expression());
                s.setString(8, schedule.timezone());
                JdbcDatabase.setInstant(s, 9, schedule.nextAt());
                JdbcDatabase.setInstant(s, 10, schedule.expiresAt());
                JdbcDatabase.setInstant(s, 11, schedule.createdAt());
                JdbcDatabase.setInstant(s, 12, schedule.lastAt());
                s.setString(13, schedule.lastStatus());
                s.setBytes(14, schedule.data());
                s.executeUpdate();
            }
            return true;
        });
    }

    private static long count(Connection c, String owner, String flow) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "SELECT COUNT(*) FROM schedules WHERE owner = ? AND flow = ?")) {
            s.setString(1, owner);
            s.setString(2, flow);
            try (ResultSet rs = s.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private static boolean exists(Connection c, String id) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT 1 FROM schedules WHERE id = ?")) {
            s.setString(1, id);
            try (ResultSet rs = s.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** The advisory lock of an owner's schedules on a flow: the start of a digest of both. */
    static long lockKey(String owner, String flow) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update("ikanos-schedules\n".getBytes(StandardCharsets.UTF_8));
            digest.update(flow.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) '\n');
            digest.update(owner.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.wrap(digest.digest()).getLong();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    @Override
    public Optional<StoredSchedule> get(String id) {
        return database.call(c -> {
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT " + COLUMNS + " FROM schedules WHERE id = ?")) {
                s.setString(1, id);
                try (ResultSet rs = s.executeQuery()) {
                    return rs.next() ? Optional.of(read(rs)) : Optional.<StoredSchedule>empty();
                }
            }
        });
    }

    @Override
    public boolean delete(String id) {
        return database.call(c -> {
            try (PreparedStatement s = c.prepareStatement("DELETE FROM schedules WHERE id = ?")) {
                s.setString(1, id);
                return s.executeUpdate() > 0;
            }
        });
    }

    @Override
    public List<StoredSchedule> listOwned(String owner, Collection<String> flows) {
        if (flows.isEmpty()) {
            return List.of();
        }
        List<String> names = List.copyOf(flows);
        return database.call(c -> {
            try (PreparedStatement s = c.prepareStatement("SELECT " + COLUMNS
                    + " FROM schedules WHERE owner = ? AND flow IN (" + marks(names.size())
                    + ") ORDER BY created_at, id")) {
                s.setString(1, owner);
                bind(s, 2, names);
                return readAll(s);
            }
        });
    }

    @Override
    public List<StoredSchedule> list(Collection<String> flows, int limit) {
        if (flows.isEmpty() || limit <= 0) {
            return List.of();
        }
        List<String> names = List.copyOf(flows);
        return database.call(c -> {
            try (PreparedStatement s = c.prepareStatement("SELECT " + COLUMNS
                    + " FROM schedules WHERE flow IN (" + marks(names.size())
                    + ") ORDER BY created_at, id LIMIT ?")) {
                bind(s, 1, names);
                s.setInt(names.size() + 1, limit);
                return readAll(s);
            }
        });
    }

    @Override
    public List<StoredSchedule> due(Collection<String> flows, Instant upTo, int limit) {
        if (flows.isEmpty() || limit <= 0) {
            return List.of();
        }
        List<String> names = List.copyOf(flows);
        return database.call(c -> {
            try (PreparedStatement s = c.prepareStatement("SELECT " + COLUMNS
                    + " FROM schedules WHERE next_at <= ? AND flow IN (" + marks(names.size())
                    + ") ORDER BY next_at, id LIMIT ?")) {
                JdbcDatabase.setInstant(s, 1, upTo);
                bind(s, 2, names);
                s.setInt(names.size() + 2, limit);
                return readAll(s);
            }
        });
    }

    @Override
    public Optional<Instant> earliest(Collection<String> flows) {
        if (flows.isEmpty()) {
            return Optional.empty();
        }
        List<String> names = List.copyOf(flows);
        return database.call(c -> {
            try (PreparedStatement s = c.prepareStatement("SELECT MIN(next_at) FROM schedules"
                    + " WHERE flow IN (" + marks(names.size()) + ")")) {
                bind(s, 1, names);
                try (ResultSet rs = s.executeQuery()) {
                    return rs.next() ? Optional.ofNullable(JdbcDatabase.getInstant(rs, 1))
                            : Optional.<Instant>empty();
                }
            }
        });
    }

    @Override
    public boolean advance(String id, Instant expectedNextAt, Instant nextAt, Instant lastAt,
            String lastStatus) {
        return database.call(c -> {
            try (PreparedStatement s = c.prepareStatement("UPDATE schedules SET next_at = ?,"
                    + " last_at = ?, last_status = ? WHERE id = ? AND next_at = ?")) {
                JdbcDatabase.setInstant(s, 1, nextAt);
                JdbcDatabase.setInstant(s, 2, lastAt);
                s.setString(3, lastStatus);
                s.setString(4, id);
                JdbcDatabase.setInstant(s, 5, expectedNextAt);
                return s.executeUpdate() > 0;
            }
        });
    }

    @Override
    public Map<String, Long> counts(Collection<String> flows) {
        if (flows.isEmpty()) {
            return Map.of();
        }
        List<String> names = List.copyOf(flows);
        return database.call(c -> {
            try (PreparedStatement s = c.prepareStatement("SELECT flow, COUNT(*) FROM schedules"
                    + " WHERE flow IN (" + marks(names.size()) + ") GROUP BY flow")) {
                bind(s, 1, names);
                Map<String, Long> counts = new LinkedHashMap<>();
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        counts.put(rs.getString(1), rs.getLong(2));
                    }
                }
                return counts;
            }
        });
    }

    @Override
    public long purgeExpired(Instant before, Collection<String> exceptFlows) {
        List<String> kept = List.copyOf(exceptFlows);
        return database.call(c -> {
            try (PreparedStatement s = c.prepareStatement(
                    "DELETE FROM schedules WHERE expires_at < ?" + (kept.isEmpty() ? ""
                            : " AND flow NOT IN (" + marks(kept.size()) + ")"))) {
                JdbcDatabase.setInstant(s, 1, before);
                bind(s, 2, kept);
                return (long) s.executeUpdate();
            }
        });
    }

    private static String marks(int count) {
        return java.util.stream.IntStream.range(0, count).mapToObj(i -> "?")
                .collect(Collectors.joining(", "));
    }

    private static void bind(PreparedStatement s, int from, List<String> values)
            throws SQLException {
        for (int i = 0; i < values.size(); i++) {
            s.setString(from + i, values.get(i));
        }
    }

    private static List<StoredSchedule> readAll(PreparedStatement s) throws SQLException {
        List<StoredSchedule> found = new ArrayList<>();
        try (ResultSet rs = s.executeQuery()) {
            while (rs.next()) {
                found.add(read(rs));
            }
        }
        return found;
    }

    private static StoredSchedule read(ResultSet rs) throws SQLException {
        return new StoredSchedule(rs.getString("id"), rs.getString("flow"),
                rs.getString("owner"), rs.getString("subject"), rs.getString("client_id"),
                rs.getString("form"), rs.getString("expression"), rs.getString("timezone"),
                JdbcDatabase.getInstant(rs, "next_at"), JdbcDatabase.getInstant(rs, "expires_at"),
                JdbcDatabase.getInstant(rs, "created_at"), JdbcDatabase.getInstant(rs, "last_at"),
                rs.getString("last_status"), rs.getBytes("data"));
    }
}
