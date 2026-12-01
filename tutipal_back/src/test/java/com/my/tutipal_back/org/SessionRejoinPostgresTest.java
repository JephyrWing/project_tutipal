package com.my.tutipal_back.org;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.org.OrgDtos.AppointAdminRequest;
import com.my.tutipal_back.org.OrgDtos.CourseRequest;
import com.my.tutipal_back.org.OrgDtos.CreateOrgRequest;
import com.my.tutipal_back.org.OrgDtos.IssuedMember;
import com.my.tutipal_back.org.OrgDtos.NewMember;
import com.my.tutipal_back.org.OrgDtos.OccurrenceRequest;
import com.my.tutipal_back.org.OrgImportDtos.ImportKind;
import com.my.tutipal_back.sessions.dto.CreateSessionRequest;
import com.my.tutipal_back.sessions.dto.SessionResponse;
import com.my.tutipal_back.sessions.service.InviteCodeJoinService;
import com.my.tutipal_back.sessions.service.StudySessionService;

/** PT-15 against a fresh disposable PostgreSQL database seeded at V38 before Spring upgrades it. */
@SpringBootTest(properties = {"spring.datasource.hikari.maximum-pool-size=6", "app.org.schedule-interval=PT1H"})
class SessionRejoinPostgresTest {
    private static final String DB_NAME = "tutipal_pt15_e2e";
    private static final long LEGACY_TEACHER = 15001;
    private static final long LEGACY_STUDENT = 15002;
    private static final long LEGACY_ROOM = 15003;
    private static final long LEGACY_QUIZ = 15004;
    private static final String COURSE_TITLE = "PT-15 수학";

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired StudySessionService sessions;
    @Autowired InviteCodeJoinService invites;
    @Autowired SystemOrgService orgs;
    @Autowired OrgRosterService roster;
    @Autowired OrgMembershipService membership;
    @Autowired OrgImportService imports;

    @DynamicPropertySource
    static void upgradeDatabase(DynamicPropertyRegistry properties) {
        String url = System.getenv("PT15_TEST_DB_URL");
        String password = System.getenv("PT15_TEST_DB_PASSWORD");
        if (url == null || !url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/" + DB_NAME)
                || !"disposable".equals(System.getenv("PT15_TEST_DB_ALLOW_RESET"))
                || password == null || password.isBlank()) {
            throw new IllegalStateException("Provide an explicit loopback " + DB_NAME + " disposable database");
        }
        Flyway.configure().dataSource(url, DB_NAME, password).target("38").load().migrate();
        var seed = new JdbcTemplate(new DriverManagerDataSource(url, DB_NAME, password));
        seed.update("""
                INSERT INTO users (id, created_at, updated_at, name, provider, provider_id, role)
                VALUES (?, now(), now(), 'Legacy teacher', 'dev', 'pt15-legacy-teacher', 'USER'),
                       (?, now(), now(), 'Legacy student', 'dev', 'pt15-legacy-student', 'USER')
                """, LEGACY_TEACHER, LEGACY_STUDENT);
        seed.update("""
                INSERT INTO study_sessions (id, created_at, updated_at, title, topic, invite_code, owner_id)
                VALUES (?, now(), now(), 'Legacy room', '수학', 'PT150A', ?)
                """, LEGACY_ROOM, LEGACY_TEACHER);
        seed.update("""
                INSERT INTO session_participants (created_at, updated_at, session_id, user_id, role)
                VALUES (now(), now(), ?, ?, 'TEACHER'), (now(), now(), ?, ?, 'STUDENT')
                """, LEGACY_ROOM, LEGACY_TEACHER, LEGACY_ROOM, LEGACY_STUDENT);
        seed.update("""
                INSERT INTO quizzes (id, created_at, updated_at, session_id, type, question, choices, answer_index, closes_at)
                VALUES (?, now(), now(), ?, 'CHOICE', '2 + 2?', ARRAY['3','4'], 1, now())
                """, LEGACY_QUIZ, LEGACY_ROOM);
        seed.update("""
                INSERT INTO quiz_answers (created_at, updated_at, quiz_id, user_id, choice_index, correct, graded_by)
                VALUES (now(), now(), ?, ?, 1, true, 'AUTO')
                """, LEGACY_QUIZ, LEGACY_STUDENT);

        properties.add("spring.datasource.url", () -> url);
        properties.add("spring.datasource.username", () -> DB_NAME);
        properties.add("spring.datasource.password", () -> password);
    }

    @Test
    void upgradesV38AndPreservesExistingAnswerAfterKick() {
        assertThat(count("SELECT count(*) FROM flyway_schema_history WHERE version = '39' AND success")).isEqualTo(1);
        assertThat(blocks(LEGACY_ROOM, LEGACY_STUDENT)).isZero();
        assertThat(invites.join(LEGACY_STUDENT, "PT150A").id()).isEqualTo(LEGACY_ROOM);
        sessions.kick(LEGACY_TEACHER, LEGACY_ROOM, LEGACY_STUDENT);
        assertStatus(HttpStatus.FORBIDDEN, () -> invites.join(LEGACY_STUDENT, "PT150A"));
        assertThat(count("""
                SELECT count(*) FROM quiz_answers
                WHERE quiz_id = ? AND user_id = ? AND choice_index = 1 AND correct AND graded_by = 'AUTO'
                """, LEGACY_QUIZ, LEGACY_STUDENT)).isEqualTo(1);
    }

    @Test
    void rejectsKickedStudentWithoutUsingInviteFailuresAndPreservesLeaveAndClosedStatuses() {
        long teacher = user("USER");
        long student = user("USER");
        SessionResponse kickedRoom = personalRoom(teacher);
        SessionResponse otherRoom = personalRoom(teacher);
        invites.join(student, kickedRoom.inviteCode());
        sessions.leave(student, kickedRoom.id());
        assertThat(blocks(kickedRoom.id(), student)).isZero();
        assertThat(invites.join(student, kickedRoom.inviteCode()).id()).isEqualTo(kickedRoom.id());

        sessions.kick(teacher, kickedRoom.id(), student);
        assertStatus(HttpStatus.NOT_FOUND, () -> sessions.get(student, kickedRoom.id()));
        for (int attempt = 0; attempt < 6; attempt++) {
            assertThatThrownBy(() -> invites.join(student, kickedRoom.inviteCode()))
                    .isInstanceOfSatisfying(ApiException.class, error -> {
                        assertThat(error.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
                        assertThat(error.getMessage()).isEqualTo("선생님이 내보낸 수업에는 다시 참여할 수 없어요");
                    });
        }
        assertThat(invites.join(student, otherRoom.inviteCode()).id()).isEqualTo(otherRoom.id());
        assertStatus(HttpStatus.NOT_FOUND, () -> invites.join(student, "!!!!"));
        sessions.end(teacher, kickedRoom.id());
        assertStatus(HttpStatus.GONE, () -> invites.join(student, kickedRoom.inviteCode()));
        assertThat(blocks(kickedRoom.id(), student)).isEqualTo(1);
    }

    @Test
    void rosterReEnrollmentCsvAndClaimSkipOnlyTheKickedOccurrence() {
        School school = school();
        long blocked = occurrence(school, 1);
        long other = occurrence(school, 2);
        assertThat(participants(blocked, school.student())).isEqualTo(1);
        assertThat(participants(other, school.student())).isEqualTo(1);
        sessions.openScheduled(blocked);
        String inviteCode = jdbc.queryForObject("SELECT invite_code FROM study_sessions WHERE id = ?",
                String.class, blocked);
        sessions.kick(school.teacher(), blocked, school.student());
        assertStatus(HttpStatus.NOT_FOUND, () -> invites.join(school.student(), inviteCode));

        roster.removeCourseMember(school.admin(), school.org(), school.course(), school.studentMember());
        roster.addCourseMember(school.admin(), school.org(), school.course(), school.studentMember());
        assertOnlyOtherOccurrence(school, blocked, other);

        roster.removeCourseMember(school.admin(), school.org(), school.course(), school.studentMember());
        jdbc.update("UPDATE courses SET external_id = 'PT15-C' WHERE id = ?", school.course());
        String csv = "external_id,title,topic,teacher_external_id,student_external_ids,"
                + "weekday,start_time,duration_minutes,period_start,period_end\n"
                + "PT15-C," + COURSE_TITLE + ",수학,T-1,S-1,,,50,,\n";
        var file = new MockMultipartFile("file", "courses.csv", "text/csv", csv.getBytes(StandardCharsets.UTF_8));
        var preview = imports.upload(school.admin(), school.org(), ImportKind.COURSES, file);
        imports.commit(school.admin(), school.org(), preview.id());
        assertOnlyOtherOccurrence(school, blocked, other);

        roster.removeMember(school.admin(), school.org(), school.studentMember());
        IssuedMember reissued = invite(school, OrgRole.ORG_STUDENT, "S-2");
        roster.addCourseMember(school.admin(), school.org(), school.course(), reissued.member().id());
        var linked = membership.claim(school.student(), reissued.claimCode().code());
        assertThat(linked.orgRole()).isEqualTo(OrgRole.ORG_STUDENT);
        assertThat(roster.courseMembers(school.admin(), school.org(), school.course()))
                .anyMatch(member -> member.id() == reissued.member().id() && member.linked());
        assertOnlyOtherOccurrence(school, blocked, other);
        assertThat(participants(occurrence(school, 3), school.student())).isEqualTo(1);
    }

    @Test
    void teacherAssignmentRollsBackTheCourseAndEarlierRoomTransfer() {
        School school = school();
        long other = occurrence(school, 1);
        long blocked = occurrence(school, 2);
        sessions.kick(school.teacher(), blocked, school.student());
        IssuedMember candidate = invite(school, OrgRole.ORG_TEACHER, "T-2");
        membership.claim(school.student(), candidate.claimCode().code());

        assertTeacherConflict(blocked, () -> roster.updateCourse(school.admin(), school.org(), school.course(),
                courseRequest(candidate.member().id())));
        assertThat(roster.courses(school.admin(), school.org()).getFirst().teacherMemberId())
                .isEqualTo(school.teacherMember());
        assertOwnersUnchanged(school, other, blocked);
        assertThat(participants(other, school.student())).isEqualTo(1);
        assertThat(sessions.get(school.student(), other).myRole().name()).isEqualTo("STUDENT");
    }

    @Test
    void teacherClaimRollsBackTheAccountLinkAndEarlierRoomTransfer() {
        School school = school();
        long other = occurrence(school, 1);
        long blocked = occurrence(school, 2);
        sessions.openScheduled(other);
        sessions.openScheduled(blocked);
        sessions.kick(school.teacher(), blocked, school.student());
        IssuedMember candidate = invite(school, OrgRole.ORG_TEACHER, "T-2");
        roster.updateCourse(school.admin(), school.org(), school.course(), courseRequest(candidate.member().id()));

        assertTeacherConflict(blocked, () -> membership.claim(school.student(), candidate.claimCode().code()));
        assertOwnersUnchanged(school, other, blocked);
        assertThat(count("""
                SELECT count(*) FROM org_members
                WHERE id = ? AND status = 'INVITED' AND user_id IS NULL AND claim_code_hash IS NOT NULL
                """, candidate.member().id())).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void serializesInviteAndKickInBothLockOrders(boolean kickFirst) throws Exception {
        long teacher = user("USER");
        long student = user("USER");
        SessionResponse room = personalRoom(teacher);
        invites.join(student, room.inviteCode());
        Runnable kick = () -> sessions.kick(teacher, room.id(), student);
        Supplier<SessionResponse> join = () -> invites.join(student, room.inviteCode());

        if (kickFirst) {
            assertStatus(HttpStatus.FORBIDDEN, () -> race(kick, join));
        } else {
            race(join::get, () -> {
                kick.run();
                return null;
            });
        }
        assertThat(blocks(room.id(), student)).isEqualTo(1);
        assertThat(participants(room.id(), student)).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void serializesOrgAutoAddAndKickInBothLockOrders(boolean kickFirst) throws Exception {
        School school = school();
        long room = occurrence(school, 1);
        Runnable kick = () -> sessions.kick(school.teacher(), room, school.student());
        Supplier<Boolean> add = () -> sessions.addOrgStudent(room, school.student());

        if (kickFirst) {
            assertThat(race(kick, add)).isFalse();
        } else {
            race(add::get, () -> {
                kick.run();
                return null;
            });
        }
        assertThat(blocks(room, school.student())).isEqualTo(1);
        assertThat(participants(room, school.student())).isZero();
    }

    @Test
    void kickRollbackKeepsParticipantAndDiscardsBlock() {
        long teacher = user("USER");
        long student = user("USER");
        SessionResponse room = personalRoom(teacher);
        invites.join(student, room.inviteCode());
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            sessions.kick(teacher, room.id(), student);
            assertThat(blocks(room.id(), student)).isEqualTo(1);
            status.setRollbackOnly();
        });
        assertThat(blocks(room.id(), student)).isZero();
        assertThat(participants(room.id(), student)).isEqualTo(1);
        assertThat(invites.join(student, room.inviteCode()).id()).isEqualTo(room.id());
    }

    private <T> T race(Runnable first, Supplier<T> second) throws Exception {
        var tx = new TransactionTemplate(transactions);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var waiter = new CompletableFuture<Integer>();
            var pending = tx.execute(status -> {
                int holderPid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                first.run();
                var future = executor.submit(() -> tx.execute(waiting -> {
                    waiter.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                    return second.get();
                }));
                try {
                    int waiterPid = waiter.get(5, TimeUnit.SECONDS);
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (!Boolean.TRUE.equals(jdbc.queryForObject(
                            "SELECT ? = ANY(pg_blocking_pids(?))", Boolean.class, holderPid, waiterPid))) {
                        if (future.isDone() || System.nanoTime() >= deadline) {
                            throw new AssertionError("Second operation did not wait on the first PostgreSQL transaction");
                        }
                        Thread.sleep(20);
                    }
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(error);
                } catch (Exception error) {
                    throw new AssertionError(error);
                }
                return future;
            });
            try {
                return pending.get(10, TimeUnit.SECONDS);
            } catch (ExecutionException error) {
                if (error.getCause() instanceof ApiException api) {
                    throw api;
                }
                throw error;
            }
        }
    }

    private School school() {
        long admin = user("ADMIN");
        long teacher = user("USER");
        long student = user("USER");
        long org = orgs.createOrg(admin, new CreateOrgRequest("PT15-" + admin, "Asia/Seoul")).id();
        orgs.appointAdmin(admin, org, new AppointAdminRequest(admin, "Admin"));
        IssuedMember teacherEntry = roster.inviteMember(admin, org, new NewMember("Teacher", OrgRole.ORG_TEACHER, "T-1"));
        IssuedMember studentEntry = roster.inviteMember(admin, org, new NewMember("Student", OrgRole.ORG_STUDENT, "S-1"));
        membership.claim(teacher, teacherEntry.claimCode().code());
        membership.claim(student, studentEntry.claimCode().code());
        long course = roster.createCourse(admin, org, courseRequest(teacherEntry.member().id())).id();
        roster.addCourseMember(admin, org, course, studentEntry.member().id());
        return new School(admin, teacher, student, org, course, teacherEntry.member().id(), studentEntry.member().id());
    }

    private long occurrence(School school, int hoursAhead) {
        Instant start = Instant.now().plusSeconds(hoursAhead * 3600L);
        return roster.createOccurrence(school.admin(), school.org(), school.course(),
                new OccurrenceRequest(start, start.plusSeconds(1800))).sessionId();
    }

    private IssuedMember invite(School school, OrgRole role, String externalId) {
        return roster.inviteMember(school.admin(), school.org(), new NewMember(externalId, role, externalId));
    }

    private static CourseRequest courseRequest(long teacherMember) {
        return new CourseRequest(COURSE_TITLE, "수학", teacherMember, null, null, 50, null, null, 30);
    }

    private long user(String role) {
        return jdbc.queryForObject("""
                INSERT INTO users (created_at, updated_at, name, provider, provider_id, role)
                VALUES (now(), now(), 'PT15 synthetic', 'dev', ?, ?) RETURNING id
                """, Long.class, UUID.randomUUID().toString(), role);
    }

    private SessionResponse personalRoom(long teacher) {
        return sessions.create(teacher, new CreateSessionRequest("PT-15", "수학", 30));
    }

    private void assertOnlyOtherOccurrence(School school, long blocked, long other) {
        assertThat(blocks(blocked, school.student())).isEqualTo(1);
        assertThat(participants(blocked, school.student())).isZero();
        assertThat(participants(other, school.student())).isEqualTo(1);
    }

    private void assertOwnersUnchanged(School school, long other, long blocked) {
        assertThat(count("SELECT count(*) FROM study_sessions WHERE id IN (?, ?) AND owner_id = ?",
                other, blocked, school.teacher())).isEqualTo(2);
        assertThat(count("""
                SELECT count(*) FROM org_audit_actions
                WHERE org_id = ? AND action = 'SESSION_OWNER_TRANSFERRED'
                """, school.org())).isZero();
        assertThat(participants(blocked, school.student())).isZero();
    }

    private static void assertTeacherConflict(long sessionId, Runnable call) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(ApiException.class, error -> {
            assertThat(error.getStatus()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(error.getMessage()).contains("회차 ID: " + sessionId);
        });
    }

    private static void assertStatus(HttpStatus status, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class,
                error -> assertThat(error.getStatus()).isEqualTo(status));
    }

    private long blocks(long room, long user) {
        return count("SELECT count(*) FROM session_rejoin_blocks WHERE session_id = ? AND user_id = ?", room, user);
    }

    private long participants(long room, long user) {
        return count("SELECT count(*) FROM session_participants WHERE session_id = ? AND user_id = ?", room, user);
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private record School(long admin, long teacher, long student, long org, long course, long teacherMember,
                          long studentMember) {
    }
}
