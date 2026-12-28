-- PIP-13: a dead letter keeps the unredacted record, encrypted, so that it can be requeued.
-- `payload` stays the redacted text shown in the UI. NULL: recorded before this version.
ALTER TABLE consumer_dead_letters ADD COLUMN raw_payload text;
ALTER TABLE consumer_dead_letters ADD COLUMN requeued_at timestamptz;
ALTER TABLE consumer_dead_letters ADD COLUMN requeued_by uuid;
