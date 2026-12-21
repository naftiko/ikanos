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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.store.EventLog;
import io.ikanos.durable.store.EventRecord;
import io.ikanos.durable.store.LoggedEvent;
import io.ikanos.durable.store.StoreFeature;

/**
 * Event log in the {@code event_log} table.
 *
 * <p><b>Append lock.</b> An appending transaction takes its sequences last, by raising the single
 * row of {@code event_log_head}, and that row stays locked until the transaction commits. A second
 * appending transaction waits on the row, then takes higher sequences: sequence order is commit
 * order. A reader reads the head first, then the events up to it, all of which have committed, so
 * a cursor never passes an event that commits later. Transactions that append no event never take
 * the lock.</p>
 */
final class JdbcEventLog implements EventLog {

    private final JdbcDatabase database;
    private final Clock clock;

    /**
     * @param clock the store time events are recorded at, or {@code null} for the database's
     */
    JdbcEventLog(JdbcDatabase database, Clock clock) {
        this.database = database;
        this.clock = clock;
    }

    @Override
    public Set<StoreFeature> features() {
        EnumSet<StoreFeature> features = EnumSet.of(StoreFeature.TRANSACTIONAL,
                StoreFeature.DURABLE);
        if (database.dialect().isShared()) {
            features.add(StoreFeature.SHARED);
        }
        return features;
    }

    @Override
    public List<Long> append(List<EventRecord> events) {
        List<EventRecord> toAppend = List.copyOf(events);
        if (toAppend.isEmpty()) {
            return List.of();
        }
        return database.call(c -> insert(c, null, toAppend));
    }

    /**
     * Appends {@code events} in the caller's transaction, as its last writes: the head row they
     * lock stays locked until the caller commits.
     *
     * @param executionId the execution whose journal append publishes them, or {@code null}
     * @return their sequences
     */
    List<Long> insert(Connection c, ExecutionId executionId, List<EventRecord> events)
            throws SQLException {
        int count = events.size();
        long last;
        try (PreparedStatement s = c.prepareStatement("UPDATE event_log_head SET last_sequence"
                + " = last_sequence + ? WHERE id = 1")) {
            s.setLong(1, count);
            if (s.executeUpdate() != 1) {
                throw new IllegalStateException("The event log has no head row");
            }
        }
        try (PreparedStatement s = c.prepareStatement(
                "SELECT last_sequence FROM event_log_head WHERE id = 1");
                ResultSet rs = s.executeQuery()) {
            rs.next();
            last = rs.getLong(1);
        }
        Instant now = JdbcDatabase.timeOf(c, clock);
        List<Long> sequences = new ArrayList<>(count);
        try (PreparedStatement s = c.prepareStatement("INSERT INTO event_log (sequence, event_id,"
                + " name, occurred_at, data, execution_id, recorded_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            long sequence = last - count;
            for (EventRecord event : events) {
                Objects.requireNonNull(event, "event");
                s.setLong(1, ++sequence);
                s.setString(2, event.eventId());
                s.setString(3, event.name());
                JdbcDatabase.setInstant(s, 4, event.timestamp());
                s.setBytes(5, event.data());
                s.setString(6, executionId == null ? null : executionId.value());
                JdbcDatabase.setInstant(s, 7, now);
                s.addBatch();
                sequences.add(sequence);
            }
            s.executeBatch();
        }
        return List.copyOf(sequences);
    }

    @Override
    public Page read(Set<String> names, long cursor, int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("A read returns at least one event: " + limit);
        }
        List<String> named = List.copyOf(names);
        return database.call(c -> {
            // The head first: every event up to it has committed, and none commits below it later
            long head;
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT last_sequence FROM event_log_head WHERE id = 1");
                    ResultSet rs = s.executeQuery()) {
                head = rs.next() ? rs.getLong(1) : 0;
            }
            List<LoggedEvent> events = new ArrayList<>();
            boolean more = false;
            try (PreparedStatement s = c.prepareStatement("SELECT sequence, recorded_at,"
                    + " event_id, name, occurred_at, data FROM event_log WHERE sequence > ?"
                    + " AND sequence <= ?" + nameFilter(named) + " ORDER BY sequence LIMIT ?")) {
                int index = 1;
                s.setLong(index++, cursor);
                s.setLong(index++, head);
                for (String name : named) {
                    s.setString(index++, name);
                }
                s.setInt(index, limit + 1);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        if (events.size() == limit) {
                            more = true;
                            break;
                        }
                        events.add(new LoggedEvent(rs.getLong(1),
                                JdbcDatabase.getInstant(rs, 2),
                                new EventRecord(rs.getString(3), rs.getString(4),
                                        JdbcDatabase.getInstant(rs, 5), rs.getBytes(6))));
                    }
                }
            }
            long next = more ? events.get(events.size() - 1).sequence()
                    : Math.max(cursor, head);
            return new Page(events, next, more, truncated(c, named, cursor));
        });
    }

    private static String nameFilter(List<String> names) {
        return names.isEmpty() ? ""
                : " AND name IN (" + String.join(", ", Collections.nCopies(names.size(), "?"))
                        + ")";
    }

    private static boolean truncated(Connection c, List<String> names, long cursor)
            throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT 1 FROM event_log_pruned WHERE"
                + " through_sequence > ?" + nameFilter(names))) {
            s.setLong(1, cursor);
            for (int i = 0; i < names.size(); i++) {
                s.setString(i + 2, names.get(i));
            }
            try (ResultSet rs = s.executeQuery()) {
                return rs.next();
            }
        }
    }

    @Override
    public long head() {
        return database.call(c -> {
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT last_sequence FROM event_log_head WHERE id = 1");
                    ResultSet rs = s.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        });
    }

    @Override
    public long prune(Instant now, Function<String, Retention> retention) {
        List<String> names = database.call(c -> {
            List<String> found = new ArrayList<>();
            try (PreparedStatement s = c.prepareStatement("SELECT DISTINCT name FROM event_log");
                    ResultSet rs = s.executeQuery()) {
                while (rs.next()) {
                    found.add(rs.getString(1));
                }
            }
            return found;
        });
        long dropped = 0;
        for (String name : names) {
            Retention kept = retention.apply(name);
            if (kept != null) {
                dropped += database.call(c -> prune(c, name, now, kept));
            }
        }
        return dropped;
    }

    /** Drops the events of one name that {@code kept} no longer keeps, in one transaction. */
    private long prune(Connection c, String name, Instant now, Retention kept)
            throws SQLException {
        // The highest sequence to drop: by age, then by count below the floor
        long through = 0;
        Instant ageCutoff = kept.ageCutoff(now);
        if (ageCutoff != null) {
            try (PreparedStatement s = c.prepareStatement("SELECT MAX(sequence) FROM event_log"
                    + " WHERE name = ? AND recorded_at < ?")) {
                s.setString(1, name);
                JdbcDatabase.setInstant(s, 2, ageCutoff);
                through = Math.max(through, single(s));
            }
        }
        if (kept.maxEvents() > 0) {
            // The newest event past the count to keep, if it is older than the floor
            try (PreparedStatement s = c.prepareStatement("SELECT sequence FROM event_log"
                    + " WHERE name = ? AND recorded_at < ? ORDER BY sequence DESC"
                    + " OFFSET ? ROWS FETCH FIRST 1 ROWS ONLY")) {
                s.setString(1, name);
                JdbcDatabase.setInstant(s, 2, kept.countCutoff(now));
                s.setLong(3, countAbove(c, name, kept.countCutoff(now), kept.maxEvents()));
                through = Math.max(through, single(s));
            }
        }
        if (through == 0) {
            return 0;
        }
        long dropped;
        try (PreparedStatement s = c.prepareStatement(
                "DELETE FROM event_log WHERE name = ? AND sequence <= ?")) {
            s.setString(1, name);
            s.setLong(2, through);
            dropped = s.executeUpdate();
        }
        try (PreparedStatement s = c.prepareStatement(database.dialect().upsert(
                "event_log_pruned", List.of("name"), "name", "through_sequence"))) {
            s.setString(1, name);
            s.setLong(2, through);
            s.executeUpdate();
        }
        return dropped;
    }

    /**
     * How many of a name's events older than {@code cutoff} to skip, newest first, before the
     * first one the count drops: the events to keep that are older than the cutoff.
     */
    private static long countAbove(Connection c, String name, Instant cutoff, long maxEvents)
            throws SQLException {
        long younger;
        try (PreparedStatement s = c.prepareStatement("SELECT COUNT(*) FROM event_log"
                + " WHERE name = ? AND recorded_at >= ?")) {
            s.setString(1, name);
            JdbcDatabase.setInstant(s, 2, cutoff);
            younger = single(s);
        }
        return Math.max(0, maxEvents - younger);
    }

    private static long single(PreparedStatement s) throws SQLException {
        try (ResultSet rs = s.executeQuery()) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }
}
