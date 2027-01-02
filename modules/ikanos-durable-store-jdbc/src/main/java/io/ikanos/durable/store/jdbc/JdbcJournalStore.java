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
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.NodePath;
import io.ikanos.durable.store.ConcurrentAppendException;
import io.ikanos.durable.store.EventRecord;
import io.ikanos.durable.store.JournalEntry;
import io.ikanos.durable.store.JournalStore;
import io.ikanos.durable.store.StoreFeature;

/**
 * Journal in the {@code journal} table, with each execution's last sequence and fencing token in
 * {@code journal_heads}. An append checks the head and inserts its entries in one transaction,
 * with the events it publishes, appended last to the {@link JdbcEventLog} (the outbox).
 */
final class JdbcJournalStore implements JournalStore {

    private final JdbcDatabase database;
    private final JdbcEventLog events;

    JdbcJournalStore(JdbcDatabase database, JdbcEventLog events) {
        this.database = database;
        this.events = events;
    }

    @Override
    public Set<StoreFeature> features() {
        EnumSet<StoreFeature> features = EnumSet.of(StoreFeature.TRANSACTIONAL,
                StoreFeature.CONDITIONAL_WRITES, StoreFeature.DURABLE);
        if (database.dialect().isShared()) {
            features.add(StoreFeature.SHARED);
        }
        return features;
    }

    @Override
    public void append(ExecutionId executionId, long expectedSequence, long fencingToken,
            List<JournalEntry> entries) throws ConcurrentAppendException {
        append(executionId, expectedSequence, fencingToken, entries, List.of());
    }

    @Override
    public void append(ExecutionId executionId, long expectedSequence, long fencingToken,
            List<JournalEntry> entries, List<EventRecord> published)
            throws ConcurrentAppendException {
        List<EventRecord> toPublish = published == null ? List.of() : List.copyOf(published);
        database.transact(c -> {
            long lastSequence = 0;
            long currentToken = Long.MIN_VALUE;
            try (PreparedStatement s = c.prepareStatement("SELECT last_sequence, fencing_token "
                    + "FROM journal_heads WHERE execution_id = ? FOR UPDATE")) {
                s.setString(1, executionId.value());
                try (ResultSet rs = s.executeQuery()) {
                    if (rs.next()) {
                        lastSequence = rs.getLong(1);
                        currentToken = rs.getLong(2);
                    }
                }
            }
            if (currentToken == Long.MIN_VALUE) {
                currentToken = enclosingToken(c, executionId);
            }
            if (fencingToken < currentToken) {
                throw new ConcurrentAppendException("Stale fencing token " + fencingToken
                        + " for " + executionId + "; current is " + currentToken);
            }
            if (lastSequence != expectedSequence) {
                throw new ConcurrentAppendException("Journal of " + executionId + " is at "
                        + lastSequence + ", not " + expectedSequence);
            }
            long next = expectedSequence + 1;
            for (JournalEntry entry : entries) {
                if (entry.sequence() != next++) {
                    throw new IllegalArgumentException(
                            "Entries must continue the journal without gaps: " + entry);
                }
            }
            insert(c, executionId, entries);
            try (PreparedStatement s = c.prepareStatement(database.dialect().upsert(
                    "journal_heads", List.of("execution_id"), "execution_id", "last_sequence",
                    "fencing_token"))) {
                s.setString(1, executionId.value());
                s.setLong(2, expectedSequence + entries.size());
                s.setLong(3, fencingToken);
                s.executeUpdate();
            }
            if (!toPublish.isEmpty()) {
                // Last, so the log's head row stays locked for the shortest time: to the commit
                events.insert(c, executionId, toPublish);
            }
            return null;
        });
    }

    /**
     * The highest fencing token on the journal heads of the executions {@code executionId} is
     * nested in (each {@code <id>} of which it is {@code <id>/...}), or {@link Long#MIN_VALUE}.
     * A journal that does not exist yet starts fenced as they are: taking a lease raises only the
     * nested heads that exist, so without this the owner a takeover replaced could still start
     * a nested journal under its old token. On PostgreSQL they are read with a share lock, in
     * ID order (an enclosing ID sorts before the IDs nested in it): a takeover fencing them
     * meanwhile is waited for, or waits for this append and then raises the head it creates.
     */
    private long enclosingToken(Connection c, ExecutionId executionId) throws SQLException {
        String id = executionId.value();
        List<String> enclosing = new ArrayList<>();
        for (int slash = id.indexOf('/'); slash >= 0; slash = id.indexOf('/', slash + 1)) {
            if (slash > 0) {
                enclosing.add(id.substring(0, slash));
            }
        }
        if (enclosing.isEmpty()) {
            return Long.MIN_VALUE;
        }
        long highest = Long.MIN_VALUE;
        try (PreparedStatement s = c.prepareStatement("SELECT fencing_token FROM journal_heads "
                + "WHERE execution_id IN (" + String.join(", ", Collections.nCopies(
                        enclosing.size(), "?")) + ") ORDER BY execution_id"
                // Locked outermost first, as a takeover locks them: no deadlock with it.
                + (database.dialect().isShared() ? " FOR SHARE" : ""))) {
            for (int i = 0; i < enclosing.size(); i++) {
                s.setString(i + 1, enclosing.get(i));
            }
            try (ResultSet rs = s.executeQuery()) {
                while (rs.next()) {
                    highest = Math.max(highest, rs.getLong(1));
                }
            }
        }
        return highest;
    }

    private static void insert(Connection c, ExecutionId executionId, List<JournalEntry> entries)
            throws SQLException, ConcurrentAppendException {
        try (PreparedStatement s = c.prepareStatement("INSERT INTO journal "
                + "(execution_id, sequence, kind, path, payload) VALUES (?, ?, ?, ?, ?)")) {
            for (JournalEntry entry : entries) {
                s.setString(1, executionId.value());
                s.setLong(2, entry.sequence());
                s.setString(3, entry.kind().name());
                s.setString(4, entry.path() == null ? null : entry.path().value());
                s.setBytes(5, entry.payload());
                s.addBatch();
            }
            s.executeBatch();
        } catch (SQLException e) {
            if (!isDuplicateKey(e)) {
                throw e;
            }
            // Another writer took the same sequence: the head check is the rule, this the backstop.
            throw new ConcurrentAppendException("Journal of " + executionId
                    + " already holds one of these sequences");
        }
    }

    /** Whether {@code e}, or a failure it chains, is a primary key violation (SQL state 23505). */
    static boolean isDuplicateKey(SQLException e) {
        for (SQLException current = e; current != null; current = current.getNextException()) {
            if (DUPLICATE_KEY.equals(current.getSQLState())) {
                return true;
            }
        }
        return e.getCause() instanceof SQLException cause && DUPLICATE_KEY.equals(cause.getSQLState());
    }

    private static final String DUPLICATE_KEY = "23505";

    @Override
    public List<JournalEntry> read(ExecutionId executionId) {
        return database.call(c -> {
            List<JournalEntry> entries = new ArrayList<>();
            try (PreparedStatement s = c.prepareStatement("SELECT sequence, kind, path, payload "
                    + "FROM journal WHERE execution_id = ? ORDER BY sequence")) {
                s.setString(1, executionId.value());
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        String path = rs.getString(3);
                        entries.add(new JournalEntry(rs.getLong(1),
                                JournalEntry.Kind.valueOf(rs.getString(2)),
                                path == null ? null : new NodePath(path), rs.getBytes(4)));
                    }
                }
            }
            return List.copyOf(entries);
        });
    }

    @Override
    public void truncate(ExecutionId executionId) {
        database.call(c -> {
            for (String table : List.of("journal", "journal_heads")) {
                try (PreparedStatement s = c.prepareStatement(
                        "DELETE FROM " + table + " WHERE execution_id = ?")) {
                    s.setString(1, executionId.value());
                    s.executeUpdate();
                }
            }
            return null;
        });
    }
}
