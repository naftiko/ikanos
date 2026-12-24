-- Schema version 5 (PostgreSQL): the schedules callers create at run time on the flows that allow
-- it. The data is the flow's inputs as the engine encodes and encrypts them. The reader takes the
-- schedules by their next time, and an owner's are counted per flow when one is created. Applied
-- in one transaction, under the advisory lock, as V1.

CREATE TABLE IF NOT EXISTS schedules (
    id VARCHAR(255) PRIMARY KEY,
    flow VARCHAR(255) NOT NULL,
    owner VARCHAR(2048) NOT NULL,
    subject VARCHAR(255),
    client_id VARCHAR(255),
    form VARCHAR(16) NOT NULL,
    expression VARCHAR(255) NOT NULL,
    timezone VARCHAR(64),
    next_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    last_at TIMESTAMPTZ,
    last_status VARCHAR(64),
    data BYTEA NOT NULL
);
CREATE INDEX IF NOT EXISTS schedules_by_next ON schedules (next_at);
CREATE INDEX IF NOT EXISTS schedules_by_owner ON schedules (owner, flow);
CREATE INDEX IF NOT EXISTS schedules_by_expiry ON schedules (expires_at);
