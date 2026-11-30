package com.my.tutipal_back.org;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import com.my.tutipal_back.org.OrgStore.CourseFields;
import com.my.tutipal_back.sessions.entity.SessionRole;
import com.my.tutipal_back.sessions.entity.SessionStatus;
import com.my.tutipal_back.users.repository.AccountCleanup;

/**
 * PT-134 V29 and OrgStore SQL against a disposable PostgreSQL: dedicated Gradle task orgDbTest only (excluded from
 * test). ORG_TEST_DB_URL=jdbc:postgresql://127.0.0.1:PORT/tutipal_org_e2e, ORG_TEST_DB_ALLOW_RESET=disposable,
 * ORG_TEST_DB_PASSWORD (user tutipal_org_e2e). Flyway clean first; missing env fails instead of skipping.
 * Checks the status backfill of existing rooms (migrated to V27, seeded, then V29), the constraints, and every
 * store query the services use (array binding, NULL filters, withdrawn accounts, scheduler selections).
 */
class OrgStorePostgresTest {

    private static final long ADMIN = 9301L;
    private static final long TEACHER = 9302L;
    private static final long STUDENT = 9303L;
    private static final long WITHDRAWN = 9304L;
    private static final long LEGACY_OPEN = 93000L;
    private static final long LEGACY_ENDED = 93001L;
    private static final AtomicInteger CODES = new AtomicInteger();
    private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.SECONDS);

    private static DriverManagerDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static TransactionTemplate tx;
    private OrgStore store;

    @BeforeAll
    static void prepareDisposableDatabase() {
        String url = System.getenv("ORG_TEST_DB_URL");
        if (url == null || !url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/tutipal_org_e2e")
                || !"disposable".equals(System.getenv("ORG_TEST_DB_ALLOW_RESET"))) {
            throw new IllegalStateException("Provide an explicit loopback tutipal_org_e2e disposable database");
        }
        String password = System.getenv("ORG_TEST_DB_PASSWORD");
        if (password == null || password.isBlank()) {
            throw new IllegalStateException("Missing disposable DB password");
        }
        dataSource = new DriverManagerDataSource(url, "tutipal_org_e2e", password);
        Flyway.configure().dataSource(dataSource).cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(dataSource).target("27").load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        user(ADMIN, "dev");
        jdbc.update("INSERT INTO study_sessions(id,created_at,updated_at,title,topic,invite_code,owner_id,ended_at)"
                + " VALUES (?,now(),now(),'legacy open','java','OG0000',?,NULL)", LEGACY_OPEN, ADMIN);
        jdbc.update("INSERT INTO study_sessions(id,created_at,updated_at,title,topic,invite_code,owner_id,ended_at)"
                + " VALUES (?,now(),now(),'legacy ended','java','OG0001',?,now())", LEGACY_ENDED, ADMIN);

        Flyway.configure().dataSource(dataSource).load().migrate();

        tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    private static void user(long id, String provider) {
        jdbc.update("INSERT INTO users(id,created_at,updated_at,name,provider,provider_id,role)"
                + " VALUES (?,now(),now(),'synthetic',?,?,'USER') ON CONFLICT DO NOTHING", id, provider, "org-" + id);
    }

    @BeforeEach
    void seed() {
        jdbc.update("DELETE FROM org_audit_actions");
        jdbc.update("DELETE FROM session_participants WHERE session_id NOT IN (?, ?)", LEGACY_OPEN, LEGACY_ENDED);
        jdbc.update("DELETE FROM study_sessions WHERE id NOT IN (?, ?)", LEGACY_OPEN, LEGACY_ENDED);
        jdbc.update("DELETE FROM course_members");
        jdbc.update("DELETE FROM courses");
        jdbc.update("DELETE FROM org_members");
        jdbc.update("DELETE FROM organizations");
        user(ADMIN, "dev");
        user(TEACHER, "dev");
        user(STUDENT, "dev");
        user(WITHDRAWN, "withdrawn");
        store = new OrgStore(jdbc);
    }

    @Test
    void existingRoomsAreBackfilledFromEndedAtAndKeepNullOrgColumns() {
        assertThat(jdbc.queryForObject("SELECT status FROM study_sessions WHERE id = ?", String.class, LEGACY_OPEN))
                .isEqualTo("OPEN");
        assertThat(jdbc.queryForObject("SELECT status FROM study_sessions WHERE id = ?", String.class, LEGACY_ENDED))
                .isEqualTo("ENDED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM study_sessions WHERE id IN (?, ?) AND org_id IS NULL"
                + " AND course_id IS NULL AND scheduled_at IS NULL", Long.class, LEGACY_OPEN, LEGACY_ENDED))
                .isEqualTo(2L);
        // a personal room inserted the old way (no status) still defaults to OPEN
        jdbc.update("INSERT INTO study_sessions(created_at,updated_at,title,topic,invite_code,owner_id)"
                + " VALUES (now(),now(),'new personal','java','OG0002',?)", ADMIN);
        assertThat(jdbc.queryForObject("SELECT status FROM study_sessions WHERE invite_code = 'OG0002'",
                String.class)).isEqualTo("OPEN");
    }

    @Test
    void memberConstraintsAndLookups() {
        long org = store.insertOrg("테스트 학원", "Asia/Seoul", ADMIN, NOW);
        assertThat(store.orgNameTaken("테스트 학원")).isTrue();
        assertThatThrownBy(() -> store.insertOrg("테스트 학원", "Asia/Seoul", ADMIN, NOW))
                .isInstanceOf(DataIntegrityViolationException.class);

        long admin = store.insertMember(org, ADMIN, OrgRole.ORG_ADMIN, null, "관리자", OrgMemberStatus.ACTIVE, null,
                null, NOW);
        assertThat(store.hasActiveRole(ADMIN, org, OrgRole.ORG_ADMIN)).isTrue();
        assertThat(store.hasActiveRole(ADMIN, org, OrgRole.ORG_TEACHER)).isFalse();
        assertThat(store.hasActiveRole(ADMIN, org + 1, OrgRole.ORG_ADMIN)).isFalse();

        String hash = ClaimCodes.hash("ABCDEFGHJKMN");
        long invited = store.insertMember(org, null, OrgRole.ORG_STUDENT, "S-1", "학생", OrgMemberStatus.INVITED,
                hash, NOW.plus(Duration.ofDays(1)), NOW);
        assertThat(store.lockMemberByClaimHash(hash)).get().extracting(OrgStore.MemberRow::id).isEqualTo(invited);
        assertThat(store.externalIdTaken(org, "S-1")).isTrue();
        assertThat(store.memberByExternalId(org, "S-1")).isPresent();
        assertThatThrownBy(() -> store.insertMember(org, null, OrgRole.ORG_STUDENT, "S-1", "다른 학생",
                OrgMemberStatus.INVITED, null, null, NOW)).isInstanceOf(DataIntegrityViolationException.class);
        // ACTIVE needs an account; a claim hash needs an expiry
        assertThatThrownBy(() -> store.insertMember(org, null, OrgRole.ORG_STUDENT, null, "x",
                OrgMemberStatus.ACTIVE, null, null, NOW)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> store.insertMember(org, null, OrgRole.ORG_STUDENT, null, "x",
                OrgMemberStatus.INVITED, ClaimCodes.hash("ZZZZZZZZZZZZ"), null, NOW))
                .isInstanceOf(DataIntegrityViolationException.class);

        // NULL filters
        assertThat(store.members(org, null, null)).hasSize(2);
        assertThat(store.members(org, OrgRole.ORG_STUDENT, null)).extracting(OrgStore.MemberRow::id)
                .containsExactly(invited);
        assertThat(store.members(org, null, OrgMemberStatus.ACTIVE)).extracting(OrgStore.MemberRow::id)
                .containsExactly(admin);

        store.activate(invited, STUDENT, NOW);
        assertThat(store.lockMemberByClaimHash(hash)).isEmpty();
        assertThat(store.holdsRole(org, STUDENT, OrgRole.ORG_STUDENT)).isTrue();
        // one live row per (org, account, role)
        assertThatThrownBy(() -> store.insertMember(org, STUDENT, OrgRole.ORG_STUDENT, null, "중복",
                OrgMemberStatus.ACTIVE, null, null, NOW)).isInstanceOf(DataIntegrityViolationException.class);
        store.remove(invited, NOW);
        assertThat(store.holdsRole(org, STUDENT, OrgRole.ORG_STUDENT)).isFalse();
        store.insertMember(org, STUDENT, OrgRole.ORG_STUDENT, null, "다시", OrgMemberStatus.ACTIVE, null, null, NOW);

        assertThat(store.activeMemberships(STUDENT)).extracting(OrgStore.Membership::orgRole)
                .containsExactly(OrgRole.ORG_STUDENT);
        assertThat(store.orgs()).singleElement().satisfies(o -> {
            assertThat(o.admins()).isEqualTo(1);
            assertThat(o.students()).isEqualTo(1);
            assertThat(o.invited()).isZero();
        });
    }

    @Test
    void coursesRoomsAndSchedulerQueries() {
        long org = store.insertOrg("수학 학원", "Asia/Seoul", ADMIN, NOW);
        long teacher = store.insertMember(org, TEACHER, OrgRole.ORG_TEACHER, "T-1", "선생님", OrgMemberStatus.ACTIVE,
                null, null, NOW);
        long student = store.insertMember(org, STUDENT, OrgRole.ORG_STUDENT, "S-1", "학생", OrgMemberStatus.ACTIVE,
                null, null, NOW);
        long gone = store.insertMember(org, WITHDRAWN, OrgRole.ORG_STUDENT, "S-2", "탈퇴", OrgMemberStatus.ACTIVE,
                null, null, NOW);
        long invited = store.insertMember(org, null, OrgRole.ORG_STUDENT, "S-3", "미연결", OrgMemberStatus.INVITED,
                null, null, NOW);
        long course = store.insertCourse(org, new CourseFields("수학 A", "수학", teacher, 1, LocalTime.of(19, 0), 50,
                LocalDate.of(2026, 12, 1), LocalDate.of(2027, 2, 28), 30), NOW);
        assertThat(store.courseExists(org, course)).isTrue();
        assertThat(store.courseExists(org + 1, course)).isFalse();
        for (long m : List.of(student, gone, invited)) {
            assertThat(store.addCourseMember(course, m, NOW)).isTrue();
        }
        assertThat(store.addCourseMember(course, student, NOW)).isFalse();
        assertThat(store.activeStudentUserIds(course)).containsExactly(STUDENT);
        assertThat(store.accountActive(STUDENT)).isTrue();
        assertThat(store.accountActive(WITHDRAWN)).isFalse();
        assertThat(store.accountActive(424242L)).isFalse();
        assertThat(store.coursesTaughtBy(teacher)).containsExactly(course);
        assertThat(store.coursesOfMember(student)).containsExactly(course);
        assertThat(store.courses(org)).singleElement().satisfies(c -> {
            assertThat(c.teacherName()).isEqualTo("선생님");
            assertThat(c.startTime()).isEqualTo(LocalTime.of(19, 0));
            assertThat(c.periodEnd()).isEqualTo(LocalDate.of(2027, 2, 28));
            assertThat(c.studentCount()).isEqualTo(3);
        });
        List<OrgStore.CourseRow> locked = tx.execute(s -> store.lockCourses(List.of(course)));
        assertThat(locked).hasSize(1);
        assertThatThrownBy(() -> store.insertCourse(org, new CourseFields("x", "y", null, 1, null, 50, null, null,
                30), NOW)).isInstanceOf(DataIntegrityViolationException.class);

        Instant soon = NOW.plus(Duration.ofMinutes(5));
        Instant later = NOW.plus(Duration.ofDays(2));
        long dueOpen = room(org, course, soon, soon.plus(Duration.ofMinutes(50)), "SCHEDULED", null);
        long future = room(org, course, later, later.plus(Duration.ofMinutes(50)), "SCHEDULED", null);
        long overdue = room(org, course, NOW.minus(Duration.ofHours(2)), NOW.minus(Duration.ofHours(1)), "OPEN",
                null);
        long ended = room(org, course, NOW.minus(Duration.ofDays(7)), NOW.minus(Duration.ofDays(7)).plusSeconds(60),
                "ENDED", NOW.minus(Duration.ofDays(7)));
        participant(dueOpen, TEACHER, "TEACHER");
        participant(dueOpen, STUDENT, "STUDENT");
        participant(future, STUDENT, "STUDENT");
        participant(ended, STUDENT, "STUDENT");

        assertThat(store.liveSessionsOfCourses(List.of(course))).containsExactly(dueOpen, future, overdue);
        assertThat(store.scheduledSessionsOfCourse(course)).containsExactly(dueOpen, future);
        // withdrawal: only SCHEDULED org rooms of the owner (not the OPEN room)
        assertThat(store.scheduledOrgRoomsOwnedBy(TEACHER)).extracting(OrgStore.OwnedRoom::sessionId)
                .containsExactly(dueOpen, future);
        assertThat(store.scheduledOrgRoomsOwnedBy(ADMIN)).isEmpty();
        List<OrgStore.MemberRow> teacherRows = tx.execute(s -> store.liveMembershipsOf(TEACHER));
        assertThat(teacherRows).extracting(OrgStore.MemberRow::id).containsExactly(teacher);
        assertThat(store.dueToOpen(NOW.plus(Duration.ofMinutes(10)), 10)).containsExactly(dueOpen);
        assertThat(store.dueToEnd(NOW, 10)).containsExactly(overdue);
        // personal rooms are never touched by the scheduler
        assertThat(store.dueToEnd(NOW, 10)).doesNotContain(LEGACY_OPEN);
        assertThat(store.occurrenceExists(course, later)).isTrue();
        assertThat(store.courseSession(org, course, future)).get()
                .satisfies(r -> assertThat(r.status()).isEqualTo(SessionStatus.SCHEDULED));
        assertThat(store.courseSession(org + 1, course, future)).isEmpty();
        assertThat(store.occurrences(course)).extracting(OrgDtos.Occurrence::sessionId)
                .containsExactly(ended, overdue, dueOpen, future);
        assertThat(store.occurrences(course)).filteredOn(o -> o.sessionId() == dueOpen).singleElement()
                .satisfies(o -> assertThat(o.participantCount()).isEqualTo(2));

        assertThat(store.upcoming(STUDENT, 10)).extracting(OrgDtos.UpcomingSession::sessionId)
                .containsExactly(dueOpen, future);
        assertThat(store.upcoming(STUDENT, 10).getFirst().myRole()).isEqualTo(SessionRole.STUDENT);

        // the same course cannot have two live rooms at one start; a cancelled one does not block
        assertThatThrownBy(() -> room(org, course, later, later.plus(Duration.ofMinutes(50)), "SCHEDULED", null))
                .isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update("UPDATE study_sessions SET status = 'CANCELLED', ended_at = now() WHERE id = ?", future);
        assertThat(store.occurrenceExists(course, later)).isFalse();
        room(org, course, later, later.plus(Duration.ofMinutes(50)), "SCHEDULED", null);
        // a scheduled room needs a start, and the end must come after it
        assertThatThrownBy(() -> room(org, course, null, null, "SCHEDULED", null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> room(org, course, later, later, "OPEN", null))
                .isInstanceOf(DataIntegrityViolationException.class);

        store.clearTeacher(teacher, NOW);
        assertThat(store.coursesTaughtBy(teacher)).isEmpty();
        store.remove(student, NOW);
        assertThat(store.coursesOfMember(student)).isEmpty();
        store.archiveCourse(course, NOW);
        assertThat(store.courses(org).getFirst().archived()).isTrue();
    }

    @Test
    void teacherGraceMarksSchedulerSelectionsAlertsAndWithdrawal() {
        long org = store.insertOrg("유예 학원", "Asia/Seoul", ADMIN, NOW);
        long otherOrg = store.insertOrg("다른 학원", "Asia/Seoul", ADMIN, NOW);
        long teacher = store.insertMember(org, TEACHER, OrgRole.ORG_TEACHER, null, "선생님", OrgMemberStatus.ACTIVE,
                null, null, NOW);
        long invitedTeacher = store.insertMember(org, null, OrgRole.ORG_TEACHER, null, "미연결",
                OrgMemberStatus.INVITED, null, null, NOW);
        long goneTeacher = store.insertMember(org, WITHDRAWN, OrgRole.ORG_TEACHER, null, "탈퇴",
                OrgMemberStatus.ACTIVE, null, null, NOW);
        long course = store.insertCourse(org, fields("유예 강좌", teacher), NOW);
        long taught = store.insertCourse(org, fields("담당 있는 강좌", teacher), NOW);
        long invitedCourse = store.insertCourse(org, fields("미연결 담당", invitedTeacher), NOW);
        long goneCourse = store.insertCourse(org, fields("탈퇴 담당", goneTeacher), NOW);
        long archived = store.insertCourse(org, fields("보관", null), NOW);
        long other = store.insertCourse(otherOrg, fields("다른 기관", null), NOW);

        // a course with a linked active teacher is never marked; unlinked / withdrawn / no teacher are
        assertThat(store.markTeacherMissing(List.of(course, taught), NOW)).isEmpty();
        store.clearTeacher(teacher, NOW);
        store.updateCourse(taught, fields("담당 있는 강좌", teacher), NOW);
        List<OrgStore.CourseRow> lockedFour = tx.execute(
                status -> store.lockCourses(List.of(course, taught, invitedCourse, goneCourse)));
        assertThat(lockedFour).hasSize(4);
        assertThat(store.markTeacherMissing(List.of(course, taught, invitedCourse, goneCourse, archived, other), NOW))
                .extracting(OrgStore.CourseRef::id)
                .containsExactlyInAnyOrder(course, invitedCourse, goneCourse, archived, other);
        // already waiting: the first timestamp stays
        assertThat(store.markTeacherMissing(List.of(course), NOW.plusSeconds(60))).isEmpty();
        assertThat(since(course, false)).isEqualTo(NOW);
        assertThat(since(course, true)).isEqualTo(NOW);
        assertThat(since(taught, true)).isNull();
        assertThat(since(424242L, true)).isNull();

        Instant soon = NOW.plus(Duration.ofMinutes(5));
        Instant later = NOW.plus(Duration.ofDays(1));
        long waitingSoon = room(org, course, soon, soon.plus(Duration.ofMinutes(50)), "SCHEDULED", null);
        long waitingLater = room(org, course, later, later.plus(Duration.ofMinutes(50)), "SCHEDULED", null);
        long waitingEnded = room(org, course, NOW.minus(Duration.ofHours(2)), NOW.minus(Duration.ofHours(1)),
                "SCHEDULED", null);
        long openOverdue = room(org, course, NOW.minus(Duration.ofHours(3)), NOW.minus(Duration.ofMinutes(30)),
                "OPEN", null);
        long cancelled = room(org, course, NOW.plus(Duration.ofDays(2)), NOW.plus(Duration.ofDays(2)).plusSeconds(60),
                "CANCELLED", NOW);
        long taughtSoon = room(org, taught, soon, soon.plus(Duration.ofMinutes(50)), "SCHEDULED", null);
        long archivedRoom = room(org, archived, later, later.plus(Duration.ofMinutes(50)), "SCHEDULED", null);
        room(otherOrg, other, later, later.plus(Duration.ofMinutes(50)), "SCHEDULED", null);
        store.archiveCourse(archived, NOW);

        // scheduler: a waiting course's rooms are never opened, its ended-but-unopened room is not "ended" either
        assertThat(store.dueToOpen(NOW.plus(Duration.ofMinutes(10)), 10)).containsExactly(taughtSoon);
        assertThat(store.dueToEnd(NOW, 10)).containsExactly(openOverdue);
        assertThat(store.teacherlessScheduledSessions(List.of(course, taught)))
                .containsExactly(waitingSoon, waitingLater, waitingEnded);
        // grace not over yet: only the room whose end time passed; once over: every still-SCHEDULED room
        assertThat(store.teacherlessDueToCancel(NOW.minus(Duration.ofDays(3)), NOW, 10)).containsExactly(waitingEnded);
        assertThat(store.teacherlessDueToCancel(NOW, NOW, 100)).doesNotContain(openOverdue, cancelled, taughtSoon)
                .contains(waitingSoon, waitingLater, waitingEnded, archivedRoom);
        assertThat(store.room(waitingSoon)).get().satisfies(r -> {
            assertThat(r.orgId()).isEqualTo(org);
            assertThat(r.courseId()).isEqualTo(course);
            assertThat(r.scheduledEndAt()).isEqualTo(soon.plus(Duration.ofMinutes(50)));
        });
        assertThat(store.room(LEGACY_OPEN)).isEmpty();
        // an org room without a course (not made by the app) is still ended by the scheduler (no NULL surprise)
        long courseless = jdbc.queryForObject("""
                INSERT INTO study_sessions(created_at, updated_at, title, topic, invite_code, owner_id, org_id,
                    scheduled_at, scheduled_end_at, status, ai_retention_days)
                VALUES (now(), now(), 'no course', '수학', 'RNOC01', ?, ?, ?, ?, 'SCHEDULED', 30) RETURNING id
                """, Long.class, TEACHER, org, utc(NOW.minus(Duration.ofHours(4))),
                utc(NOW.minus(Duration.ofHours(3))));
        assertThat(store.dueToEnd(NOW, 10)).containsExactly(courseless, openOverdue);
        jdbc.update("UPDATE study_sessions SET status = 'ENDED', ended_at = now() WHERE id = ?", courseless);

        // alerts: only this org, not archived, only courses with SCHEDULED rooms left
        assertThat(store.teacherMissingCourses(org)).singleElement().satisfies(a -> {
            assertThat(a.courseId()).isEqualTo(course);
            assertThat(a.title()).isEqualTo("유예 강좌");
            assertThat(a.missingSince()).isEqualTo(NOW);
            assertThat(a.affected()).isEqualTo(3);
            assertThat(a.nextAt()).isEqualTo(NOW.minus(Duration.ofHours(2)));
        });
        assertThat(store.teacherMissingCounts(List.of(org, otherOrg))).containsEntry(org, 1L)
                .containsEntry(otherOrg, 1L);
        assertThat(store.teacherMissingCounts(List.of())).isEmpty();

        // withdrawal: the owned-session query skips SCHEDULED org rooms (left to the grace), keeps the OPEN one
        assertThat(store.scheduledOrgRoomsOwnedBy(TEACHER)).extracting(OrgStore.OwnedRoom::courseId)
                .contains(course, taught);
        assertThat(new AccountCleanup(JdbcClient.create(dataSource)).openOwnedSessionIds(TEACHER))
                .containsExactly(openOverdue);

        // a linked teacher is assigned: the mark is cleared once, alerts disappear, the scheduler may open again
        assertThat(store.clearTeacherMissing(List.of(course, taught), NOW)).extracting(OrgStore.CourseRef::id)
                .containsExactly(course);
        assertThat(store.clearTeacherMissing(List.of(course), NOW)).isEmpty();
        assertThat(store.teacherMissingCourses(org)).isEmpty();
        assertThat(store.dueToOpen(NOW.plus(Duration.ofMinutes(10)), 10)).containsExactly(waitingEnded, waitingSoon,
                taughtSoon);
        assertThat(store.dueToEnd(NOW, 10)).containsExactly(waitingEnded, openOverdue);
    }

    private Instant since(long courseId, boolean share) {
        return tx.execute(status -> store.lockTeacherMissingSince(courseId, share));
    }

    private static CourseFields fields(String title, Long teacherMember) {
        return new CourseFields(title, "수학", teacherMember, null, null, 50, null, null, 30);
    }

    @Test
    void auditPagesNewestFirst() {
        long org = store.insertOrg("감사 학원", "Asia/Seoul", ADMIN, NOW);
        for (int i = 0; i < 3; i++) {
            store.audit(org, i == 2 ? null : ADMIN, OrgAudit.MEMBER_INVITED, OrgAudit.MEMBER, i, "n=" + i, NOW);
        }
        List<OrgDtos.AuditEntry> first = store.audit(org, null, 2);
        assertThat(first).extracting(OrgDtos.AuditEntry::targetId).containsExactly(2L, 1L);
        assertThat(first.getFirst().actorId()).isNull();
        assertThat(store.audit(org, first.getLast().id(), 2)).extracting(OrgDtos.AuditEntry::targetId)
                .containsExactly(0L);
        assertThatThrownBy(() -> store.audit(org, ADMIN, "X", "NOPE", 1, null, NOW))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private static long room(long org, long course, Instant start, Instant end, String status, Instant endedAt) {
        return jdbc.queryForObject("""
                INSERT INTO study_sessions(created_at, updated_at, title, topic, invite_code, owner_id, org_id,
                    course_id, scheduled_at, scheduled_end_at, status, ended_at, ai_retention_days)
                VALUES (now(), now(), 'room', '수학', ?, ?, ?, ?, ?, ?, ?, ?, 30) RETURNING id
                """, Long.class, "R" + (10000 + CODES.incrementAndGet()), TEACHER, org, course, utc(start), utc(end),
                status, utc(endedAt));
    }

    private static void participant(long session, long user, String role) {
        jdbc.update("INSERT INTO session_participants(created_at, updated_at, session_id, user_id, role)"
                + " VALUES (now(), now(), ?, ?, ?)", session, user, role);
    }

    private static Object utc(Instant value) {
        return value == null ? null : value.atOffset(ZoneOffset.UTC);
    }
}
