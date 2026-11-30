package com.my.tutipal_back.attendance;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.my.tutipal_back.common.realtime.Presence.Online;

/**
 * PT-135 session_attendance (V30). Every write is one conditional statement, so concurrent joins of the same student
 * (two tabs, reconnect) cannot create two rows or lose an interval: INSERT ... ON CONFLICT keeps one row, and a close
 * only applies while an interval is open.
 */
@Repository
class AttendanceStore {

    /** Seconds from open_since to :at, never negative. */
    private static final String INTERVAL_SECONDS =
            "GREATEST(0, FLOOR(EXTRACT(EPOCH FROM (CAST(:at AS TIMESTAMPTZ) - open_since))))::BIGINT";

    /**
     * Opens an interval (or keeps the open one) for a STUDENT participant of a running session; also refreshes
     * last_seen_at. Teachers, non-participants and ended sessions insert nothing.
     */
    private static final String OPEN = """
            INSERT INTO session_attendance (session_id, user_id, first_joined_at, open_since, last_seen_at, updated_at)
            SELECT p.session_id, p.user_id, CAST(:now AS TIMESTAMPTZ), CAST(:now AS TIMESTAMPTZ),
                   CAST(:now AS TIMESTAMPTZ), CAST(:now AS TIMESTAMPTZ)
            FROM session_participants p JOIN study_sessions s ON s.id = p.session_id
            WHERE p.session_id = :s AND p.user_id = :u AND p.role = 'STUDENT' AND s.ended_at IS NULL
            ON CONFLICT (session_id, user_id) DO UPDATE SET
                open_since = COALESCE(session_attendance.open_since, EXCLUDED.open_since),
                last_seen_at = GREATEST(session_attendance.last_seen_at, EXCLUDED.last_seen_at),
                updated_at = EXCLUDED.updated_at
            """;

    private final JdbcClient jdbc;
    private final SessionStartTimeResolver start;

    AttendanceStore(JdbcClient jdbc, SessionStartTimeResolver start) {
        this.jdbc = jdbc;
        this.start = start;
    }

    int open(long sessionId, long userId, Instant now) {
        return jdbc.sql(OPEN).param("s", sessionId).param("u", userId).param("now", time(now)).update();
    }

    /** Closes the open interval at {@code at} (a disconnect seen now). 0 = nothing was open. */
    int close(long sessionId, long userId, Instant at) {
        return jdbc.sql("UPDATE session_attendance SET dwell_seconds = dwell_seconds + " + INTERVAL_SECONDS + ","
                        + " last_left_at = GREATEST(open_since, CAST(:at AS TIMESTAMPTZ)),"
                        + " last_seen_at = GREATEST(last_seen_at, CAST(:at AS TIMESTAMPTZ)),"
                        + " open_since = NULL, updated_at = CAST(:at AS TIMESTAMPTZ)"
                        + " WHERE session_id = :s AND user_id = :u AND open_since IS NOT NULL")
                .param("s", sessionId).param("u", userId).param("at", time(at)).update();
    }

    /** Sweep close of a lost disconnect: the interval ends when the student was last seen, not now. */
    int closeAtLastSeen(long sessionId, long userId, Instant now) {
        return jdbc.sql("UPDATE session_attendance SET"
                        + " dwell_seconds = dwell_seconds"
                        + " + GREATEST(0, FLOOR(EXTRACT(EPOCH FROM (last_seen_at - open_since))))::BIGINT,"
                        + " last_left_at = GREATEST(open_since, last_seen_at), open_since = NULL,"
                        + " updated_at = CAST(:now AS TIMESTAMPTZ)"
                        + " WHERE session_id = :s AND user_id = :u AND open_since IS NOT NULL")
                .param("s", sessionId).param("u", userId).param("now", time(now)).update();
    }

    /** Closes open intervals of ended sessions at the session's ended_at; {@code sessionId} null = every session. */
    private static final String CLOSE_ENDED = "UPDATE session_attendance a SET"
            + " dwell_seconds = a.dwell_seconds"
            + " + GREATEST(0, FLOOR(EXTRACT(EPOCH FROM (s.ended_at - a.open_since))))::BIGINT,"
            + " last_left_at = GREATEST(a.open_since, s.ended_at),"
            + " last_seen_at = GREATEST(a.last_seen_at, s.ended_at),"
            + " open_since = NULL, updated_at = CAST(:now AS TIMESTAMPTZ)"
            + " FROM study_sessions s"
            + " WHERE s.id = a.session_id AND s.ended_at IS NOT NULL AND a.open_since IS NOT NULL";

    /** Session end: close every open interval of the session at its ended_at. */
    int closeSession(long sessionId, Instant now) {
        return jdbc.sql(CLOSE_ENDED + " AND a.session_id = :s")
                .param("s", sessionId).param("now", time(now)).update();
    }

    /**
     * Safety net of the sweep: intervals still open in an ended session (a join racing the end) close at ended_at,
     * and those of students who are no longer participants (leave/kick racing a join) close at last_seen_at.
     */
    int closeIneligible(Instant now) {
        int ended = jdbc.sql(CLOSE_ENDED).param("now", time(now)).update();
        int removed = jdbc.sql("UPDATE session_attendance a SET"
                        + " dwell_seconds = a.dwell_seconds"
                        + " + GREATEST(0, FLOOR(EXTRACT(EPOCH FROM (a.last_seen_at - a.open_since))))::BIGINT,"
                        + " last_left_at = GREATEST(a.open_since, a.last_seen_at),"
                        + " open_since = NULL, updated_at = CAST(:now AS TIMESTAMPTZ)"
                        + " WHERE a.open_since IS NOT NULL AND NOT EXISTS (SELECT 1 FROM session_participants p"
                        + " WHERE p.session_id = a.session_id AND p.user_id = a.user_id)")
                .param("now", time(now)).update();
        return ended + removed;
    }

    List<Online> openIntervals() {
        return jdbc.sql("SELECT session_id, user_id FROM session_attendance WHERE open_since IS NOT NULL")
                .query((rs, n) -> new Online(rs.getLong("session_id"), rs.getLong("user_id")))
                .list();
    }

    record SessionTimes(Instant startedAt, Instant endedAt) {
    }

    Optional<SessionTimes> sessionTimes(long sessionId) {
        return jdbc.sql("SELECT " + start.startSql("s") + " AS started_at, s.ended_at FROM study_sessions s"
                        + " WHERE s.id = :s")
                .param("s", sessionId)
                .query((rs, n) -> new SessionTimes(instant(rs, "started_at"), instant(rs, "ended_at")))
                .optional();
    }

    record Row(long userId, boolean participant, Instant firstJoinedAt, Instant lastLeftAt, Instant openSince,
               long dwellSeconds) {
    }

    /**
     * Current STUDENT participants (with or without a row: no row = absent) plus students who have a row but are no
     * longer participants (left or were removed). Participants first in join order, then the others.
     */
    List<Row> roster(long sessionId) {
        return jdbc.sql("""
                        SELECT p.user_id, TRUE AS participant, a.first_joined_at, a.last_left_at, a.open_since,
                               COALESCE(a.dwell_seconds, 0) AS dwell_seconds, p.id AS ord
                        FROM session_participants p
                        LEFT JOIN session_attendance a ON a.session_id = p.session_id AND a.user_id = p.user_id
                        WHERE p.session_id = :s AND p.role = 'STUDENT'
                        UNION ALL
                        SELECT a.user_id, FALSE, a.first_joined_at, a.last_left_at, a.open_since, a.dwell_seconds,
                               NULL
                        FROM session_attendance a
                        WHERE a.session_id = :s AND NOT EXISTS (SELECT 1 FROM session_participants p
                              WHERE p.session_id = a.session_id AND p.user_id = a.user_id)
                        ORDER BY participant DESC, ord ASC NULLS LAST, first_joined_at ASC, user_id ASC
                        """)
                .param("s", sessionId)
                .query((rs, n) -> new Row(rs.getLong("user_id"), rs.getBoolean("participant"),
                        instant(rs, "first_joined_at"), instant(rs, "last_left_at"), instant(rs, "open_since"),
                        rs.getLong("dwell_seconds")))
                .list();
    }

    record HistoryRow(long sessionId, String title, Instant startedAt, Instant endedAt, Instant firstJoinedAt,
                      Instant openSince, long dwellSeconds) {
    }

    /**
     * Sessions where the user is a STUDENT participant or has a row, still within retention (running, or ended at or
     * after {@code endedSince}), newest start first.
     */
    List<HistoryRow> history(long userId, Instant endedSince, int limit) {
        String started = start.startSql("s");
        return jdbc.sql("SELECT s.id, s.title, " + started + " AS started_at, s.ended_at, a.first_joined_at,"
                        + " a.open_since, COALESCE(a.dwell_seconds, 0) AS dwell_seconds"
                        + " FROM study_sessions s"
                        + " LEFT JOIN session_attendance a ON a.session_id = s.id AND a.user_id = :u"
                        + " WHERE (a.user_id IS NOT NULL OR EXISTS (SELECT 1 FROM session_participants p"
                        + "        WHERE p.session_id = s.id AND p.user_id = :u AND p.role = 'STUDENT'))"
                        + " AND (s.ended_at IS NULL OR s.ended_at >= CAST(:since AS TIMESTAMPTZ))"
                        + " ORDER BY started_at DESC, s.id DESC LIMIT :limit")
                .param("u", userId).param("since", time(endedSince)).param("limit", limit)
                .query((rs, n) -> new HistoryRow(rs.getLong("id"), rs.getString("title"), instant(rs, "started_at"),
                        instant(rs, "ended_at"), instant(rs, "first_joined_at"), instant(rs, "open_since"),
                        rs.getLong("dwell_seconds")))
                .list();
    }

    /** Retention: deletes up to {@code limit} rows of sessions that ended before {@code endedBefore}. */
    int deleteExpired(Instant endedBefore, int limit) {
        return jdbc.sql("DELETE FROM session_attendance WHERE (session_id, user_id) IN ("
                        + " SELECT a.session_id, a.user_id FROM session_attendance a"
                        + " JOIN study_sessions s ON s.id = a.session_id"
                        + " WHERE s.ended_at < CAST(:cutoff AS TIMESTAMPTZ) LIMIT :limit)")
                .param("cutoff", time(endedBefore)).param("limit", limit).update();
    }

    private static OffsetDateTime time(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
