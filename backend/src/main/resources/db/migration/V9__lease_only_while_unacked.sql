-- A message holds a lease exactly while it is UNACKED. Clean up rows written before every
-- code path followed that rule, then let the database enforce it from now on.

-- 1. ACKED / DEAD / PENDING rows left with a lease by commit 7a49a86
UPDATE message SET lease_expires_at = NULL
WHERE status <> 'UNACKED' AND lease_expires_at IS NOT NULL;

-- 2. UNACKED rows claimed by pre-lease code: give them the old 10-minute rule
UPDATE message SET lease_expires_at = unacked_at + INTERVAL '600 seconds'
WHERE status = 'UNACKED' AND lease_expires_at IS NULL;

-- 3. Enforce it
ALTER TABLE message ADD CONSTRAINT chk_message_lease_only_while_unacked
    CHECK ((status = 'UNACKED') = (lease_expires_at IS NOT NULL));