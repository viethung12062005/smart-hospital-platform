-- Outbox relay (SCH-32). A refused event keeps its retry time in the row, so the wait survives a
-- restart and is shared by all replicas. The column is nullable: an older image ignores it.
-- The relay holds a transaction on outbox while it waits for the broker. A waiting ALTER TABLE
-- makes every later booking queue behind it, so give up after 2 s: Flyway rolls the whole migration
-- back and the next start tries again. SET LOCAL ends with that transaction, so Flyway's
-- connection keeps its own search_path and lock_timeout.
SET LOCAL lock_timeout = '2s';
SET LOCAL search_path = scheduling, public;

ALTER TABLE outbox ADD COLUMN IF NOT EXISTS next_attempt_at timestamptz;

-- "Is there an older unpublished row of this subject?" without scanning the backlog.
CREATE INDEX IF NOT EXISTS ix_outbox_unpublished_subject
    ON outbox (subject, occurred_at, id) WHERE published_at IS NULL;

-- Failed rows only, so rows that never failed add nothing to these two.
-- Due retries, oldest retry time first.
CREATE INDEX IF NOT EXISTS ix_outbox_retry_due
    ON outbox (next_attempt_at, id) WHERE published_at IS NULL AND next_attempt_at IS NOT NULL;
-- Keeps the later events of a failed subject out of the claim window.
CREATE INDEX IF NOT EXISTS ix_outbox_retry_subject
    ON outbox (subject, occurred_at, id) WHERE published_at IS NULL AND next_attempt_at IS NOT NULL;
