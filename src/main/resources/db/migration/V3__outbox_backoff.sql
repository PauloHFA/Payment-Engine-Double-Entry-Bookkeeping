ALTER TABLE outbox_events
    ADD COLUMN IF NOT EXISTS next_attempt_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP;

DROP INDEX IF EXISTS idx_outbox_polling;
CREATE INDEX idx_outbox_polling
    ON outbox_events(status, next_attempt_at, created_at)
    WHERE status = 'PENDING';
