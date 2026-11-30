package com.my.tutipal_back.users.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.jpa.repository.Query;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import com.my.tutipal_back.common.auth.service.ActiveSessions;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.users.admin.AdminUserDtos.ActionType;
import com.my.tutipal_back.users.admin.AdminUserDtos.Item;
import com.my.tutipal_back.users.admin.AdminUserDtos.RoleRequest;
import com.my.tutipal_back.users.admin.AdminUserDtos.SuspensionRequest;
import com.my.tutipal_back.users.entity.Role;
import com.my.tutipal_back.users.repository.AccountLocks;
import com.my.tutipal_back.users.repository.UserRepository;
import com.my.tutipal_back.users.service.UserService;

/**
 * PT-104 / PT-121 SQL against a disposable PostgreSQL: dedicated Gradle task adminUsersDbTest only (excluded from test).
 * ADMIN_USERS_TEST_DB_URL=jdbc:postgresql://127.0.0.1:PORT/tutipal_admin_users_e2e, ADMIN_USERS_TEST_DB_ALLOW_RESET=disposable,
 * ADMIN_USERS_TEST_DB_PASSWORD (user tutipal_admin_users_e2e). Flyway clean first; missing env fails instead of skipping.
 * Checks the V28 constraints, list/search/paging without withdrawn accounts, the suspension expiry rule shared with the
 * login re-check, the bootstrap SQL of UserRepository.promoteToAdmin and that two admins revoking each other at the same
 * time leave exactly one admin (lock order, no deadlock).
 */
class AdminUsersPostgresTest {

    private static final long ADMIN_A = 9301L;
    private static final long ADMIN_B = 9302L;
    private static final long USER = 9303L;
    private static final long WITHDRAWN = 9304L;

    private static DriverManagerDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static TransactionTemplate tx;
    private static ExecutorService pool;
    private AdminUserRepository repository;
    private AccountLocks locks;
    private AdminUserService service;

    @BeforeAll
    static void prepareDisposableDatabase() {
        String url = System.getenv("ADMIN_USERS_TEST_DB_URL");
        if (url == null || !url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/tutipal_admin_users_e2e")
                || !"disposable".equals(System.getenv("ADMIN_USERS_TEST_DB_ALLOW_RESET"))) {
            throw new IllegalStateException("Provide an explicit loopback tutipal_admin_users_e2e disposable database");
        }
        String password = System.getenv("ADMIN_USERS_TEST_DB_PASSWORD");
        if (password == null || password.isBlank()) {
            throw new IllegalStateException("Missing disposable DB password");
        }
        dataSource = new DriverManagerDataSource(url, "tutipal_admin_users_e2e", password);
        Flyway.configure().dataSource(dataSource).cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(dataSource).load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        pool = Executors.newFixedThreadPool(2);
    }

    @AfterAll
    static void stopPool() {
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    @BeforeEach
    void seed() {
        jdbc.update("DELETE FROM admin_user_actions");
        jdbc.update("DELETE FROM users");
        user(ADMIN_A, "관리자 가", "dev", "adm-a", "ADMIN");
        user(ADMIN_B, "관리자 나", "dev", "adm-b", "ADMIN");
        user(USER, "학생_100%", "google", "g-1", "USER");
        user(WITHDRAWN, "탈퇴한 사용자", "withdrawn", String.valueOf(WITHDRAWN), "USER");
        repository = new AdminUserRepository(jdbc);
        locks = new AccountLocks(JdbcClient.create(dataSource));
        service = new AdminUserService(repository, mock(UserService.class), new ActiveSessions());
    }

    private static void user(long id, String name, String provider, String providerId, String role) {
        jdbc.update("INSERT INTO users(id, created_at, updated_at, name, provider, provider_id, role)"
                + " VALUES (?, now(), now(), ?, ?, ?, ?)", id, name, provider, providerId, role);
    }

    private static <T> T inTx(java.util.function.Supplier<T> work) {
        return tx.execute(status -> work.get());
    }

    private static void inTx(Runnable work) {
        tx.executeWithoutResult(status -> work.run());
    }

    @Test
    void v28ConstraintsRejectBrokenSuspensionsAndAudits() {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        assertThatThrownBy(() -> jdbc.update("UPDATE users SET suspended_at = ?, suspended_until = ?, suspension_reason = 'x'"
                + " WHERE id = ?", now, now.minusSeconds(1), USER)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE users SET suspended_at = ? WHERE id = ?", now, USER))
                .as("reason required").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> repository.record(USER, null, 1, ActionType.SUSPEND, "x", null, now))
                .as("only bootstrap has no actor").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> repository.record(USER, ADMIN_A, 1, ActionType.BOOTSTRAP_ADMIN, "x", null, now))
                .isInstanceOf(DataIntegrityViolationException.class);
        repository.record(USER, ADMIN_A, 1, ActionType.SUSPEND, "x", null, now);
        assertThatThrownBy(() -> repository.record(USER, ADMIN_A, 1, ActionType.UNSUSPEND, "y", null, now))
                .as("one action per version").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> repository.record(USER, ADMIN_A, 2, ActionType.UNSUSPEND, "  ", null, now))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void listSearchesNamesLiterallyPagesAndHidesWithdrawnAccounts() {
        assertThat(repository.list(null, null, 10)).extracting(Item::id).containsExactly(USER, ADMIN_B, ADMIN_A);
        assertThat(repository.list(null, USER, 10)).extracting(Item::id).containsExactly(ADMIN_B, ADMIN_A);
        assertThat(repository.list(AdminUserService.pattern("_100%"), null, 10)).extracting(Item::id).containsExactly(USER);
        assertThat(repository.list(AdminUserService.pattern("관리자"), null, 10)).hasSize(2);
        assertThat(repository.list(AdminUserService.pattern("%"), null, 10)).extracting(Item::id).containsExactly(USER);
        assertThat(repository.list(AdminUserService.pattern("탈퇴"), null, 10)).isEmpty();
        assertThat(repository.find(WITHDRAWN)).isEmpty();
    }

    @Test
    void suspensionEndsForTheLoginCheckWhenItsEndPasses() {
        Instant until = Instant.now().plus(1, ChronoUnit.DAYS);
        inTx(() -> service.setSuspension(ADMIN_A, USER, new SuspensionRequest(true, 0L, "신고", until)));

        assertThat(locks.isSuspended(USER)).isTrue();
        Item item = repository.find(USER).orElseThrow();
        assertThat(item.suspended()).isTrue();
        assertThat(item.suspendedUntil()).isEqualTo(until.truncatedTo(ChronoUnit.MICROS));
        assertThat(item.version()).isEqualTo(1);
        assertThat(repository.history(USER, 20)).singleElement()
                .satisfies(action -> {
                    assertThat(action.action()).isEqualTo(ActionType.SUSPEND);
                    assertThat(action.actorId()).isEqualTo(ADMIN_A);
                });

        // the end passed: no longer suspended for login or listing, without any write
        jdbc.update("UPDATE users SET suspended_at = now() - interval '2 days', suspended_until = now() - interval '1 second'"
                + " WHERE id = ?", USER);
        assertThat(locks.isSuspended(USER)).isFalse();
        assertThat(repository.find(USER).orElseThrow().suspended()).isFalse();

        // open-ended suspension, then unsuspend
        inTx(() -> service.setSuspension(ADMIN_A, USER, new SuspensionRequest(true, 1L, "재정지", null)));
        assertThat(locks.isSuspended(USER)).isTrue();
        inTx(() -> service.setSuspension(ADMIN_A, USER, new SuspensionRequest(false, 2L, "해제", null)));
        assertThat(locks.isSuspended(USER)).isFalse();
        assertThat(repository.history(USER, 20)).extracting(AdminUserDtos.Action::action)
                .containsExactly(ActionType.UNSUSPEND, ActionType.SUSPEND, ActionType.SUSPEND);
        assertThat(jdbc.queryForObject("SELECT suspension_reason FROM users WHERE id = ?", String.class, USER)).isNull();
    }

    @Test
    void bootstrapSqlPromotesOnceAndSkipsSuspendedOrWithdrawnAccounts() throws Exception {
        String sql = UserRepository.class.getMethod("promoteToAdmin", Long.class).getAnnotation(Query.class).value()
                .replace(":id", "?");

        assertThat(inTx(() -> {
            int promoted = jdbc.update(sql, USER);
            repository.recordBootstrap(USER, AdminBootstrap.REASON);
            return promoted;
        })).isEqualTo(1);
        assertThat(jdbc.update(sql, USER)).as("idempotent").isZero();
        assertThat(repository.find(USER).orElseThrow().role()).isEqualTo(Role.ADMIN);
        assertThat(repository.history(USER, 20)).singleElement().satisfies(action -> {
            assertThat(action.action()).isEqualTo(ActionType.BOOTSTRAP_ADMIN);
            assertThat(action.actorId()).isNull();
            assertThat(action.version()).isEqualTo(1);
        });

        assertThat(jdbc.update(sql, WITHDRAWN)).isZero();
        jdbc.update("UPDATE users SET role = 'USER', suspended_at = now(), suspension_reason = '정지' WHERE id = ?", USER);
        assertThat(jdbc.update(sql, USER)).as("suspended").isZero();
    }

    @Test
    void twoAdminsRevokingEachOtherAtOnceLeaveExactlyOneAdmin() throws Exception {
        for (int round = 0; round < 10; round++) {
            seed();
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Object>> calls = new ArrayList<>();
            calls.add(pool.submit(() -> revoke(start, ADMIN_A, ADMIN_B)));
            calls.add(pool.submit(() -> revoke(start, ADMIN_B, ADMIN_A)));
            start.countDown();
            int succeeded = 0;
            for (Future<Object> call : calls) {
                Object result = call.get(20, TimeUnit.SECONDS);
                if (result == null) {
                    succeeded++;
                } else {
                    assertThat(result).as("refused, not a deadlock").isInstanceOf(ApiException.class);
                }
            }
            assertThat(succeeded).as("round %d", round).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE role = 'ADMIN'", Long.class)).isEqualTo(1L);
        }
    }

    private Object revoke(CountDownLatch start, long actor, long target) {
        try {
            start.await();
            inTx(() -> service.setRole(actor, target, new RoleRequest(Role.USER, 0L, "교차 회수")));
            return null;
        } catch (ApiException refused) {
            return refused;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return e;
        }
    }
}
