-- Per-queue retry limit, and a delay before a nacked message can be consumed again.

-- Failed attempts before a message of this queue goes to the DLQ. NULL: miniqueue.redelivery.max-retries.
ALTER TABLE queue ADD COLUMN max_retries INTEGER
    CONSTRAINT chk_queue_max_retries CHECK (max_retries IS NULL OR max_retries BETWEEN 1 AND 100);

-- When a nacked message may be consumed again. NULL: right away.
ALTER TABLE message ADD COLUMN available_at TIMESTAMP(6);

-- The release job reads only delayed messages, which are few, so a partial index stays tiny.
CREATE INDEX idx_message_available_at ON message (available_at) WHERE available_at IS NOT NULL;