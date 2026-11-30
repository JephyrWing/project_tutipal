package com.my.tutipal_back.users.repository;

import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.my.tutipal_back.users.entity.Role;
import com.my.tutipal_back.users.entity.User;

/**
 * Users row access that must be serialized with withdrawal: the paths that open new records (create class, join class,
 * help request), renaming, and the login re-check.
 * <ul>
 *   <li>Those paths take {@link #SHARE} on their own users row as the <b>first</b> lock of the transaction and stop when
 *       the account is gone or withdrawn.</li>
 *   <li>Withdrawal takes {@link #WITHDRAWAL} (FOR NO KEY UPDATE) as its first lock. It conflicts with FOR SHARE, so a
 *       running create/join/request finishes first (and withdrawal then sees and closes its rows), and a later one
 *       waits and then sees provider='withdrawn'.</li>
 *   <li>FOR NO KEY UPDATE does not conflict with FOR KEY SHARE, so ordinary foreign-key inserts (chat, answers, ...)
 *       that already hold a class row lock are not blocked by the gate: no new lock cycle with the class-row-first
 *       order. Both sides lock users row first, then class rows.</li>
 *   <li>Renaming is one targeted {@link #RENAME} (name and updated_at only, never a full-row write that could bring back
 *       the old provider / provider_id). Its row lock waits for a running withdrawal, and PostgreSQL then re-checks
 *       {@code provider <> 'withdrawn'}, so it updates 0 rows. A single statement also avoids the FOR SHARE → UPDATE
 *       upgrade deadlock two concurrent renames of the same user would have.</li>
 *   <li>{@link #isActive} and {@link #isSuspended} are plain reads (no lock) for the login re-check inside
 *       ActiveSessions.exclusiveForUser. Suspension (PT-104) invalidates sessions after commit inside the same lock.</li>
 * </ul>
 */
@Repository
public class AccountLocks {

    static final String SHARE = "SELECT provider FROM users WHERE id = :u FOR SHARE";
    static final String WITHDRAWAL = "SELECT provider FROM users WHERE id = :u FOR NO KEY UPDATE";
    static final String CURRENT = "SELECT provider FROM users WHERE id = :u";
    /** PT-104: 정지 중 = suspended_at 이 있고 종료 시각이 없거나 아직 지나지 않음 (AdminUserRepository.SUSPENDED 와 같은 기준). */
    static final String SUSPENDED = "SELECT EXISTS (SELECT 1 FROM users WHERE id = :u AND suspended_at IS NOT NULL"
            + " AND (suspended_until IS NULL OR suspended_until > CURRENT_TIMESTAMP))";
    static final String ROLE = "SELECT role FROM users WHERE id = :u";
    static final String RENAME = "UPDATE users SET name = :name, updated_at = CURRENT_TIMESTAMP"
            + " WHERE id = :u AND provider <> :withdrawn";

    private final JdbcClient jdbc;

    public AccountLocks(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Locks the users row FOR SHARE until the transaction ends. False if the account is missing or withdrawn. */
    public boolean lockActive(Long userId) {
        return active(provider(SHARE, userId));
    }

    /** Withdrawal gate. False if the account is missing or already withdrawn. */
    public boolean lockForWithdrawal(Long userId) {
        return active(provider(WITHDRAWAL, userId));
    }

    /** Current committed state, no lock. False if the account is missing or withdrawn. */
    public boolean isActive(Long userId) {
        return active(provider(CURRENT, userId));
    }

    /** PT-104: true if an admin suspended the account and the suspension has not ended. Plain read, no lock. */
    public boolean isSuspended(Long userId) {
        return Boolean.TRUE.equals(jdbc.sql(SUSPENDED).param("u", userId).query(Boolean.class).single());
    }

    /** PT-121: committed account role for the login re-check (a grant/revoke may have committed meanwhile). */
    public Optional<Role> currentRole(Long userId) {
        return jdbc.sql(ROLE).param("u", userId).query(String.class).optional().map(Role::valueOf);
    }

    /** Sets only the display name. 0 = the account is missing or withdrawn (also when a withdrawal won the race). */
    public int renameIfActive(Long userId, String name) {
        return jdbc.sql(RENAME)
                .param("name", name)
                .param("withdrawn", User.WITHDRAWN_PROVIDER)
                .param("u", userId)
                .update();
    }

    private Optional<String> provider(String sql, Long userId) {
        return jdbc.sql(sql).param("u", userId).query(String.class).optional();
    }

    private static boolean active(Optional<String> provider) {
        return provider.filter(p -> !User.WITHDRAWN_PROVIDER.equals(p)).isPresent();
    }
}
