package com.my.tutipal_back.org;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionTemplate;

import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.org.OrgImportDtos.CommitResult;
import com.my.tutipal_back.org.OrgImportDtos.ImportAction;
import com.my.tutipal_back.org.OrgImportDtos.ImportBatch;
import com.my.tutipal_back.org.OrgImportDtos.ImportCounts;
import com.my.tutipal_back.org.OrgImportDtos.ImportKind;
import com.my.tutipal_back.org.OrgImportDtos.ImportStatus;
import com.my.tutipal_back.sessions.service.StudySessionService;
import com.my.tutipal_back.users.service.UserService;

/**
 * PT-136 V32 and the whole import flow against a disposable PostgreSQL with the real OrgStore / OrgRosterService
 * (rooms and accounts mocked): dedicated Gradle task orgImportDbTest only (excluded from test).
 * IMPORT_TEST_DB_URL=jdbc:postgresql://127.0.0.1:PORT/tutipal_import_e2e, IMPORT_TEST_DB_ALLOW_RESET=disposable,
 * IMPORT_TEST_DB_PASSWORD (user tutipal_import_e2e). Flyway clean first; missing env fails instead of skipping.
 * Checks idempotent re-import (no duplicates), commit-once under concurrency, 409 paths, cross-org isolation, claim
 * codes stored only as hashes, preview cells cleared on commit, audit rows, constraints and the expiry cleanup.
 */
class OrgImportPostgresTest {

    private static final long ADMIN = 9401L;
    private static final long OTHER_ADMIN = 9402L;
    private static final String MEMBERS = "external_id,display_name,role\n";
    private static final String COURSES = "external_id,title,topic,teacher_external_id,student_external_ids,"
            + "weekday,start_time,duration_minutes,period_start,period_end\n";

    private static JdbcTemplate jdbc;
    private static TransactionTemplate tx;
    private OrgStore store;
    private OrgImportStore importStore;
    private OrgImportService service;
    private long org;
    private long otherOrg;

    @BeforeAll
    static void prepareDisposableDatabase() {
        String url = System.getenv("IMPORT_TEST_DB_URL");
        if (url == null || !url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/tutipal_import_e2e")
                || !"disposable".equals(System.getenv("IMPORT_TEST_DB_ALLOW_RESET"))) {
            throw new IllegalStateException("Provide an explicit loopback tutipal_import_e2e disposable database");
        }
        String password = System.getenv("IMPORT_TEST_DB_PASSWORD");
        if (password == null || password.isBlank()) {
            throw new IllegalStateException("Missing disposable DB password");
        }
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, "tutipal_import_e2e", password);
        Flyway.configure().dataSource(dataSource).cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(dataSource).load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @BeforeEach
    void seed() {
        jdbc.update("DELETE FROM import_batches");
        jdbc.update("DELETE FROM org_audit_actions");
        jdbc.update("DELETE FROM course_members");
        jdbc.update("DELETE FROM courses");
        jdbc.update("DELETE FROM org_members");
        jdbc.update("DELETE FROM organizations");
        for (long id : List.of(ADMIN, OTHER_ADMIN)) {
            jdbc.update("INSERT INTO users(id,created_at,updated_at,name,provider,provider_id,role)"
                    + " VALUES (?,now(),now(),'synthetic','dev',?,'USER') ON CONFLICT DO NOTHING", id, "imp-" + id);
        }
        store = new OrgStore(jdbc);
        importStore = new OrgImportStore(jdbc);
        Instant now = Instant.now();
        org = store.insertOrg("가져오기 학원", "Asia/Seoul", ADMIN, now);
        otherOrg = store.insertOrg("다른 학원", "Asia/Seoul", OTHER_ADMIN, now);
        store.insertMember(org, ADMIN, OrgRole.ORG_ADMIN, null, "관리자", OrgMemberStatus.ACTIVE, null, null, now);
        store.insertMember(otherOrg, OTHER_ADMIN, OrgRole.ORG_ADMIN, null, "관리자", OrgMemberStatus.ACTIVE, null,
                null, now);
        StudySessionService sessions = mock(StudySessionService.class);
        UserService users = mock(UserService.class);
        OrgAccess access = new OrgAccess(store, users);
        OrgRosterService roster = new OrgRosterService(store, access, new OrgRooms(store, sessions),
                new OrgTeacherGrace(store, sessions, OrgProperties.defaults()), sessions, users,
                OrgProperties.defaults(), Clock.systemUTC());
        service = new OrgImportService(roster, store, importStore, access, users, OrgImportProperties.defaults(),
                OrgProperties.defaults(), Clock.systemUTC());
    }

    private ImportBatch upload(long actor, long orgId, ImportKind kind, String csv) {
        return tx.execute(s -> service.upload(actor, orgId, kind, new MockMultipartFile("file", "f.csv", "text/csv",
                ("\uFEFF" + csv).getBytes(StandardCharsets.UTF_8))));
    }

    private CommitResult commit(long batchId) {
        return tx.execute(s -> service.commit(ADMIN, org, batchId));
    }

    private long count(String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, Long.class, args);
        return value == null ? 0 : value;
    }

    private static void assertStatus(Runnable call, HttpStatus status) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.getStatus()).isEqualTo(status));
    }

    @Test
    void reimportingTheSameMembersFileIsIdempotent() {
        String file = MEMBERS + "T-1,김선생,TEACHER\nS-1,학생일,STUDENT\nS-2,=학생이,STUDENT\n";
        ImportBatch preview = upload(ADMIN, org, ImportKind.MEMBERS, file);
        assertThat(preview.counts()).isEqualTo(new ImportCounts(3, 0, 0, 0));
        assertThat(preview.committable()).isTrue();
        // preview writes nothing to the roster
        assertThat(count("SELECT count(*) FROM org_members WHERE org_id = ? AND external_id IS NOT NULL", org))
                .isZero();

        CommitResult result = commit(preview.id());
        assertThat(result.claimCodes()).hasSize(3);
        assertThat(result.claimCodesCsv()).contains(",'=학생이,STUDENT,");
        assertThat(result.batch().status()).isEqualTo(ImportStatus.COMMITTED);
        assertThat(count("SELECT count(*) FROM org_members WHERE org_id = ? AND status = 'INVITED'"
                + " AND claim_code_hash IS NOT NULL", org)).isEqualTo(3);
        // plaintext codes are nowhere in the import tables or the roster
        String code = result.claimCodes().getFirst().claimCode();
        assertThat(count("SELECT count(*) FROM import_rows WHERE cells LIKE ? OR message LIKE ?", "%" + code + "%",
                "%" + code + "%")).isZero();
        assertThat(count("SELECT count(*) FROM import_rows WHERE batch_id = ? AND cells IS NOT NULL",
                preview.id())).isZero();
        assertThat(count("SELECT count(*) FROM org_audit_actions WHERE org_id = ? AND action = 'MEMBER_INVITED'",
                org)).isEqualTo(3);
        assertThat(count("SELECT count(*) FROM org_audit_actions WHERE org_id = ? AND action = 'IMPORT_COMMITTED'",
                org)).isEqualTo(1);

        ImportBatch again = upload(ADMIN, org, ImportKind.MEMBERS, file);
        assertThat(again.counts()).isEqualTo(new ImportCounts(0, 0, 3, 0));
        CommitResult second = commit(again.id());
        assertThat(second.claimCodes()).isEmpty();

        ImportBatch renamed = upload(ADMIN, org, ImportKind.MEMBERS, MEMBERS + "S-1,학생 일,STUDENT\n");
        assertThat(renamed.rows()).singleElement().satisfies(r -> {
            assertThat(r.action()).isEqualTo(ImportAction.UPDATE);
            assertThat(r.message()).isEqualTo("이름: 학생일 → 학생 일");
        });
        commit(renamed.id());
        assertThat(jdbc.queryForObject("SELECT display_name FROM org_members WHERE org_id = ? AND external_id = 'S-1'",
                String.class, org)).isEqualTo("학생 일");
        assertThat(count("SELECT count(*) FROM org_members WHERE org_id = ? AND external_id IS NOT NULL", org))
                .isEqualTo(3);
    }

    @Test
    void coursesImportCreatesThenSkipsAndAddsStudents() {
        commit(upload(ADMIN, org, ImportKind.MEMBERS,
                MEMBERS + "T-1,김선생,TEACHER\nS-1,학생일,STUDENT\nS-2,학생이,STUDENT\n").id());
        String file = COURSES + "C-1,수학 A,수학,T-1,S-1,1,19:00,50,2026-12-01,2027-02-28\n"
                + "C-2,영어 B,영어,,,,,,,\n";
        CommitResult first = commit(upload(ADMIN, org, ImportKind.COURSES, file).id());
        assertThat(first.courses()).extracting(c -> c.action() + ":" + c.studentsAdded())
                .containsExactly("CREATE:1", "CREATE:0");
        // the teacher has not linked an account yet: no occurrences, a note instead of a failed commit
        assertThat(first.courses().getFirst().note()).contains("계정을 연결한 뒤");
        assertThat(count("SELECT count(*) FROM courses WHERE org_id = ? AND external_id IN ('C-1', 'C-2')", org))
                .isEqualTo(2);

        ImportBatch same = upload(ADMIN, org, ImportKind.COURSES, file);
        assertThat(same.counts()).isEqualTo(new ImportCounts(0, 0, 2, 0));
        ImportBatch more = upload(ADMIN, org, ImportKind.COURSES,
                COURSES + "C-1,수학 A,수학,T-1,S-1;S-2,1,19:00,50,2026-12-01,2027-02-28\n");
        assertThat(more.rows().getFirst().message()).isEqualTo("바뀜: 학생 1명 추가");
        commit(more.id());
        long courseId = count("SELECT id FROM courses WHERE org_id = ? AND external_id = 'C-1'", org);
        assertThat(count("SELECT count(*) FROM course_members WHERE course_id = ?", courseId)).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM courses WHERE org_id = ?", org)).isEqualTo(2);

        // a rename previewed as A -> B must not overwrite another admin's edit made after the preview
        ImportBatch rename = upload(ADMIN, org, ImportKind.COURSES, COURSES + "C-2,영어 심화,영어,,,,,,,\n");
        assertThat(rename.rows().getFirst().action()).isEqualTo(ImportAction.UPDATE);
        jdbc.update("UPDATE courses SET title = '다른 관리자가 고침' WHERE org_id = ? AND external_id = 'C-2'", org);
        assertStatus(() -> commit(rename.id()), HttpStatus.CONFLICT);
        assertThat(jdbc.queryForObject("SELECT title FROM courses WHERE org_id = ? AND external_id = 'C-2'",
                String.class, org)).isEqualTo("다른 관리자가 고침");
    }

    @Test
    void commitHappensOnceEvenWhenTwoRequestsRace() throws Exception {
        ImportBatch preview = upload(ADMIN, org, ImportKind.MEMBERS, MEMBERS + "S-1,학생,STUDENT\nS-2,학생2,STUDENT\n");
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                Callable<String> call = () -> {
                    start.await();
                    try {
                        commit(preview.id());
                        return "ok";
                    } catch (ApiException e) {
                        return String.valueOf(e.getStatus().value());
                    }
                };
                results.add(pool.submit(call));
            }
            start.countDown();
            List<String> outcomes = new ArrayList<>();
            for (Future<String> f : results) {
                outcomes.add(f.get());
            }
            assertThat(outcomes).containsExactlyInAnyOrder("ok", "409");
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("SELECT count(*) FROM org_members WHERE org_id = ? AND external_id IS NOT NULL", org))
                .isEqualTo(2);
    }

    @Test
    void twoBatchesCreatingTheSameNewNumberRaceToOne200AndOne409() throws Exception {
        for (ImportKind kind : List.of(ImportKind.MEMBERS, ImportKind.COURSES)) {
            String file = kind == ImportKind.MEMBERS ? MEMBERS + "NEW-1,새 학생,STUDENT\n"
                    : COURSES + "NEW-C,새 강좌,수학,,,,,,,\n";
            ImportBatch first = upload(ADMIN, org, kind, file);
            ImportBatch second = upload(ADMIN, org, kind, file);
            assertThat(first.rows().getFirst().action()).isEqualTo(ImportAction.CREATE);
            assertThat(second.rows().getFirst().action()).isEqualTo(ImportAction.CREATE);
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                List<Future<String>> results = new ArrayList<>();
                for (long batchId : List.of(first.id(), second.id())) {
                    results.add(pool.submit(() -> {
                        start.await();
                        try {
                            commit(batchId);
                            return "200";
                        } catch (ApiException e) {
                            return e.getStatus().value() + ":" + e.getMessage();
                        }
                    }));
                }
                start.countDown();
                List<String> outcomes = new ArrayList<>();
                for (Future<String> f : results) {
                    outcomes.add(f.get());
                }
                assertThat(outcomes).as(kind.name()).containsOnlyOnce("200");
                assertThat(outcomes).as(kind.name()).anySatisfy(o -> assertThat(o).startsWith("409:")
                        .contains("미리보기 뒤에"));
            } finally {
                pool.shutdownNow();
            }
        }
        assertThat(count("SELECT count(*) FROM org_members WHERE org_id = ? AND external_id = 'NEW-1'", org))
                .isEqualTo(1);
        assertThat(count("SELECT count(*) FROM courses WHERE org_id = ? AND external_id = 'NEW-C'", org))
                .isEqualTo(1);
        assertThat(count("SELECT count(*) FROM import_batches WHERE status = 'COMMITTED'")).isEqualTo(2);
    }

    @Test
    void errorRowsExpiryAndRosterChangesAre409AndWriteNothing() {
        ImportBatch withError = upload(ADMIN, org, ImportKind.MEMBERS, MEMBERS + "S-1,학생,STUDENT\nA-1,관리자,ADMIN\n");
        assertThat(withError.committable()).isFalse();
        assertStatus(() -> commit(withError.id()), HttpStatus.CONFLICT);

        ImportBatch expired = upload(ADMIN, org, ImportKind.MEMBERS, MEMBERS + "S-1,학생,STUDENT\n");
        jdbc.update("UPDATE import_batches SET expires_at = now() - interval '1 second' WHERE id = ?", expired.id());
        assertThat(tx.execute(s -> service.get(ADMIN, org, expired.id())).status()).isEqualTo(ImportStatus.EXPIRED);
        assertStatus(() -> commit(expired.id()), HttpStatus.CONFLICT);

        ImportBatch stale = upload(ADMIN, org, ImportKind.MEMBERS, MEMBERS + "S-1,학생,STUDENT\n");
        store.insertMember(org, null, OrgRole.ORG_TEACHER, "S-1", "선생님", OrgMemberStatus.INVITED, null, null,
                Instant.now());
        assertStatus(() -> commit(stale.id()), HttpStatus.CONFLICT);

        assertThat(count("SELECT count(*) FROM org_members WHERE org_id = ? AND org_role = 'ORG_STUDENT'", org))
                .isZero();
        assertThat(count("SELECT count(*) FROM import_batches WHERE status = 'COMMITTED'")).isZero();
        assertThat(count("SELECT count(*) FROM org_audit_actions WHERE action = 'IMPORT_COMMITTED'")).isZero();
    }

    @Test
    void batchesAreIsolatedPerOrg() {
        ImportBatch preview = upload(ADMIN, org, ImportKind.MEMBERS, MEMBERS + "S-1,학생,STUDENT\n");
        // the other org's admin cannot reach this org (403) and their own org scope does not find the batch (404)
        assertStatus(() -> tx.execute(s -> service.get(OTHER_ADMIN, org, preview.id())), HttpStatus.FORBIDDEN);
        assertStatus(() -> tx.execute(s -> service.get(OTHER_ADMIN, otherOrg, preview.id())), HttpStatus.NOT_FOUND);
        assertStatus(() -> tx.execute(s -> service.commit(OTHER_ADMIN, otherOrg, preview.id())),
                HttpStatus.NOT_FOUND);
        assertThat(service.recent(OTHER_ADMIN, otherOrg)).isEmpty();
        assertThat(service.recent(ADMIN, org)).hasSize(1);
        // same external id in another org is a different person
        commit(preview.id());
        ImportBatch other = upload(OTHER_ADMIN, otherOrg, ImportKind.MEMBERS, MEMBERS + "S-1,학생,STUDENT\n");
        assertThat(other.counts().create()).isEqualTo(1);
    }

    @Test
    void constraintsAndCleanup() {
        long courseA = store.insertCourse(org, new OrgStore.CourseFields("A", "수학", null, null, null, 50, null,
                null, 90), Instant.now());
        long courseB = store.insertCourse(org, new OrgStore.CourseFields("B", "수학", null, null, null, 50, null,
                null, 90), Instant.now());
        importStore.setCourseExternalId(courseA, "C-1");
        assertThatThrownBy(() -> importStore.setCourseExternalId(courseB, "C-1"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO import_batches(org_id, kind, status, total_rows,"
                + " create_count, update_count, skip_count, error_count, created_by, created_at, expires_at)"
                + " VALUES (?, 'MEMBERS', 'COMMITTED', 0, 0, 0, 0, 0, ?, now(), now())", org, ADMIN))
                .isInstanceOf(DataIntegrityViolationException.class);

        ImportBatch fresh = upload(ADMIN, org, ImportKind.MEMBERS, MEMBERS + "S-1,학생,STUDENT\n");
        ImportBatch old = upload(ADMIN, org, ImportKind.MEMBERS, MEMBERS + "S-2,학생,STUDENT\n");
        jdbc.update("UPDATE import_batches SET expires_at = now() - interval '1 minute' WHERE id = ?", old.id());
        assertThat(new OrgImportCleanupJob(importStore, Clock.systemUTC()).run()).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM import_rows WHERE batch_id = ?", old.id())).isZero();
        assertThat(count("SELECT count(*) FROM import_batches WHERE id = ?", fresh.id())).isEqualTo(1);
        // a committed batch stays readable for one more TTL after the commit
        commit(fresh.id());
        assertThat(jdbc.queryForObject("SELECT expires_at > now() + interval '50 minutes' FROM import_batches"
                + " WHERE id = ?", Boolean.class, fresh.id())).isTrue();
        assertThat(Duration.ofHours(1)).isEqualTo(OrgImportProperties.defaults().batchTtl());
    }
}
