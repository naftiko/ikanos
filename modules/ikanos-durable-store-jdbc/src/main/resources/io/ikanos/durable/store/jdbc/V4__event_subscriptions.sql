-- Schema version 4 (H2): the webhook subscriptions of the MCP events a capability serves. The
-- data is the subscription as the engine encodes and encrypts it, and the lease says which replica
-- delivers it. Every statement is restartable, as in V1.

CREATE TABLE IF NOT EXISTS event_subscriptions (
    id VARCHAR(255) PRIMARY KEY,
    name VARCHAR(255) NOT NULL,
    data VARBINARY NOT NULL,
    expires_at TIMESTAMP(9) WITH TIME ZONE,
    created_at TIMESTAMP(9) WITH TIME ZONE NOT NULL,
    lease_owner VARCHAR(255),
    lease_until TIMESTAMP(9) WITH TIME ZONE
);
CREATE INDEX IF NOT EXISTS event_subscriptions_by_name ON event_subscriptions (name, created_at);
