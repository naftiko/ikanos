-- Schema version 5 (H2): when each update of the signal inbox was delivered, so the engine can
-- purge the acknowledged updates it no longer needs (the buffers of MCP Events stateful triggers)
-- and an operator can see how old a pending one is. Rows delivered before it are dated when the
-- migration runs. The column defaults to the time of the insert, so a replica still on the
-- previous version during a rolling upgrade dates its rows too. Every statement is restartable, as in V1.

ALTER TABLE inbox ADD COLUMN IF NOT EXISTS delivered_at TIMESTAMP(9) WITH TIME ZONE;
ALTER TABLE inbox ALTER COLUMN delivered_at SET DEFAULT CURRENT_TIMESTAMP;
UPDATE inbox SET delivered_at = CURRENT_TIMESTAMP WHERE delivered_at IS NULL;
