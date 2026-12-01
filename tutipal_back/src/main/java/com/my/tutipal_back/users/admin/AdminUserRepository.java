package com.my.tutipal_back.users.admin;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.my.tutipal_back.users.admin.AdminUserDtos.Action;
import com.my.tutipal_back.users.admin.AdminUserDtos.ActionType;
import com.my.tutipal_back.users.admin.AdminUserDtos.Item;
import com.my.tutipal_back.users.entity.Role;
import com.my.tutipal_back.users.entity.User;

/**
 * 관리자 사용자 관리 SQL. 탈퇴한 계정(provider='withdrawn')은 목록 · 조치 대상에서 뺀다.
 * 정지 여부는 DB 시각(CURRENT_TIMESTAMP)으로 판단해 로그인 재확인(AccountLocks.isSuspended)과 같은 기준을 쓴다.
 */
@Repository
class AdminUserRepository {

    static final String SUSPENDED =
            "(suspended_at IS NOT NULL AND (suspended_until IS NULL OR suspended_until > CURRENT_TIMESTAMP))";
    private static final String COLUMNS = "id, name, provider, role, suspended_at, suspended_until, suspension_reason,"
            + " admin_version, " + SUSPENDED + " AS suspended";

    private final JdbcTemplate jdbc;

    AdminUserRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** id 내림차순 페이지. pattern 은 ILIKE 용으로 이스케이프한 '%...%' 이거나 null. */
    List<Item> list(String pattern, Long before, int limit) {
        return jdbc.query("SELECT " + COLUMNS + " FROM users WHERE provider <> ?"
                        + " AND (?::bigint IS NULL OR id < ?) AND (?::text IS NULL OR name ILIKE ? ESCAPE '!')"
                        + " ORDER BY id DESC LIMIT ?",
                (row, index) -> item(row), User.WITHDRAWN_PROVIDER, before, before, pattern, pattern, limit);
    }

    Optional<Item> find(long userId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM users WHERE id = ? AND provider <> ?",
                (row, index) -> item(row), userId, User.WITHDRAWN_PROVIDER).stream().findFirst();
    }

    /**
     * 조치 직전 잠금: ADMIN 전체 + 요청자 + 대상 행을 id 순서로 FOR NO KEY UPDATE. 모든 관리자 조치가 같은 순서로 잠가
     * 서로 교착하지 않고, "마지막 관리자 회수 금지"를 동시 회수 두 건이 함께 통과하지 못한다. 탈퇴(FOR NO KEY UPDATE)와도 직렬화된다.
     */
    List<Item> lockForChange(long actorId, long targetId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM users WHERE provider <> ? AND (role = 'ADMIN' OR id IN (?, ?))"
                        + " ORDER BY id FOR NO KEY UPDATE",
                (row, index) -> item(row), User.WITHDRAWN_PROVIDER, actorId, targetId);
    }

    void suspend(long userId, long version, OffsetDateTime now, Instant until, String reason) {
        jdbc.update("UPDATE users SET suspended_at = ?, suspended_until = ?, suspension_reason = ?, admin_version = ?,"
                        + " updated_at = ? WHERE id = ?",
                now, offset(until), reason, version, now, userId);
    }

    void unsuspend(long userId, long version, OffsetDateTime now) {
        jdbc.update("UPDATE users SET suspended_at = NULL, suspended_until = NULL, suspension_reason = NULL,"
                + " admin_version = ?, updated_at = ? WHERE id = ?", version, now, userId);
    }

    void setRole(long userId, long version, Role role, OffsetDateTime now) {
        jdbc.update("UPDATE users SET role = ?, admin_version = ?, updated_at = ? WHERE id = ?",
                role.name(), version, now, userId);
    }

    void record(long userId, Long actorId, long version, ActionType action, String reason, Instant until,
                OffsetDateTime now) {
        jdbc.update("""
                INSERT INTO admin_user_actions(user_id, actor_id, version, action, reason, suspended_until, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, userId, actorId, version, action.name(), reason, offset(until), now);
    }

    /** PT-121 운영 지정 기록. UserRepository.promoteToAdmin 이 올린 버전을 같은 트랜잭션에서 그대로 쓴다. */
    void recordBootstrap(long userId, String reason) {
        jdbc.update("""
                INSERT INTO admin_user_actions(user_id, actor_id, version, action, reason, suspended_until, created_at)
                SELECT id, NULL, admin_version, 'BOOTSTRAP_ADMIN', ?, NULL, ? FROM users WHERE id = ?
                """, reason, OffsetDateTime.now(ZoneOffset.UTC), userId);
    }

    List<Action> history(long userId, int limit) {
        return jdbc.query("""
                SELECT version, actor_id, action, reason, suspended_until, created_at
                FROM admin_user_actions
                WHERE user_id = ?
                ORDER BY version DESC LIMIT ?
                """, (row, index) -> new Action(row.getLong("version"), row.getObject("actor_id", Long.class),
                        ActionType.valueOf(row.getString("action")), row.getString("reason"),
                        instant(row, "suspended_until"), instant(row, "created_at")),
                userId, limit);
    }

    private static Item item(ResultSet row) throws SQLException {
        boolean suspended = row.getBoolean("suspended");
        return new Item(row.getLong("id"), row.getString("name"), row.getString("provider"),
                Role.valueOf(row.getString("role")), suspended,
                suspended ? instant(row, "suspended_at") : null,
                suspended ? instant(row, "suspended_until") : null,
                suspended ? row.getString("suspension_reason") : null,
                row.getLong("admin_version"));
    }

    private static OffsetDateTime offset(Instant value) {
        return value == null ? null : value.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        OffsetDateTime value = row.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
