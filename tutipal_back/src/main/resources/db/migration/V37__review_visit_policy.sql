-- PT-129 10953/10963: preserve historical rows and old aggregates, start fresh visit counters.
ALTER TABLE review_items
    ADD COLUMN legacy_seen_count INTEGER,
    ADD COLUMN legacy_seen_seconds INTEGER,
    ADD COLUMN visit_window_start TIMESTAMPTZ,
    ADD COLUMN visit_last_seen TIMESTAMPTZ;
UPDATE review_items SET legacy_seen_count = seen_count, legacy_seen_seconds = seen_seconds,
    seen_count = 0, seen_seconds = 0;

-- Per-account idempotency receipts (no screen text/image). Retained for 30 days on the next observation.
-- Independent of item deletion so a retried deleted observation cannot recreate its old data.
CREATE TABLE review_observations (
    user_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    observation_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (user_id, observation_id)
);
CREATE INDEX idx_review_observations_age ON review_observations(user_id, created_at);
