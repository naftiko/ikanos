-- Schema version 4 (PostgreSQL): when each update of the signal inbox was delivered, so the engine
-- can purge the acknowledged updates it no longer needs (the buffers of MCP Events stateful
-- triggers) and an operator can see how old a pending one is. Rows delivered before it are dated
-- when the migration runs. Applied in one transaction, under the advisory lock, as V1.

ALTER TABLE inbox ADD COLUMN IF NOT EXISTS delivered_at TIMESTAMPTZ;
UPDATE inbox SET delivered_at = now() WHERE delivered_at IS NULL;
