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
        // Read before the head row is locked: every statement made while it is held delays the
        // other emitting transactions of every replica
        Instant now = JdbcDatabase.timeOf(c, clock);
        long last = raiseHead(c, count);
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

    /**
     * Raises the head by {@code count}, locking its row until the transaction ends.
     *
     * @return the new head: the last of the {@code count} sequences taken
     */
    private long raiseHead(Connection c, int count) throws SQLException {
        if (database.dialect().isShared()) {
            // One round trip while the lock is held
            try (PreparedStatement s = c.prepareStatement("UPDATE event_log_head SET"
                    + " last_sequence = last_sequence + ? WHERE id = 1 RETURNING last_sequence")) {
                s.setLong(1, count);
                try (ResultSet rs = s.executeQuery()) {
                    if (!rs.next()) {
                        throw new IllegalStateException("The event log has no head row");
                    }
                    return rs.getLong(1);
                }
            }
        }
        // H2 runs every transaction on one connection: nothing waits on the row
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
            return rs.getLong(1);
        }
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
                // One more than the limit says whether there is more; long, as the limit may be
                // Integer.MAX_VALUE
                s.setLong(index, (long) limit + 1);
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

    /**
     * {@inheritDoc}
     *
     * <p>Without a clock of its own, this store records events at the database's time, so it
     * measures ages to the database's time too and ignores {@code now}: a replica whose clock runs
     * ahead of the database would otherwise drop events still inside their floor.</p>
     */
    @Override
    public long prune(Instant now, Function<String, Retention> retention) {
        Instant measuredTo = clock != null ? now
                : database.call(c -> JdbcDatabase.timeOf(c, null));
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
                dropped += database.call(c -> prune(c, name, measuredTo, kept));
            }
        }
        return dropped;
    }

    /**
     * Drops the events of one name that {@code kept} no longer keeps, in one transaction.
     *
     * <p>Each event is judged by its own {@code recorded_at}, never by its sequence: on PostgreSQL
     * an event is recorded at the start of its transaction and takes its sequence at the end, so a
     * younger event can hold a lower sequence than an older one, and must outlive it.</p>
     */
    private long prune(Connection c, String name, Instant now, Retention kept)
            throws SQLException {
        long dropped = 0;
        long through = 0;
        Instant ageCutoff = kept.ageCutoff(now);
        if (ageCutoff != null) {
            String older = " FROM event_log WHERE name = ? AND recorded_at < ?";
            long oldest = highest(c, older, name, ageCutoff, null);
            if (oldest > 0) {
                // Bounded by the sequence just read: an event that commits between the two
                // statements is left for the next prune rather than dropped uncounted
                String upTo = older + " AND sequence <= ?";
                through = Math.max(through, oldest);
                dropped += delete(c, upTo, name, ageCutoff, oldest);
            }
        }
        if (kept.maxEvents() > 0) {
            // The newest event past the count to keep: it and the older-numbered events below the
            // floor go, the younger ones stay whatever their sequence
            Instant countCutoff = kept.countCutoff(now);
            long past;
            try (PreparedStatement s = c.prepareStatement("SELECT sequence FROM event_log"
                    + " WHERE name = ? AND recorded_at < ? ORDER BY sequence DESC"
                    + " OFFSET ? ROWS FETCH FIRST 1 ROWS ONLY")) {
                s.setString(1, name);
                JdbcDatabase.setInstant(s, 2, countCutoff);
                s.setLong(3, countAbove(c, name, countCutoff, kept.maxEvents()));
                past = single(s);
            }
            if (past > 0) {
                String over = " FROM event_log WHERE name = ? AND recorded_at < ?"
                        + " AND sequence <= ?";
                through = Math.max(through, highest(c, over, name, countCutoff, past));
                dropped += delete(c, over, name, countCutoff, past);
            }
        }
        if (through == 0) {
            return dropped;
        }
        // The highest sequence dropped: a reader whose cursor is below it missed an event. It
        // never goes down: on PostgreSQL two replicas may prune at once without their deletes
        // meeting on a row lock, so the upsert keeps the greater value in one statement; H2
        // prunes under its single connection, so it reads the stored value first
        String upsert;
        if (database.dialect().isShared()) {
            upsert = "INSERT INTO event_log_pruned (name, through_sequence) VALUES (?, ?)"
                    + " ON CONFLICT (name) DO UPDATE SET through_sequence ="
                    + " GREATEST(event_log_pruned.through_sequence, EXCLUDED.through_sequence)";
        } else {
            try (PreparedStatement s = c.prepareStatement("SELECT through_sequence FROM"
                    + " event_log_pruned WHERE name = ?")) {
                s.setString(1, name);
                through = Math.max(through, single(s));
            }
            upsert = database.dialect().upsert("event_log_pruned", List.of("name"), "name",
                    "through_sequence");
        }
        try (PreparedStatement s = c.prepareStatement(upsert)) {
            s.setString(1, name);
            s.setLong(2, through);
            s.executeUpdate();
        }
        return dropped;
    }

    /** The highest sequence {@code from} (a FROM and WHERE clause) selects, or 0. */
    private static long highest(Connection c, String from, String name, Instant cutoff,
            Long sequence) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT MAX(sequence)" + from)) {
            bind(s, name, cutoff, sequence);
            return single(s);
        }
    }

    /** Deletes what {@code from} (a FROM and WHERE clause) selects. */
    private static long delete(Connection c, String from, String name, Instant cutoff,
            Long sequence) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("DELETE" + from)) {
            bind(s, name, cutoff, sequence);
            return s.executeUpdate();
        }
    }

    private static void bind(PreparedStatement s, String name, Instant cutoff, Long sequence)
            throws SQLException {
        s.setString(1, name);
        JdbcDatabase.setInstant(s, 2, cutoff);
        if (sequence != null) {
            s.setLong(3, sequence);
        }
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
