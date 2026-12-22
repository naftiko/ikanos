-- Schema version 2 of the durable stores on PostgreSQL: the state the client side of a capability
-- keeps (ClientStateStore), and an index on the end time the retention sweep reads.

CREATE INDEX IF NOT EXISTS executions_by_end ON executions (status, updated_at);

-- One entry per consumed adapter namespace and key: an opaque payload, sealed by the engine, a
-- version drawn from client_state_versions by each write, and an expiry (none: never expires).
CREATE TABLE IF NOT EXISTS client_state (
    namespace VARCHAR(255) NOT NULL,
    state_key VARCHAR(1024) NOT NULL,
    payload BYTEA NOT NULL,
    version BIGINT NOT NULL,
    expires_at TIMESTAMPTZ,
    PRIMARY KEY (namespace, state_key)
);
CREATE INDEX IF NOT EXISTS client_state_by_expiry ON client_state (expires_at);
CREATE SEQUENCE IF NOT EXISTS client_state_versions START WITH 1;
