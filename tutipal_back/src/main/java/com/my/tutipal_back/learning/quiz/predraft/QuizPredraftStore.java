package com.my.tutipal_back.learning.quiz.predraft;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.my.tutipal_back.sessions.entity.SessionStatus;

/**
 * PT-138 사전 퀴즈 초안 SQL (V33). study_sessions · materials · material_chunks 는 읽기만 한다.
 * 자료 묶음 키는 DB 가 계산한다: 그 수업의 DONE(내리지 않은) 자료 id 를 정렬해 쉼표로 이은 문자열의 SHA-256.
 */
@Repository
class QuizPredraftStore {

    enum RunStatus { RUNNING, READY, FAILED }

    record SessionRow(long id, Long orgId, long ownerId, Instant scheduledAt, SessionStatus status, boolean ended) {
    }

    record MaterialSet(int count, String key) {
    }

    record Claim(long runId, long sessionId, long teacherId) {
    }

    record RunRow(long id, String materialKey, RunStatus status, int draftCount, String reason, Instant startedAt,
                  Instant finishedAt) {
    }

    /** 같은 CTE 를 수업 하나(claim · 상태) 와 여러 수업(dueSessions) 에서 쓴다. */
    private static final String MATERIAL_SET = """
            SELECT session_id, count(*) AS n, array_agg(id ORDER BY id) AS ids,
                   encode(sha256(convert_to(string_agg(id::text, ',' ORDER BY id), 'UTF8')), 'hex') AS k
            FROM materials WHERE status = 'DONE' AND hidden_at IS NULL %s GROUP BY session_id
            """;

    /** 아직 시작 전인 끝나지 않은 기관 회차 수업 중 시작이 (?, ?] 사이 (OPEN 은 시작 10분 전에 열린 수업). */
    private static final String UPCOMING = """
            s.org_id IS NOT NULL AND s.ended_at IS NULL AND s.status IN ('SCHEDULED', 'OPEN')
            AND s.scheduled_at > ? AND s.scheduled_at <= ?
            """;

    private final JdbcTemplate jdbc;

    QuizPredraftStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<SessionRow> session(long sessionId) {
        return jdbc.query("""
                SELECT id, org_id, owner_id, scheduled_at, status, ended_at FROM study_sessions WHERE id = ?
                """, (row, n) -> new SessionRow(row.getLong("id"), nullableLong(row, "org_id"),
                row.getLong("owner_id"), instant(row, "scheduled_at"), SessionStatus.valueOf(row.getString("status")),
                row.getObject("ended_at") != null), sessionId).stream().findFirst();
    }

    boolean enabled(long sessionId) {
        return Boolean.TRUE.equals(jdbc.query("SELECT enabled FROM quiz_predraft_settings WHERE session_id = ?",
                (row, n) -> row.getBoolean(1), sessionId).stream().findFirst().orElse(false));
    }

    void setEnabled(long sessionId, boolean enabled, long userId, Instant now) {
        jdbc.update("""
                INSERT INTO quiz_predraft_settings (session_id, enabled, updated_by, updated_at) VALUES (?, ?, ?, ?)
                ON CONFLICT (session_id) DO UPDATE
                SET enabled = EXCLUDED.enabled, updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at
                """, sessionId, enabled, userId, utc(now));
    }

    /** 인덱싱이 끝난 자료가 없으면 empty. */
    Optional<MaterialSet> materialSet(long sessionId) {
        return jdbc.query(MATERIAL_SET.formatted("AND session_id = ?"),
                (row, n) -> new MaterialSet(row.getInt("n"), row.getString("k")), sessionId).stream().findFirst();
    }

    /**
     * 켜져 있고 시작이 (now, until] 인 수업 중 지금 자료 묶음으로 아직 실행하지 않은 것 (시작이 빠른 순).
     * 걸러도 claim 이 같은 조건을 다시 보고 중복은 유니크 키가 막는다.
     */
    List<Long> dueSessions(Instant now, Instant until, int limit) {
        return jdbc.queryForList("WITH m AS (" + MATERIAL_SET.formatted("") + """
                )
                SELECT s.id FROM study_sessions s
                JOIN quiz_predraft_settings p ON p.session_id = s.id AND p.enabled
                JOIN m ON m.session_id = s.id
                """ + "WHERE " + UPCOMING + """
                  AND NOT EXISTS (SELECT 1 FROM quiz_predraft_runs r WHERE r.session_id = s.id AND r.material_key = m.k)
                ORDER BY s.scheduled_at, s.id LIMIT ?
                """, Long.class, utc(now), utc(until), limit);
    }

    /**
     * 실행 자리를 잡는다 (한 문장이라 원자적). 켜져 있지 않거나 · 시작 전 기관 회차가 아니거나 · 창 밖이거나 ·
     * 인덱싱된 자료가 없거나 · 같은 자료 묶음으로 이미 실행했으면(재시도 · 동시 실행) empty.
     */
    Optional<Claim> claim(long sessionId, Instant now, Instant until) {
        return jdbc.query("WITH m AS (" + MATERIAL_SET.formatted("AND session_id = ?") + """
                )
                INSERT INTO quiz_predraft_runs (session_id, material_key, material_count, material_ids, teacher_id,
                                                status, started_at)
                SELECT s.id, m.k, m.n, m.ids, s.owner_id, 'RUNNING', ?
                FROM study_sessions s
                JOIN quiz_predraft_settings p ON p.session_id = s.id AND p.enabled
                JOIN m ON m.session_id = s.id
                """ + "WHERE s.id = ? AND " + UPCOMING + """
                ON CONFLICT (session_id, material_key) DO NOTHING
                RETURNING id, session_id, teacher_id
                """, (row, n) -> new Claim(row.getLong("id"), row.getLong("session_id"), row.getLong("teacher_id")),
                sessionId, utc(now), sessionId, utc(now), utc(until)).stream().findFirst();
    }

    /**
     * 초안에 넣을 자료 조각: 그 실행이 잡은 자료(material_ids) 중 아직 인덱싱 상태인 것의 청크를 자료 · 순서대로 세워
     * count 구간의 가운데 것을 하나씩 (청크가 count 보다 적으면 그만큼만). 그 사이 새로 인덱싱된 자료는 다음 실행 몫이다.
     */
    List<String> sampleChunks(long runId, int count) {
        return jdbc.queryForList("""
                WITH ranked AS (
                    SELECT c.id, row_number() OVER (ORDER BY c.material_id, c.id) - 1 AS rn, count(*) OVER () AS n
                    FROM quiz_predraft_runs r
                    JOIN materials m ON m.session_id = r.session_id AND m.id = ANY (r.material_ids)
                    JOIN material_chunks c ON c.material_id = m.id
                    WHERE r.id = ? AND m.status = 'DONE' AND m.hidden_at IS NULL
                )
                SELECT c.content FROM ranked r JOIN material_chunks c ON c.id = r.id
                WHERE r.rn IN (SELECT floor((g + 0.5) * r.n / ?)::bigint FROM generate_series(0, ? - 1) g)
                ORDER BY r.rn
                """, String.class, runId, count, count);
    }

    /** RUNNING 인 실행만 끝낸다 (이미 오래돼 FAILED 로 바뀐 실행은 그대로). */
    boolean finish(long runId, RunStatus status, int draftCount, String reason, Instant now) {
        return jdbc.update("""
                UPDATE quiz_predraft_runs SET status = ?, draft_count = ?, reason = ?, finished_at = ?
                WHERE id = ? AND status = 'RUNNING'
                """, status.name(), draftCount, reason, utc(now), runId) == 1;
    }

    int failStale(Instant startedBefore, String reason, Instant now) {
        return jdbc.update("""
                UPDATE quiz_predraft_runs SET status = 'FAILED', reason = ?, finished_at = ?
                WHERE status = 'RUNNING' AND started_at < ?
                """, reason, utc(now), utc(startedBefore));
    }

    /** 그 자료 묶음으로 한 실행 (묶음마다 하나뿐). 자료를 내렸다 되돌려 예전 묶음이 되면 그때 실행이 다시 보인다. */
    Optional<RunRow> runFor(long sessionId, String materialKey) {
        return jdbc.query("""
                SELECT id, material_key, status, draft_count, reason, started_at, finished_at
                FROM quiz_predraft_runs WHERE session_id = ? AND material_key = ?
                """, (row, n) -> new RunRow(row.getLong("id"), row.getString("material_key"),
                RunStatus.valueOf(row.getString("status")), row.getInt("draft_count"), row.getString("reason"),
                instant(row, "started_at"), instant(row, "finished_at")), sessionId, materialKey).stream().findFirst();
    }

    private static OffsetDateTime utc(Instant value) {
        return value.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        OffsetDateTime value = row.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static Long nullableLong(ResultSet row, String column) throws SQLException {
        long value = row.getLong(column);
        return row.wasNull() ? null : value;
    }
}
