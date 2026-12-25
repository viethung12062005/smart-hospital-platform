-- Partial index for OutboxRelay.CLAIM: lets PostgreSQL check whether an older unpublished row
-- exists for the same subject via an index lookup instead of scanning and sorting the full backlog (SCH-32).
CREATE INDEX IF NOT EXISTS ix_outbox_unpublished_subject
    ON outbox (subject, occurred_at, id) WHERE published_at IS NULL;
