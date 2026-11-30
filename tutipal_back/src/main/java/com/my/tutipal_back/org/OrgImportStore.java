package com.my.tutipal_back.org;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import com.my.tutipal_back.org.OrgImportDtos.ImportAction;
import com.my.tutipal_back.org.OrgImportDtos.ImportCounts;
import com.my.tutipal_back.org.OrgImportDtos.ImportKind;

/** PT-136 가져오기 SQL (V34). 명단 · 강좌 쓰기는 OrgRosterService 를 거치고, 여기서는 그 밖의 몇 열만 쓴다. */
@Repository
class OrgImportStore {

    record BatchRow(long id, long orgId, ImportKind kind, boolean committed, String fileName, int totalRows,
                    ImportCounts counts, Instant createdAt, Instant expiresAt, Instant committedAt) {
    }

    /** cells = 기준 열 순서로 다시 쓴 CSV 한 줄 (반영 뒤 null). */
    record StoredRow(int rowNumber, String externalId, String label, ImportAction action, String message,
                     String cells, String baseState) {
    }

    private static final String BATCH_COLUMNS = "id, org_id, kind, status, file_name, total_rows, create_count,"
            + " update_count, skip_count, error_count, created_at, expires_at, committed_at";

    private final JdbcTemplate jdbc;

    OrgImportStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    long insertBatch(long orgId, ImportKind kind, String fileName, int totalRows, ImportCounts counts,
                     long createdBy, Instant now, Instant expiresAt) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement("""
                    INSERT INTO import_batches(org_id, kind, status, file_name, total_rows, create_count, update_count,
                        skip_count, error_count, created_by, created_at, expires_at)
                    VALUES (?, ?, 'PREVIEW', ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, new String[] {"id"});
            Object[] args = {orgId, kind.name(), fileName, totalRows, counts.create(), counts.update(),
                counts.skipUnchanged(), counts.error(), createdBy, utc(now), utc(expiresAt)};
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            return statement;
        }, keys);
        Number key = keys.getKey();
        if (key == null) {
            throw new IllegalStateException("no generated id");
        }
        return key.longValue();
    }

    void insertRows(long batchId, List<StoredRow> rows) {
        jdbc.batchUpdate("""
                INSERT INTO import_rows(batch_id, row_number, external_id, label, action, message, cells, base_state)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, rows, 500, (statement, row) -> {
            statement.setLong(1, batchId);
            statement.setInt(2, row.rowNumber());
            statement.setString(3, row.externalId());
            statement.setString(4, row.label());
            statement.setString(5, row.action().name());
            statement.setString(6, row.message());
            statement.setString(7, row.cells());
            statement.setString(8, row.baseState());
        });
    }

    Optional<BatchRow> batch(long orgId, long batchId) {
        return jdbc.query("SELECT " + BATCH_COLUMNS + " FROM import_batches WHERE org_id = ? AND id = ?",
                (row, i) -> batch(row), orgId, batchId).stream().findFirst();
    }

    /** 반영은 한 번만: 같은 미리보기를 동시에 반영하면 두 번째가 이 잠금 뒤에서 COMMITTED 를 본다. */
    Optional<BatchRow> lockBatch(long orgId, long batchId) {
        return jdbc.query("SELECT " + BATCH_COLUMNS + " FROM import_batches WHERE org_id = ? AND id = ? FOR UPDATE",
                (row, i) -> batch(row), orgId, batchId).stream().findFirst();
    }

    List<BatchRow> recentBatches(long orgId, int limit) {
        return jdbc.query("SELECT " + BATCH_COLUMNS + " FROM import_batches WHERE org_id = ? ORDER BY id DESC LIMIT ?",
                (row, i) -> batch(row), orgId, limit);
    }

    List<StoredRow> rows(long batchId) {
        return jdbc.query("""
                SELECT row_number, external_id, label, action, message, cells, base_state FROM import_rows
                WHERE batch_id = ? ORDER BY row_number
                """, (row, i) -> new StoredRow(row.getInt("row_number"), row.getString("external_id"),
                row.getString("label"), ImportAction.valueOf(row.getString("action")), row.getString("message"),
                row.getString("cells"), row.getString("base_state")), batchId);
    }

    /**
     * status = PREVIEW 일 때만 COMMITTED 로 (true = 바꿈). 행의 결과를 실제 반영 결과로 바꾸고 원본 칸은 지운다.
     * keepUntil = 반영 기록을 볼 수 있는 시각 (그 뒤 정리 작업이 지움).
     */
    boolean markCommitted(long batchId, List<StoredRow> applied, ImportCounts counts, long actorId, Instant now,
                          Instant keepUntil) {
        int changed = jdbc.update("""
                UPDATE import_batches SET status = 'COMMITTED', committed_by = ?, committed_at = ?, expires_at = ?,
                    create_count = ?, update_count = ?, skip_count = ?, error_count = ?
                WHERE id = ? AND status = 'PREVIEW'
                """, actorId, utc(now), utc(keepUntil), counts.create(), counts.update(), counts.skipUnchanged(),
                counts.error(), batchId);
        if (changed != 1) {
            return false;
        }
        jdbc.batchUpdate("""
                UPDATE import_rows SET action = ?, message = ?, cells = NULL, base_state = NULL
                WHERE batch_id = ? AND row_number = ?
                """, applied, 500, (statement, row) -> {
            statement.setString(1, row.action().name());
            statement.setString(2, row.message());
            statement.setLong(3, batchId);
            statement.setInt(4, row.rowNumber());
        });
        return true;
    }

    /** 만료된 미리보기 · 반영 기록 삭제 (행은 ON DELETE CASCADE). */
    int deleteExpired(Instant now, int limit) {
        return jdbc.update("""
                DELETE FROM import_batches WHERE id IN (
                    SELECT id FROM import_batches WHERE expires_at <= ? ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED)
                """, utc(now), limit);
    }

    // ---- 반영 전 잠금 (OrgStore 와 같은 순서: 명단 행 → 강좌 행, 각각 id 순) ----

    /**
     * 트랜잭션 advisory 잠금 (커밋 · 롤백 때 풀림). 교착을 피하려고 키의 해시 값 순서로 잡는다 (서로 다른 키가 같은 해시면
     * 한 번만 잡힘).
     */
    void lockImportKeys(Collection<String> keys) {
        if (keys.isEmpty()) {
            return;
        }
        List<Long> hashes = jdbc.queryForList("SELECT DISTINCT hashtextextended(k, 0) AS h FROM unnest(?::text[]) k"
                + " ORDER BY h", Long.class, (Object) keys.toArray(String[]::new));
        for (Long hash : hashes) {
            jdbc.queryForList("SELECT pg_advisory_xact_lock(?)::text", String.class, hash);
        }
    }

    /** 이 번호들의 명단 행을 잠근다. 잠근 뒤 다시 분류하므로 그 사이 다른 관리자의 수정과 겹치지 않는다. */
    void lockMembersByExternalId(long orgId, Collection<String> externalIds) {
        if (externalIds.isEmpty()) {
            return;
        }
        jdbc.queryForList("SELECT id FROM org_members WHERE org_id = ? AND external_id = ANY (?) ORDER BY id"
                + " FOR UPDATE", Long.class, orgId, externalIds.toArray(String[]::new));
    }

    void lockCoursesByExternalId(long orgId, Collection<String> externalIds) {
        if (externalIds.isEmpty()) {
            return;
        }
        jdbc.queryForList("SELECT id FROM courses WHERE org_id = ? AND external_id = ANY (?) ORDER BY id FOR UPDATE",
                Long.class, orgId, externalIds.toArray(String[]::new));
    }

    // ---- 명단 · 강좌의 가져오기 전용 열 ----

    void updateMemberName(long memberId, String displayName, Instant now) {
        jdbc.update("UPDATE org_members SET display_name = ?, updated_at = ? WHERE id = ?", displayName, utc(now),
                memberId);
    }

    void setCourseExternalId(long courseId, String externalId) {
        jdbc.update("UPDATE courses SET external_id = ? WHERE id = ?", externalId, courseId);
    }

    /** 기관 강좌 번호 → 강좌 id. */
    Map<String, Long> courseIdsByExternalId(long orgId) {
        Map<String, Long> ids = new HashMap<>();
        jdbc.query("SELECT id, external_id FROM courses WHERE org_id = ? AND external_id IS NOT NULL",
                (ResultSet row) -> {
                    ids.put(row.getString("external_id"), row.getLong("id"));
                }, orgId);
        return ids;
    }

    /** 기관 강좌별 강좌 명단(member id). 빠진 사람 행도 포함 (이미 들어 있는지만 본다). */
    Map<Long, Set<Long>> courseMemberIds(long orgId) {
        Map<Long, Set<Long>> members = new HashMap<>();
        jdbc.query("""
                SELECT cm.course_id, cm.member_id FROM course_members cm JOIN courses c ON c.id = cm.course_id
                WHERE c.org_id = ?
                """, (ResultSet row) -> {
                    members.computeIfAbsent(row.getLong("course_id"), k -> new HashSet<>())
                            .add(row.getLong("member_id"));
                }, orgId);
        return members;
    }

    private static BatchRow batch(ResultSet row) throws SQLException {
        return new BatchRow(row.getLong("id"), row.getLong("org_id"), ImportKind.valueOf(row.getString("kind")),
                "COMMITTED".equals(row.getString("status")), row.getString("file_name"), row.getInt("total_rows"),
                new ImportCounts(row.getInt("create_count"), row.getInt("update_count"), row.getInt("skip_count"),
                        row.getInt("error_count")),
                instant(row, "created_at"), instant(row, "expires_at"), instant(row, "committed_at"));
    }

    private static OffsetDateTime utc(Instant value) {
        return value == null ? null : value.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        OffsetDateTime value = row.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
