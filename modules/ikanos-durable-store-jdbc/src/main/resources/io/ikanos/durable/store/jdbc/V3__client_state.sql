-- Schema version 3 (H2): the state the client side of a capability keeps (ClientStateStore), and
-- the end time the retention sweep reads. Rows written before version 2 take their creation time
-- as their last status change, as updatedAt already reported for them.

UPDATE executions SET updated_at = created_at WHERE updated_at IS NULL;
CREATE INDEX IF NOT EXISTS executions_by_end ON executions (status, updated_at);

-- One entry per consumed adapter namespace and key: an opaque payload, sealed by the engine, a
-- version drawn from client_state_versions by each write, and an expiry (none: never expires).
CREATE TABLE IF NOT EXISTS client_state (
    namespace VARCHAR(255) NOT NULL,
    state_key VARCHAR(1024) NOT NULL,
    payload VARBINARY NOT NULL,
    version BIGINT NOT NULL,
    expires_at TIMESTAMP(9) WITH TIME ZONE,
    PRIMARY KEY (namespace, state_key)
);
CREATE INDEX IF NOT EXISTS client_state_by_expiry ON client_state (expires_at);
CREATE SEQUENCE IF NOT EXISTS client_state_versions START WITH 1;
