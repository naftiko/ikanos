-- Schema version 3 (H2): the event log of MCP Events, replacing the table V1 reserved, which was
-- never written. Its sequence is not an identity: each appending transaction takes its sequences
-- from the single row of event_log_head at its end and holds that row's lock until it commits, so
-- sequence order is commit order and a reader past a cursor never misses a later commit.
-- Every statement is restartable, as in V1.

DROP TABLE IF EXISTS event_log;

CREATE TABLE IF NOT EXISTS event_log (
    sequence BIGINT PRIMARY KEY,
    event_id VARCHAR(255) NOT NULL,
    name VARCHAR(255) NOT NULL,
    occurred_at TIMESTAMP(9) WITH TIME ZONE NOT NULL,
    data VARBINARY NOT NULL,
    -- The execution whose journal append published the event, if any.
    execution_id VARCHAR(255),
    recorded_at TIMESTAMP(9) WITH TIME ZONE NOT NULL
);
CREATE INDEX IF NOT EXISTS event_log_by_name ON event_log (name, sequence);
-- Retention selects each name's events by the time they were recorded.
CREATE INDEX IF NOT EXISTS event_log_by_age ON event_log (name, recorded_at);

-- The last sequence given: one row, the append lock.
CREATE TABLE IF NOT EXISTS event_log_head (
    id INTEGER PRIMARY KEY,
    last_sequence BIGINT NOT NULL
);
INSERT INTO event_log_head (id, last_sequence)
    SELECT 1, 0 WHERE NOT EXISTS (SELECT 1 FROM event_log_head);

-- The highest sequence retention dropped, per name: a reader whose cursor is below it missed
-- events.
CREATE TABLE IF NOT EXISTS event_log_pruned (
    name VARCHAR(255) PRIMARY KEY,
    through_sequence BIGINT NOT NULL
);
