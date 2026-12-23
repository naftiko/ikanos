-- Schema version 6 (H2): the delivery cursor of each webhook subscription, kept apart from its
-- encrypted data so that the replica delivering it saves its position in one conditional update,
-- without undoing a refresh another replica stored meanwhile. Rows stored before it keep their
-- cursor in their data until the first save. Every statement is restartable, as in V1.

ALTER TABLE event_subscriptions ADD COLUMN IF NOT EXISTS delivery_cursor VARCHAR;
