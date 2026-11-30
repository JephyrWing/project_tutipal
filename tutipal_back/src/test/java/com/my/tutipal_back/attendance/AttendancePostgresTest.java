package com.my.tutipal_back.attendance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import com.my.tutipal_back.attendance.AttendanceStore.HistoryRow;
import com.my.tutipal_back.attendance.AttendanceStore.OccurrenceRow;
import com.my.tutipal_back.attendance.AttendanceStore.OrgStudent;
import com.my.tutipal_back.attendance.AttendanceStore.Row;
import com.my.tutipal_back.common.realtime.Presence.Online;
import com.my.tutipal_back.sessions.entity.SessionStatus;
import com.my.tutipal_back.users.entity.User;
import com.my.tutipal_back.users.repository.AccountCleanup;

/**
 * PT-135: dedicated Gradle task attendanceDbTest only (excluded from test). Disposable loopback PostgreSQL, synthetic
 * data. Missing env fails instead of skipping. Checks V30 constraints and cascades, the open/close statements
 * (student-only, running class only, idempotent, concurrent first joins → one row), dwell accumulation, the sweep's
 * last_seen close and safety nets, roster/history queries, retention and account withdrawal (rows kept).
 */
class AttendancePostgresTest {

    private static final long TEACHER = 9101L;
    private static final long STUDENT = 9102L;
    private static final long OTHER = 9103L;
    private static final long OUTSIDER = 9104L;
    private static final long SESSION = 91001L;
    private static final long ENDED_OLD = 91002L;
    private static final long ENDED_RECENT = 91003L;
    private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    private static final long ORG = 9201L;
    private static final long OTHER_ORG = 9202L;
    private static final long COURSE = 92001L;
    private static final long OTHER_COURSE = 92002L;
    private static final long FOREIGN_COURSE = 92003L;

    private static DriverManagerDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static ExecutorService pool;
    private AttendanceStore store;

    @BeforeAll
    static void prepareDisposableDatabase() {
        String url = System.getenv("ATTENDANCE_TEST_DB_URL");
        if (url == null || !url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/tutipal_attendance_e2e")
                || !"disposable".equals(System.getenv("ATTENDANCE_TEST_DB_ALLOW_RESET"))) {
            throw new IllegalStateException("Provide an explicit loopback tutipal_attendance_e2e disposable database");
        }
        String password = System.getenv("ATTENDANCE_TEST_DB_PASSWORD");
        if (password == null || password.isBlank()) {
            throw new IllegalStateException("Missing disposable DB password");
        }
        dataSource = new DriverManagerDataSource(url, "tutipal_attendance_e2e", password);
        Flyway.configure().dataSource(dataSource).load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        pool = Executors.newFixedThreadPool(8);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE version = '30' AND success",
                Long.class)).isEqualTo(1L);
    }

    @AfterAll
    static void stopPool() {
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    @BeforeEach
    void seed() {
        jdbc.update("DELETE FROM session_attendance");
        jdbc.update("DELETE FROM session_participants WHERE session_id IN (SELECT id FROM study_sessions"
                + " WHERE org_id IN (?,?))", ORG, OTHER_ORG);
        jdbc.update("DELETE FROM study_sessions WHERE org_id IN (?,?)", ORG, OTHER_ORG);
        jdbc.update("DELETE FROM courses WHERE org_id IN (?,?)", ORG, OTHER_ORG);
        jdbc.update("DELETE FROM org_members WHERE org_id IN (?,?)", ORG, OTHER_ORG);
        jdbc.update("DELETE FROM organizations WHERE id IN (?,?)", ORG, OTHER_ORG);
        jdbc.update("DELETE FROM session_participants WHERE user_id IN (?,?,?,?)", TEACHER, STUDENT, OTHER, OUTSIDER);
        jdbc.update("DELETE FROM study_sessions WHERE owner_id IN (?,?,?,?)", TEACHER, STUDENT, OTHER, OUTSIDER);
        jdbc.update("DELETE FROM users WHERE id IN (?,?,?,?)", TEACHER, STUDENT, OTHER, OUTSIDER);
        for (long user : List.of(TEACHER, STUDENT, OTHER, OUTSIDER)) {
            jdbc.update("INSERT INTO users(id,created_at,updated_at,name,provider,provider_id,role)"
                    + " VALUES (?,now(),now(),'synthetic','dev',?,'USER')", user, "attendance-" + user);
        }
        session(SESSION, NOW.minus(Duration.ofHours(1)), null);
        session(ENDED_OLD, NOW.minus(Duration.ofDays(100)), NOW.minus(Duration.ofDays(91)));
        session(ENDED_RECENT, NOW.minus(Duration.ofDays(10)), NOW.minus(Duration.ofDays(9)));
        store = new AttendanceStore(JdbcClient.create(dataSource), new SessionStartTimeResolver());
    }

    private static void session(long id, Instant createdAt, Instant endedAt) {
        jdbc.update("INSERT INTO study_sessions(id,created_at,updated_at,title,topic,invite_code,owner_id,ended_at,"
                        + "ai_retention_days) VALUES (?,?,now(),?,'java',?,?,?,90)", id, time(createdAt), "class " + id,
                "A" + (id % 100000), TEACHER, endedAt == null ? null : time(endedAt));
        jdbc.update("INSERT INTO session_participants(created_at,updated_at,session_id,user_id,role)"
                + " VALUES (now(),now(),?,?,'TEACHER'),(now(),now(),?,?,'STUDENT'),(now(),now(),?,?,'STUDENT')",
                id, TEACHER, id, STUDENT, id, OTHER);
    }

    private static OffsetDateTime time(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static Map<String, Object> row(long session, long user) {
        return jdbc.queryForMap("SELECT * FROM session_attendance WHERE session_id = ? AND user_id = ?", session, user);
    }

    private static Instant at(Map<String, Object> row, String column) {
        Object v = row.get(column);
        return v == null ? null : ((java.sql.Timestamp) v).toInstant();
    }

    private static long count() {
        return jdbc.queryForObject("SELECT count(*) FROM session_attendance", Long.class);
    }

    @Test
    void openRecordsOnlyStudentParticipantsOfARunningClass() {
        assertThat(store.open(SESSION, STUDENT, NOW)).isEqualTo(1);
        assertThat(store.open(SESSION, TEACHER, NOW)).isZero();
        assertThat(store.open(SESSION, OUTSIDER, NOW)).isZero();
        assertThat(store.open(ENDED_RECENT, STUDENT, NOW)).isZero();

        Map<String, Object> r = row(SESSION, STUDENT);
        assertThat(at(r, "first_joined_at")).isEqualTo(NOW);
        assertThat(at(r, "open_since")).isEqualTo(NOW);
        assertThat(count()).isEqualTo(1);
    }

    @Test
    void openIsIdempotentAndRefreshesLastSeen() {
        store.open(SESSION, STUDENT, NOW);
        store.open(SESSION, STUDENT, NOW.plusSeconds(90));

        Map<String, Object> r = row(SESSION, STUDENT);
        assertThat(at(r, "open_since")).isEqualTo(NOW);
        assertThat(at(r, "last_seen_at")).isEqualTo(NOW.plusSeconds(90));
    }

    @Test
    void concurrentFirstJoinsKeepOneRowAndOneInterval() throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(8);
        List<Future<Integer>> results = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            Instant when = NOW.plusMillis(i);
            results.add(pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return store.open(SESSION, STUDENT, when);
            }));
        }
        for (Future<Integer> f : results) {
            assertThat(f.get(10, TimeUnit.SECONDS)).isEqualTo(1);
        }
        Map<String, Object> r = row(SESSION, STUDENT);
        assertThat(count()).isEqualTo(1);
        assertThat(at(r, "open_since")).isEqualTo(at(r, "first_joined_at"));
    }

    @Test
    void closeAccumulatesDwellAndReopenKeepsTheFirstJoin() {
        store.open(SESSION, STUDENT, NOW);
        assertThat(store.close(SESSION, STUDENT, NOW.plusSeconds(300))).isEqualTo(1);
        assertThat(store.close(SESSION, STUDENT, NOW.plusSeconds(400))).isZero();   // nothing open
        store.open(SESSION, STUDENT, NOW.plusSeconds(1000));
        store.close(SESSION, STUDENT, NOW.plusSeconds(1120));

        Map<String, Object> r = row(SESSION, STUDENT);
        assertThat(at(r, "first_joined_at")).isEqualTo(NOW);
        assertThat(at(r, "last_left_at")).isEqualTo(NOW.plusSeconds(1120));
        assertThat(at(r, "open_since")).isNull();
        assertThat(r.get("dwell_seconds")).isEqualTo(420L);
    }

    @Test
    void sweepCloseEndsAtLastSeen() {
        store.open(SESSION, STUDENT, NOW);
        store.open(SESSION, STUDENT, NOW.plusSeconds(60));    // sweep touch
        assertThat(store.openIntervals()).containsExactly(new Online(SESSION, STUDENT));

        store.closeAtLastSeen(SESSION, STUDENT, NOW.plusSeconds(600));

        Map<String, Object> r = row(SESSION, STUDENT);
        assertThat(r.get("dwell_seconds")).isEqualTo(60L);
        assertThat(at(r, "last_left_at")).isEqualTo(NOW.plusSeconds(60));
        assertThat(store.openIntervals()).isEmpty();
    }

    @Test
    void sessionEndAndSafetyNetsCloseAtTheRightTime() {
        store.open(SESSION, STUDENT, NOW.minusSeconds(120));
        store.open(SESSION, OTHER, NOW.minusSeconds(120));
        Instant ended = NOW.minusSeconds(20);

        assertThat(store.closeSession(SESSION, NOW)).isZero();        // still running: nothing to close
        jdbc.update("UPDATE study_sessions SET ended_at = ? WHERE id = ?", time(ended), SESSION);
        assertThat(store.closeSession(SESSION, NOW)).isEqualTo(2);
        assertThat(row(SESSION, STUDENT).get("dwell_seconds")).isEqualTo(100L);
        assertThat(at(row(SESSION, STUDENT), "last_left_at")).isEqualTo(ended);

        // a join that raced the end, and a student removed while still subscribed
        jdbc.update("UPDATE session_attendance SET open_since = ?, last_seen_at = ? WHERE user_id = ?",
                time(NOW.minusSeconds(30)), time(NOW.minusSeconds(30)), STUDENT);
        jdbc.update("UPDATE study_sessions SET ended_at = NULL WHERE id = ?", SESSION);
        store.open(SESSION, OTHER, NOW.minusSeconds(10));
        jdbc.update("DELETE FROM session_participants WHERE session_id = ? AND user_id = ?", SESSION, OTHER);
        assertThat(store.closeIneligible(NOW)).isEqualTo(1);           // only the removed one (class reopened)
        assertThat(at(row(SESSION, OTHER), "open_since")).isNull();
        jdbc.update("UPDATE study_sessions SET ended_at = ? WHERE id = ?", time(ended), SESSION);
        assertThat(store.closeIneligible(NOW)).isEqualTo(1);           // the ended class
        assertThat(store.openIntervals()).isEmpty();
    }

    @Test
    void rosterHasAbsentParticipantsAndRemovedAttendeesButNotTheTeacher() {
        store.open(SESSION, STUDENT, NOW);
        store.close(SESSION, STUDENT, NOW.plusSeconds(60));
        jdbc.update("INSERT INTO session_participants(created_at,updated_at,session_id,user_id,role)"
                + " VALUES (now(),now(),?,?,'STUDENT')", SESSION, OUTSIDER);
        store.open(SESSION, OUTSIDER, NOW);
        jdbc.update("DELETE FROM session_participants WHERE session_id = ? AND user_id = ?", SESSION, OUTSIDER);

        List<Row> roster = store.roster(SESSION);

        assertThat(roster).extracting(Row::userId).containsExactly(STUDENT, OTHER, OUTSIDER);
        assertThat(roster).extracting(Row::participant).containsExactly(true, true, false);
        assertThat(roster.get(0).dwellSeconds()).isEqualTo(60);
        assertThat(roster.get(1).firstJoinedAt()).isNull();
        assertThat(store.sessionTimes(SESSION).orElseThrow().startedAt()).isEqualTo(NOW.minus(Duration.ofHours(1)));
    }

    @Test
    void scheduledOrgRoomStartsAtItsScheduledTimeNotWhenTheRoomOpened() {
        // PT-134 org rooms open a few minutes early; the LATE rule must count from scheduled_at.
        Instant scheduled = NOW.minus(Duration.ofMinutes(50));
        jdbc.update("UPDATE study_sessions SET scheduled_at = ?, scheduled_end_at = ? WHERE id = ?", time(scheduled),
                time(scheduled.plus(Duration.ofMinutes(50))), SESSION);

        assertThat(store.sessionTimes(SESSION).orElseThrow().startedAt()).isEqualTo(scheduled);
        // A personal room (no schedule) still starts when it was opened.
        assertThat(store.sessionTimes(ENDED_RECENT).orElseThrow().startedAt())
                .isEqualTo(NOW.minus(Duration.ofDays(10)));
    }

    @Test
    void historyShowsOwnClassesWithinRetentionOnly() {
        jdbc.update("INSERT INTO session_attendance(session_id,user_id,first_joined_at,last_seen_at,dwell_seconds,"
                + "updated_at) VALUES (?,?,?,?,300,now()),(?,?,?,?,300,now())",
                ENDED_OLD, STUDENT, time(NOW.minus(Duration.ofDays(100))), time(NOW.minus(Duration.ofDays(100))),
                ENDED_RECENT, STUDENT, time(NOW.minus(Duration.ofDays(10))), time(NOW.minus(Duration.ofDays(10))));

        List<HistoryRow> mine = store.history(STUDENT, NOW.minus(Duration.ofDays(90)), 100);

        assertThat(mine).extracting(HistoryRow::sessionId).containsExactly(SESSION, ENDED_RECENT);
        assertThat(mine.get(0).firstJoinedAt()).isNull();                 // participant, never joined
        assertThat(mine.get(1).dwellSeconds()).isEqualTo(300);
        assertThat(store.history(TEACHER, NOW.minus(Duration.ofDays(90)), 100)).isEmpty();
        assertThat(store.history(OUTSIDER, NOW.minus(Duration.ofDays(90)), 100)).isEmpty();
    }

    @Test
    void retentionDeletesOnlyClassesEndedBeforeTheCutoffInBatches() {
        for (long session : List.of(ENDED_OLD, ENDED_RECENT)) {
            jdbc.update("INSERT INTO session_attendance(session_id,user_id,first_joined_at,last_seen_at,updated_at)"
                    + " VALUES (?,?,now(),now(),now()),(?,?,now(),now(),now())", session, STUDENT, session, OTHER);
        }
        store.open(SESSION, STUDENT, NOW);

        Instant cutoff = NOW.minus(Duration.ofDays(90));
        assertThat(store.deleteExpired(cutoff, 1)).isEqualTo(1);
        assertThat(store.deleteExpired(cutoff, 1)).isEqualTo(1);
        assertThat(store.deleteExpired(cutoff, 1)).isZero();
        assertThat(jdbc.queryForList("SELECT session_id FROM session_attendance ORDER BY session_id", Long.class))
                .containsExactly(SESSION, ENDED_RECENT, ENDED_RECENT);
    }

    @Test
    void withdrawalAnonymizesButKeepsAttendance() {
        store.open(SESSION, STUDENT, NOW);
        assertThat(new AccountCleanup(JdbcClient.create(dataSource)).anonymize(STUDENT)).isEqualTo(1);

        assertThat(count()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT name FROM users WHERE id = ?", String.class, STUDENT))
                .isEqualTo(User.WITHDRAWN_NAME);
    }

    @Test
    void constraintsAndCascades() {
        assertThatThrownBy(() -> jdbc.update("INSERT INTO session_attendance(session_id,user_id,first_joined_at,"
                + "last_seen_at,dwell_seconds,updated_at) VALUES (?,?,now(),now(),-1,now())", SESSION, STUDENT))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO session_attendance(session_id,user_id,first_joined_at,"
                + "open_since,last_seen_at,updated_at) VALUES (?,?,now(),now() - interval '1 hour',now(),now())",
                SESSION, STUDENT))
                .isInstanceOf(DataIntegrityViolationException.class);

        store.open(ENDED_RECENT, STUDENT, NOW);    // ended: nothing
        jdbc.update("INSERT INTO session_attendance(session_id,user_id,first_joined_at,last_seen_at,updated_at)"
                + " VALUES (?,?,now(),now(),now())", ENDED_RECENT, STUDENT);
        jdbc.update("DELETE FROM session_participants WHERE session_id = ?", ENDED_RECENT);
        jdbc.update("DELETE FROM study_sessions WHERE id = ?", ENDED_RECENT);
        assertThat(count()).isZero();
    }

    // ---- PT-147 org admin reads ----

    /** Two orgs; COURSE and OTHER_COURSE in ORG, FOREIGN_COURSE in OTHER_ORG. */
    private static void seedOrgs() {
        for (long org : List.of(ORG, OTHER_ORG)) {
            jdbc.update("INSERT INTO organizations(id,name,time_zone,created_by,created_at,updated_at)"
                    + " VALUES (?,?,'Asia/Seoul',?,now(),now())", org, "attendance-org-" + org, TEACHER);
        }
        jdbc.update("INSERT INTO courses(id,org_id,title,topic,created_at,updated_at) VALUES"
                + " (?,?,'c','java',now(),now()),(?,?,'c2','java',now(),now()),(?,?,'f','java',now(),now())",
                COURSE, ORG, OTHER_COURSE, ORG, FOREIGN_COURSE, OTHER_ORG);
    }

    /** An org course room with STUDENT and OTHER as students. */
    private static void orgRoom(long id, long org, long course, Instant scheduledAt, String status, Instant endedAt) {
        jdbc.update("INSERT INTO study_sessions(id,created_at,updated_at,title,topic,invite_code,owner_id,ended_at,"
                        + "ai_retention_days,org_id,course_id,scheduled_at,scheduled_end_at,status)"
                        + " VALUES (?,?,now(),'org class','java',?,?,?,90,?,?,?,?,?)", id,
                time(scheduledAt.minus(Duration.ofDays(7))), "O" + (id % 100000), TEACHER,
                endedAt == null ? null : time(endedAt), org, course, time(scheduledAt),
                time(scheduledAt.plus(Duration.ofMinutes(50))), status);
        jdbc.update("INSERT INTO session_participants(created_at,updated_at,session_id,user_id,role)"
                + " VALUES (now(),now(),?,?,'TEACHER'),(now(),now(),?,?,'STUDENT'),(now(),now(),?,?,'STUDENT')",
                id, TEACHER, id, STUDENT, id, OTHER);
    }

    @Test
    void orgOccurrenceIsScopedToItsOrgAndCourseAndStartsAtTheSchedule() {
        seedOrgs();
        Instant scheduled = NOW.minus(Duration.ofHours(2));
        orgRoom(92101L, ORG, COURSE, scheduled, "ENDED", scheduled.plus(Duration.ofMinutes(50)));
        orgRoom(92102L, OTHER_ORG, FOREIGN_COURSE, scheduled, "OPEN", null);

        OccurrenceRow o = store.orgOccurrence(ORG, COURSE, 92101L).orElseThrow();
        assertThat(o.status()).isEqualTo(SessionStatus.ENDED);
        assertThat(o.startedAt()).isEqualTo(scheduled);
        assertThat(o.scheduledEndAt()).isEqualTo(scheduled.plus(Duration.ofMinutes(50)));
        assertThat(o.attended()).isFalse();
        jdbc.update("INSERT INTO session_attendance(session_id,user_id,first_joined_at,last_seen_at,updated_at)"
                + " VALUES (?,?,?,?,now())", 92101L, STUDENT, time(scheduled), time(scheduled));
        assertThat(store.orgOccurrence(ORG, COURSE, 92101L).orElseThrow().attended()).isTrue();

        assertThat(store.orgOccurrence(ORG, OTHER_COURSE, 92101L)).isEmpty();       // another course
        assertThat(store.orgOccurrence(OTHER_ORG, COURSE, 92101L)).isEmpty();       // another org
        assertThat(store.orgOccurrence(ORG, FOREIGN_COURSE, 92102L)).isEmpty();     // course of another org
        assertThat(store.orgOccurrence(ORG, COURSE, SESSION)).isEmpty();            // personal room
        assertThat(store.courseInOrg(ORG, COURSE)).isTrue();
        assertThat(store.courseInOrg(ORG, FOREIGN_COURSE)).isFalse();
        assertThat(store.orgTimeZone(ORG)).contains("Asia/Seoul");
        assertThat(store.orgTimeZone(9299L)).isEmpty();
    }

    @Test
    void orgOccurrencesFilterByPeriodInStartOrderWithALimit() {
        seedOrgs();
        Instant base = NOW.minus(Duration.ofDays(3));
        orgRoom(92111L, ORG, COURSE, base.plus(Duration.ofDays(2)), "SCHEDULED", null);
        orgRoom(92112L, ORG, COURSE, base, "ENDED", base.plus(Duration.ofMinutes(50)));
        orgRoom(92113L, ORG, COURSE, base.plus(Duration.ofDays(1)), "CANCELLED", base.plus(Duration.ofDays(1)));
        orgRoom(92114L, ORG, OTHER_COURSE, base, "ENDED", base.plus(Duration.ofMinutes(50)));
        orgRoom(92115L, ORG, COURSE, base.minus(Duration.ofDays(10)), "ENDED", base.minus(Duration.ofDays(10)));

        List<OccurrenceRow> found = store.orgOccurrences(ORG, COURSE, base, base.plus(Duration.ofDays(2)), 10);
        assertThat(found).extracting(OccurrenceRow::sessionId).containsExactly(92112L, 92113L);   // to is exclusive
        assertThat(found).extracting(OccurrenceRow::status)
                .containsExactly(SessionStatus.ENDED, SessionStatus.CANCELLED);
        assertThat(store.orgOccurrences(ORG, COURSE, base, base.plus(Duration.ofDays(3)), 2))
                .extracting(OccurrenceRow::sessionId).containsExactly(92112L, 92113L);
        assertThat(store.orgOccurrences(OTHER_ORG, COURSE, base, base.plus(Duration.ofDays(3)), 10)).isEmpty();
    }

    @Test
    void rostersOfSeveralSessionsMatchTheSingleRoster() {
        store.open(SESSION, STUDENT, NOW);
        store.close(SESSION, STUDENT, NOW.plusSeconds(60));
        jdbc.update("INSERT INTO session_attendance(session_id,user_id,first_joined_at,last_seen_at,dwell_seconds,"
                + "updated_at) VALUES (?,?,?,?,300,now())", ENDED_RECENT, OUTSIDER,
                time(NOW.minus(Duration.ofDays(10))), time(NOW.minus(Duration.ofDays(10))));

        Map<Long, List<Row>> rosters = store.rosters(List.of(SESSION, ENDED_RECENT, 99999L));

        assertThat(rosters.get(SESSION)).isEqualTo(store.roster(SESSION));
        assertThat(rosters.get(ENDED_RECENT)).isEqualTo(store.roster(ENDED_RECENT));
        assertThat(rosters.get(ENDED_RECENT)).extracting(Row::userId).containsExactly(STUDENT, OTHER, OUTSIDER);
        assertThat(rosters).doesNotContainKey(99999L);
        assertThat(store.rosters(List.of())).isEmpty();
        assertThat(store.roster(99999L)).isEmpty();
    }

    @Test
    void orgStudentsUseTheLiveRosterRowOfThatOrgAndFlagWithdrawnAccounts() {
        seedOrgs();
        jdbc.update("INSERT INTO org_members(id,org_id,user_id,org_role,display_name,status,removed_at,created_at,"
                + "updated_at) VALUES"
                + " (92201,?,?,'ORG_STUDENT','old name','REMOVED',now(),now(),now()),"
                + " (92202,?,?,'ORG_STUDENT','live name','ACTIVE',NULL,now(),now()),"
                + " (92203,?,?,'ORG_STUDENT','other org name','ACTIVE',NULL,now(),now()),"
                + " (92204,?,?,'ORG_TEACHER','teacher row','ACTIVE',NULL,now(),now()),"
                + " (92205,?,?,'ORG_STUDENT','before withdrawal','REMOVED',now(),now(),now())",
                ORG, STUDENT, ORG, STUDENT, OTHER_ORG, OTHER, ORG, OTHER, ORG, OUTSIDER);
        assertThat(new AccountCleanup(JdbcClient.create(dataSource)).anonymize(OUTSIDER)).isEqualTo(1);

        Map<Long, OrgStudent> people = store.orgStudents(ORG, List.of(STUDENT, OTHER, OUTSIDER));

        assertThat(people.get(STUDENT)).isEqualTo(new OrgStudent(STUDENT, 92202L, "live name", "synthetic", false));
        assertThat(people.get(OTHER).memberId()).isNull();     // only a teacher row in this org, a student elsewhere
        assertThat(people.get(OTHER).displayName()).isNull();
        assertThat(people.get(OUTSIDER).withdrawn()).isTrue();
        assertThat(people.get(OUTSIDER).memberId()).isEqualTo(92205L);   // the service hides it for withdrawn
        assertThat(store.orgStudents(ORG, List.of())).isEmpty();
    }
}
