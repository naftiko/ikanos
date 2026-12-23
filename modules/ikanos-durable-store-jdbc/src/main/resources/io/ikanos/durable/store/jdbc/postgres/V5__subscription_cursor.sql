-- Schema version 5 (PostgreSQL): the delivery cursor of each webhook subscription, kept apart
-- from its encrypted data so that the replica delivering it saves its position in one conditional
-- update, without undoing a refresh another replica stored meanwhile. Rows stored before it keep
-- their cursor in their data until the first save. Applied in one transaction, under the advisory
-- lock, as V1.

ALTER TABLE event_subscriptions ADD COLUMN IF NOT EXISTS delivery_cursor TEXT;
