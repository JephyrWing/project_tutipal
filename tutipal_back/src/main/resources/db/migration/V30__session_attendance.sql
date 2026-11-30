-- PT-135: class attendance. One row per (study session, student): first join, last leave, accumulated dwell time and
-- the currently open interval. "Present in class" = subscribed to /topic/sessions/{id}/events (the same signal as the
-- online dot, common/realtime/Presence). Duplicate tabs and reconnects share one row: an interval opens when the
-- student's first subscription appears and closes when the last one goes away. Absent = participant without a row.
-- Dangling intervals are closed on session end, on leave/kick and by a one-minute sweep (AttendanceTracker), which
-- closes rows of students no longer subscribed at last_seen_at (refreshed each sweep while connected).
-- Retention: rows of sessions that ended more than tutipal.attendance.retention-days ago are deleted hourly
-- (AttendanceRetention). Account withdrawal keeps the rows (PT-13: anonymize, keep records). V28/V29/V31 are other tracks.

CREATE TABLE session_attendance (
    session_id      BIGINT      NOT NULL REFERENCES study_sessions (id) ON DELETE CASCADE,
    user_id         BIGINT      NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    first_joined_at TIMESTAMPTZ NOT NULL,
    last_left_at    TIMESTAMPTZ,
    -- start of the open interval; NULL = not in class now
    open_since      TIMESTAMPTZ,
    -- last time the server saw the student subscribed (open, sweep); a sweep close ends the interval here
    last_seen_at    TIMESTAMPTZ NOT NULL,
    -- closed intervals only; the open one is added when it closes
    dwell_seconds   BIGINT      NOT NULL DEFAULT 0 CHECK (dwell_seconds >= 0),
    updated_at      TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (session_id, user_id),
    CHECK (open_since IS NULL OR open_since >= first_joined_at),
    CHECK (last_seen_at >= first_joined_at)
);

-- own history (GET /api/users/me/attendance)
CREATE INDEX idx_session_attendance_user ON session_attendance (user_id);
-- the sweep reads open intervals only
CREATE INDEX idx_session_attendance_open ON session_attendance (session_id) WHERE open_since IS NOT NULL;
