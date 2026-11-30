package com.my.tutipal_back.learning.review.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Objects;
import java.util.function.Supplier;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 복습 기록 저장소. 임베딩(pgvector) 비교가 필요해서 JPA 대신 JDBC.
 * review_items 한 줄 = 비슷한 화면 요약들의 묶음 (본 횟수 · 본 시간 누적).
 */
@Repository
public class ReviewStore {

    public record Item(Long id, String summary, int seenCount, int seenSeconds, Instant firstSeen, Instant lastSeen,
                       Instant suggestedAt) {
    }

    private static final String COLS = "id, summary, seen_count, seen_seconds, first_seen, last_seen, suggested_at";
    private static final RowMapper<Item> MAPPER = (rs, i) -> new Item(rs.getLong(1), rs.getString(2), rs.getInt(3),
            rs.getInt(4), rs.getTimestamp(5).toInstant(), rs.getTimestamp(6).toInstant(),
            rs.getTimestamp(7) == null ? null : rs.getTimestamp(7).toInstant());

    private final JdbcTemplate jdbc;
    private final TransactionTemplate mutations;

    public ReviewStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.mutations = new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
    }

    public long generation(Long userId) {
        return jdbc.queryForObject("SELECT review_generation FROM users WHERE id = ?", Long.class, userId);
    }

    /** Embed outside the lock; serialize only the short DB mutation with deletions. */
    public <T> T recordIfCurrent(Long userId, long generation, Supplier<T> record, T stale) {
        return mutations.execute(status -> {
            long current = jdbc.queryForObject("SELECT review_generation FROM users WHERE id = ? FOR UPDATE", Long.class, userId);
            return current == generation ? record.get() : stale;
        });
    }

    /** since 이후에 본 묶음 중 가장 비슷한 것 (유사도 minSimilarity 이상) */
    public Optional<Item> nearest(Long userId, String vector, String model, Instant since, double minSimilarity) {
        return jdbc.query("SELECT " + COLS + ", 1 - (embedding <=> ?::vector) AS sim FROM review_items "
                        + "WHERE user_id = ? AND embedding_model = ? AND last_seen >= ? ORDER BY embedding <=> ?::vector LIMIT 1",
                        (rs, i) -> rs.getDouble(8) >= minSimilarity ? MAPPER.mapRow(rs, i) : null,
                        vector, userId, model, Timestamp.from(since), vector)
                .stream().filter(java.util.Objects::nonNull).findFirst();
    }

    public Optional<Item> latest(Long userId) {
        return jdbc.query("SELECT " + COLS + " FROM review_items WHERE user_id = ? ORDER BY last_seen DESC LIMIT 1", MAPPER, userId)
                .stream().findFirst();
    }

    public Long insert(Long userId, String summary, String vector, String model, int seconds, Instant now) {
        return jdbc.queryForObject("INSERT INTO review_items (user_id, summary, embedding, embedding_model, seen_count, seen_seconds, first_seen, last_seen, visit_window_start, visit_last_seen) "
                + "VALUES (?, ?, ?::vector, ?, 1, ?, ?, ?, ?, ?) RETURNING id", Long.class, userId, summary, vector, model, seconds, Timestamp.from(now), Timestamp.from(now), Timestamp.from(now), Timestamp.from(now));
    }

    /** Called under the user's mutation lock. UUIDs contain no screen content; retries do not reapply counters. */
    public boolean claimObservation(Long userId, java.util.UUID observationId, Instant now) {
        if (observationId == null) return true; // Legacy clients retain the previous optional-field contract.
        jdbc.update("DELETE FROM review_observations WHERE user_id = ? AND created_at < ?",
                userId, Timestamp.from(now.minus(java.time.Duration.ofDays(30))));
        return jdbc.update("INSERT INTO review_observations(user_id, observation_id, created_at) VALUES (?, ?, ?) "
                + "ON CONFLICT DO NOTHING", userId, observationId, Timestamp.from(now)) == 1;
    }

    public boolean hasVisit(Long id) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT visit_last_seen IS NOT NULL FROM review_items WHERE id = ?", Boolean.class, id));
    }

    /**
     * PT-129: per-bundle inactivity >=180s starts a visit. A 30-day approximate window resets aggregates,
     * independently of the visit boundary. First/last historical timestamps and the last suggestion survive.
     * Only confirmed, bounded time since this bundle's last observation is added; long gaps add zero.
     * The caller holds the user's row lock, shared with deletion and other observations.
     */
    public void observeVisit(Long id, int seconds, Instant now, Instant windowStart) {
        var state = jdbc.queryForMap("SELECT visit_window_start, visit_last_seen FROM review_items WHERE id = ?", id);
        Timestamp previous = (Timestamp) state.get("visit_last_seen");
        Timestamp start = (Timestamp) state.get("visit_window_start");
        boolean expired = start == null || start.toInstant().isBefore(windowStart);
        long gap = previous == null ? Long.MAX_VALUE : java.time.Duration.between(previous.toInstant(), now).getSeconds();
        if (gap < 0) return; // A delayed request may never move the observation clock backwards.
        int count = previous == null || gap >= 180 ? 1 : 0;
        int confirmed = gap < 180 ? (int) Math.min(Math.clamp(seconds, 0, 120), gap) : 0;
        jdbc.update("""
                UPDATE review_items SET
                  seen_count = CASE WHEN ? THEN ? ELSE seen_count + ? END,
                  seen_seconds = CASE WHEN ? THEN ? ELSE seen_seconds + ? END,
                  visit_window_start = CASE WHEN ? THEN ? ELSE visit_window_start END,
                  visit_last_seen = ?, last_seen = GREATEST(last_seen, ?)
                WHERE id = ?
                """, expired, count, count, expired, confirmed, confirmed, expired,
                Timestamp.from(now), Timestamp.from(now), Timestamp.from(now), id);
    }

    public Item get(Long id) {
        return jdbc.queryForObject("SELECT " + COLS + " FROM review_items WHERE id = ?", MAPPER, id);
    }

    /** 제안 자리를 먼저 얻은 요청만 성공. 삭제·집계 초기화·동시 요청 후의 오래된 조회 결과는 거절한다. */
    public boolean markSuggestedIfDue(Long id, Instant now, Instant cutoff, int minCount, int minSeconds) {
        return jdbc.update("UPDATE review_items SET suggested_at = ? WHERE id = ? "
                        + "AND (suggested_at IS NULL OR suggested_at <= ?) "
                        + "AND (seen_count >= ? OR seen_seconds >= ?)",
                Timestamp.from(now), id, Timestamp.from(cutoff), minCount, minSeconds) == 1;
    }

    public List<Item> list(Long userId) {
        return jdbc.query("SELECT " + COLS + " FROM review_items WHERE user_id = ? ORDER BY seen_count + seen_seconds / 120 DESC, last_seen DESC LIMIT 100",
                MAPPER, userId);
    }

    public long count(Long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM review_items WHERE user_id = ?", Long.class, userId);
    }

    public List<Item> history(Long userId, int size, long offset) {
        return jdbc.query("SELECT " + COLS + " FROM review_items WHERE user_id = ? "
                        + "ORDER BY last_seen DESC, id DESC LIMIT ? OFFSET ?", MAPPER, userId, size, offset);
    }

    public Optional<Item> find(Long userId, Long id) {
        return jdbc.query("SELECT " + COLS + " FROM review_items WHERE user_id = ? AND id = ?", MAPPER, userId, id).stream().findFirst();
    }

    public int deleteAll(Long userId) {
        return mutations.execute(status -> {
            jdbc.update("UPDATE users SET review_generation = review_generation + 1 WHERE id = ?", userId);
            return jdbc.update("DELETE FROM review_items WHERE user_id = ?", userId);
        });
    }

    public int delete(Long userId, Long id) {
        return mutations.execute(status -> {
            jdbc.update("UPDATE users SET review_generation = review_generation + 1 WHERE id = ?", userId);
            return jdbc.update("DELETE FROM review_items WHERE user_id = ? AND id = ?", userId, id);
        });
    }
}
