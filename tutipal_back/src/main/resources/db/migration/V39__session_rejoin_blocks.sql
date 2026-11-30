-- PT-15: block only the account and occurrence affected by a successful teacher removal.
CREATE TABLE session_rejoin_blocks (
    session_id BIGINT NOT NULL REFERENCES study_sessions (id) ON DELETE CASCADE,
    user_id    BIGINT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    PRIMARY KEY (session_id, user_id)
);

CREATE INDEX idx_session_rejoin_blocks_user ON session_rejoin_blocks (user_id);
