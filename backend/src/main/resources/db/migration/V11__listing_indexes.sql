-- Indexes for the paginated listings, newest first. PostgreSQL reads a B-tree backwards
-- just as fast, so ascending columns serve ORDER BY ... DESC.

-- GET /queues/{queue}/messages: one queue's messages by publish time
CREATE INDEX idx_message_queue_published_id ON message (queue_id, published_at, id);

-- GET /dashboard/dlq: dead messages only, so the index stays as small as the DLQ
CREATE INDEX idx_message_dead_published_id ON message (published_at, id) WHERE status = 'DEAD';