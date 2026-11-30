-- Schema version 2 (H2): the time of an execution's last status change, so a task reports the same
-- lastUpdatedAt after a restart. Rows written before it have none: they report their creation time.

ALTER TABLE executions ADD COLUMN IF NOT EXISTS updated_at TIMESTAMP(9) WITH TIME ZONE;
