-- When a message was acked or dead-lettered. The retention job deletes by this time.

-- The backfill below touches every settled row, which can take longer than the 10s every
-- connection allows. SET LOCAL lasts only for this migration's transaction.
SET LOCAL statement_timeout = '10min';

ALTER TABLE message ADD COLUMN settled_at TIMESTAMP(6);

-- Messages settled before this column existed: the closest time we have. unacked_at is the
-- last claim, at most one lease before the ack. A nack that dead-lettered a message cleared
-- unacked_at, so those fall back to published_at (they may be deleted a little early).
UPDATE message SET settled_at = COALESCE(unacked_at, published_at)
WHERE status IN ('ACKED', 'DEAD');

-- The retention job: settled messages of one status, oldest first
CREATE INDEX idx_message_settled ON message (status, settled_at) WHERE settled_at IS NOT NULL;

-- Messages settled by an instance that predates this column (during the rolling deploy).
-- Normally empty, so free to keep; the retention job uses it to give them a settled_at.
CREATE INDEX idx_message_settled_unknown ON message (status)
    WHERE settled_at IS NULL AND status IN ('ACKED', 'DEAD');