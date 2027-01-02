-- Schema version 6 (H2): the schedules callers create at run time on the flows that allow it.
-- The data is the flow's inputs as the engine encodes and encrypts them. The reader takes the
-- schedules by their next time, and an owner's are counted per flow when one is created. Every
-- statement is restartable, as in V1.

CREATE TABLE IF NOT EXISTS schedules (
    id VARCHAR(255) PRIMARY KEY,
    flow VARCHAR(255) NOT NULL,
    owner VARCHAR(2048) NOT NULL,
    subject VARCHAR(512),
    client_id VARCHAR(512),
    form VARCHAR(16) NOT NULL,
    expression VARCHAR(255) NOT NULL,
    timezone VARCHAR(64),
    next_at TIMESTAMP(9) WITH TIME ZONE NOT NULL,
    expires_at TIMESTAMP(9) WITH TIME ZONE NOT NULL,
    created_at TIMESTAMP(9) WITH TIME ZONE NOT NULL,
    last_at TIMESTAMP(9) WITH TIME ZONE,
    last_status VARCHAR(64),
    data VARBINARY NOT NULL
);
CREATE INDEX IF NOT EXISTS schedules_by_next ON schedules (next_at);
CREATE INDEX IF NOT EXISTS schedules_by_owner ON schedules (owner, flow);
CREATE INDEX IF NOT EXISTS schedules_by_expiry ON schedules (expires_at);
