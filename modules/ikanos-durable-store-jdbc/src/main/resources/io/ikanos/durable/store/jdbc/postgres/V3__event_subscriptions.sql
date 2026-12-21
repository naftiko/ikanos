-- Schema version 3 (PostgreSQL): the webhook subscriptions of the MCP events a capability serves.
-- The data is the subscription as the engine encodes and encrypts it, and the lease says which
-- replica delivers it. Applied in one transaction, under the advisory lock, as V1.

CREATE TABLE IF NOT EXISTS event_subscriptions (
    id VARCHAR(255) PRIMARY KEY,
    name VARCHAR(255) NOT NULL,
    data BYTEA NOT NULL,
    expires_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    lease_owner VARCHAR(255),
    lease_until TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS event_subscriptions_by_name ON event_subscriptions (name, created_at);
