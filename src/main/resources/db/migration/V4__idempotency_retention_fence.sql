-- Unversioned submissions have no permanent revision fence and must remain in
-- the ledger indefinitely. Existing rows are intentionally conservative:
-- their safety cannot be established, so they remain protected (FALSE).
ALTER TABLE leaderboard_submit_idempotency
    ADD COLUMN IF NOT EXISTS revision_fenced BOOLEAN NOT NULL DEFAULT FALSE;

-- Only versioned REPLACE rows are eligible for age-based cleanup. Keeping this
-- partial index narrow avoids scanning the retained unversioned history.
DROP INDEX IF EXISTS leaderboard_submit_idempotency_seen_idx;
CREATE INDEX IF NOT EXISTS leaderboard_submit_idempotency_prunable_seen_idx
    ON leaderboard_submit_idempotency (seen_at)
    WHERE revision_fenced;
