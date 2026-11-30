package com.my.tutipal_back.org;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Time;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import com.my.tutipal_back.org.OrgDtos.AuditEntry;
import com.my.tutipal_back.org.OrgDtos.Course;
import com.my.tutipal_back.org.OrgDtos.Member;
import com.my.tutipal_back.org.OrgDtos.Occurrence;
import com.my.tutipal_back.org.OrgDtos.OrgSummary;
import com.my.tutipal_back.org.OrgDtos.UpcomingSession;
import com.my.tutipal_back.sessions.entity.SessionRole;
import com.my.tutipal_back.sessions.entity.SessionStatus;
import com.my.tutipal_back.users.entity.User;

/**
 * PT-134 기관 SQL (V29; PT-146 V34 courses.teacher_missing_since). study_sessions · session_participants 는 읽기만
 * 한다 (쓰기는 StudySessionService).
 * 잠금 순서: users 행(FOR SHARE) → org_members 행 → courses 행(id 순) → study_sessions 행(id 순).
 */
@Repository
class OrgStore {

    record OrgRow(long id, String name, String timeZone) {
    }

    record MemberRow(long id, long orgId, Long userId, OrgRole orgRole, String externalId, String displayName,
                     OrgMemberStatus status, Instant claimExpiresAt, Instant claimedAt, Instant createdAt) {

        Member view() {
            return new Member(id, displayName, externalId, orgRole, status, userId != null, claimExpiresAt,
                    claimedAt, createdAt);
        }
    }

    record CourseFields(String title, String topic, Long teacherMemberId, Integer weekday, LocalTime startTime,
                        int durationMinutes, LocalDate periodStart, LocalDate periodEnd, int aiRetentionDays) {
    }

    record CourseRow(long id, long orgId, CourseFields fields, boolean archived) {
    }

    record SessionRef(long id, long courseId, SessionStatus status, boolean ended) {
    }

    record Membership(long orgId, String orgName, OrgRole orgRole) {
    }

    /** courseId 는 강좌 회차가 아니면 null (앱으로는 생기지 않음). */
    record OwnedRoom(long sessionId, long orgId, Long courseId) {
    }

    record CourseRef(long id, long orgId) {
    }

    /** PT-146 스케줄러가 다시 확인할 회차 정보. courseId 는 강좌 회차가 아니면 null. */
    record RoomRef(long sessionId, long orgId, Long courseId, Instant scheduledEndAt) {
    }

    /** PT-146 담당 선생님 미지정 경고 한 줄 (affected = 남아 있는 SCHEDULED 회차 수, nextAt = 그중 가장 이른 시작). */
    record TeacherMissingRow(long courseId, String title, Instant missingSince, long affected, Instant nextAt) {
    }

    private static final String MEMBER_COLUMNS = "id, org_id, user_id, org_role, external_id, display_name, status,"
            + " claim_expires_at, claimed_at, created_at";
    private static final String COURSE_COLUMNS = "id, org_id, title, topic, teacher_member_id, weekday, start_time,"
            + " duration_minutes, period_start, period_end, ai_retention_days, archived_at";

    private final JdbcTemplate jdbc;

    OrgStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ---- organizations ----

    long insertOrg(String name, String timeZone, long createdBy, Instant now) {
        return insert("""
                INSERT INTO organizations(name, time_zone, created_by, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?)
                """, name, timeZone, createdBy, utc(now), utc(now));
    }

    boolean orgNameTaken(String name) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM organizations WHERE lower(name) = lower(?))", Boolean.class, name));
    }

    Optional<OrgRow> org(long orgId) {
        return jdbc.query("SELECT id, name, time_zone FROM organizations WHERE id = ?",
                (row, i) -> new OrgRow(row.getLong("id"), row.getString("name"), row.getString("time_zone")),
                orgId).stream().findFirst();
    }

    List<OrgSummary> orgs() {
        return jdbc.query("""
                SELECT o.id, o.name, o.time_zone, o.created_at,
                    (SELECT count(*) FROM org_members m WHERE m.org_id = o.id AND m.status = 'ACTIVE'
                        AND m.org_role = 'ORG_ADMIN') AS admins,
                    (SELECT count(*) FROM org_members m WHERE m.org_id = o.id AND m.status = 'ACTIVE'
                        AND m.org_role = 'ORG_TEACHER') AS teachers,
                    (SELECT count(*) FROM org_members m WHERE m.org_id = o.id AND m.status = 'ACTIVE'
                        AND m.org_role = 'ORG_STUDENT') AS students,
                    (SELECT count(*) FROM org_members m WHERE m.org_id = o.id AND m.status = 'INVITED') AS invited,
                    (SELECT count(*) FROM courses c WHERE c.org_id = o.id AND c.archived_at IS NULL) AS courses
                FROM organizations o ORDER BY o.id
                """, (row, i) -> new OrgSummary(row.getLong("id"), row.getString("name"), row.getString("time_zone"),
                instant(row, "created_at"), row.getLong("admins"), row.getLong("teachers"), row.getLong("students"),
                row.getLong("invited"), row.getLong("courses")));
    }

    // ---- members ----

    /** 있고 탈퇴하지 않은 계정. */
    boolean accountActive(long userId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM users WHERE id = ? AND provider <> ?)", Boolean.class, userId,
                User.WITHDRAWN_PROVIDER));
    }

    boolean hasActiveRole(long userId, long orgId, OrgRole role) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM org_members
                               WHERE org_id = ? AND user_id = ? AND org_role = ? AND status = 'ACTIVE')
                """, Boolean.class, orgId, userId, role.name()));
    }

    /** 같은 기관 · 같은 계정 · 같은 역할의 살아 있는 행 (uk_org_members_user_role). */
    boolean holdsRole(long orgId, long userId, OrgRole role) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM org_members
                               WHERE org_id = ? AND user_id = ? AND org_role = ? AND status <> 'REMOVED')
                """, Boolean.class, orgId, userId, role.name()));
    }

    boolean externalIdTaken(long orgId, String externalId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM org_members WHERE org_id = ? AND external_id = ?)", Boolean.class,
                orgId, externalId));
    }

    long insertMember(long orgId, Long userId, OrgRole role, String externalId, String displayName,
                      OrgMemberStatus status, String claimHash, Instant claimExpiresAt, Instant now) {
        return insert("""
                INSERT INTO org_members(org_id, user_id, org_role, external_id, display_name, status, claim_code_hash,
                    claim_expires_at, claimed_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, orgId, userId, role.name(), externalId, displayName, status.name(), claimHash,
                utc(claimExpiresAt), status == OrgMemberStatus.ACTIVE ? utc(now) : null, utc(now), utc(now));
    }

    Optional<MemberRow> member(long orgId, long memberId) {
        return jdbc.query("SELECT " + MEMBER_COLUMNS + " FROM org_members WHERE org_id = ? AND id = ?",
                (row, i) -> member(row), orgId, memberId).stream().findFirst();
    }

    Optional<MemberRow> lockMember(long orgId, long memberId) {
        return jdbc.query("SELECT " + MEMBER_COLUMNS + " FROM org_members WHERE org_id = ? AND id = ? FOR UPDATE",
                (row, i) -> member(row), orgId, memberId).stream().findFirst();
    }

    Optional<MemberRow> lockMemberByClaimHash(String hash) {
        return jdbc.query("SELECT " + MEMBER_COLUMNS + " FROM org_members WHERE claim_code_hash = ? FOR UPDATE",
                (row, i) -> member(row), hash).stream().findFirst();
    }

    Optional<MemberRow> memberByExternalId(long orgId, String externalId) {
        return jdbc.query("SELECT " + MEMBER_COLUMNS + " FROM org_members WHERE org_id = ? AND external_id = ?",
                (row, i) -> member(row), orgId, externalId).stream().findFirst();
    }

    List<MemberRow> members(long orgId, OrgRole role, OrgMemberStatus status) {
        return jdbc.query("SELECT " + MEMBER_COLUMNS + " FROM org_members WHERE org_id = ?"
                        + " AND (?::varchar IS NULL OR org_role = ?) AND (?::varchar IS NULL OR status = ?) ORDER BY id",
                (row, i) -> member(row), orgId, name(role), name(role), name(status), name(status));
    }

    void setClaim(long memberId, String hash, Instant expiresAt, Instant now) {
        jdbc.update("UPDATE org_members SET claim_code_hash = ?, claim_expires_at = ?, updated_at = ? WHERE id = ?",
                hash, utc(expiresAt), utc(now), memberId);
    }

    void activate(long memberId, long userId, Instant now) {
        jdbc.update("""
                UPDATE org_members SET user_id = ?, status = 'ACTIVE', claim_code_hash = NULL, claim_expires_at = NULL,
                    claimed_at = ?, updated_at = ?
                WHERE id = ?
                """, userId, utc(now), utc(now), memberId);
    }

    void remove(long memberId, Instant now) {
        jdbc.update("""
                UPDATE org_members SET status = 'REMOVED', claim_code_hash = NULL, claim_expires_at = NULL,
                    removed_at = ?, updated_at = ?
                WHERE id = ?
                """, utc(now), utc(now), memberId);
        jdbc.update("DELETE FROM course_members WHERE member_id = ?", memberId);
    }

    /** 회원 탈퇴: 이 계정의 살아 있는 명단 행 (잠금). */
    List<MemberRow> liveMembershipsOf(long userId) {
        return jdbc.query("SELECT " + MEMBER_COLUMNS + " FROM org_members WHERE user_id = ? AND status <> 'REMOVED'"
                + " ORDER BY id FOR UPDATE", (row, i) -> member(row), userId);
    }

    List<Membership> activeMemberships(long userId) {
        return jdbc.query("""
                SELECT m.org_id, o.name, m.org_role FROM org_members m JOIN organizations o ON o.id = m.org_id
                WHERE m.user_id = ? AND m.status = 'ACTIVE' ORDER BY m.org_id, m.org_role
                """, (row, i) -> new Membership(row.getLong("org_id"), row.getString("name"),
                OrgRole.valueOf(row.getString("org_role"))), userId);
    }

    // ---- courses ----

    long insertCourse(long orgId, CourseFields f, Instant now) {
        return insert("""
                INSERT INTO courses(org_id, title, topic, teacher_member_id, weekday, start_time, duration_minutes,
                    period_start, period_end, ai_retention_days, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, orgId, f.title(), f.topic(), f.teacherMemberId(), f.weekday(), time(f.startTime()),
                f.durationMinutes(), date(f.periodStart()), date(f.periodEnd()), f.aiRetentionDays(), utc(now),
                utc(now));
    }

    void updateCourse(long courseId, CourseFields f, Instant now) {
        jdbc.update("""
                UPDATE courses SET title = ?, topic = ?, teacher_member_id = ?, weekday = ?, start_time = ?,
                    duration_minutes = ?, period_start = ?, period_end = ?, ai_retention_days = ?, updated_at = ?
                WHERE id = ?
                """, f.title(), f.topic(), f.teacherMemberId(), f.weekday(), time(f.startTime()), f.durationMinutes(),
                date(f.periodStart()), date(f.periodEnd()), f.aiRetentionDays(), utc(now), courseId);
    }

    void archiveCourse(long courseId, Instant now) {
        jdbc.update("UPDATE courses SET archived_at = ?, updated_at = ? WHERE id = ? AND archived_at IS NULL",
                utc(now), utc(now), courseId);
    }

    Optional<CourseRow> course(long orgId, long courseId) {
        return jdbc.query("SELECT " + COURSE_COLUMNS + " FROM courses WHERE org_id = ? AND id = ?",
                (row, i) -> course(row), orgId, courseId).stream().findFirst();
    }

    Optional<CourseRow> lockCourse(long orgId, long courseId) {
        return jdbc.query("SELECT " + COURSE_COLUMNS + " FROM courses WHERE org_id = ? AND id = ? FOR UPDATE",
                (row, i) -> course(row), orgId, courseId).stream().findFirst();
    }

    boolean courseExists(long orgId, long courseId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM courses WHERE org_id = ? AND id = ?)", Boolean.class, orgId, courseId));
    }

    /** 여러 강좌를 id 순으로 잠근다 (명단 변경 ↔ 회차 만들기 직렬화). 보관된 강좌도 포함. */
    List<CourseRow> lockCourses(List<Long> courseIds) {
        if (courseIds.isEmpty()) {
            return List.of();
        }
        return jdbc.query("SELECT " + COURSE_COLUMNS + " FROM courses WHERE id = ANY (?) ORDER BY id FOR UPDATE",
                (row, i) -> course(row), (Object) courseIds.toArray(Long[]::new));
    }

    List<Course> courses(long orgId) {
        return jdbc.query("""
                SELECT c.id, c.title, c.topic, c.teacher_member_id, t.display_name AS teacher_name, c.weekday,
                    c.start_time, c.duration_minutes, c.period_start, c.period_end, c.ai_retention_days, c.archived_at,
                    (SELECT count(*) FROM course_members cm JOIN org_members m ON m.id = cm.member_id
                     WHERE cm.course_id = c.id AND m.status <> 'REMOVED') AS student_count
                FROM courses c LEFT JOIN org_members t ON t.id = c.teacher_member_id
                WHERE c.org_id = ? ORDER BY c.id
                """, (row, i) -> new Course(row.getLong("id"), row.getString("title"), row.getString("topic"),
                nullableLong(row, "teacher_member_id"), row.getString("teacher_name"), nullableInt(row, "weekday"),
                localTime(row, "start_time"), row.getInt("duration_minutes"), localDate(row, "period_start"),
                localDate(row, "period_end"), row.getInt("ai_retention_days"), row.getObject("archived_at") != null,
                row.getLong("student_count")), orgId);
    }

    /** 이 선생님 명단 행이 담당하는 강좌 id (보관 포함). */
    List<Long> coursesTaughtBy(long memberId) {
        return jdbc.queryForList("SELECT id FROM courses WHERE teacher_member_id = ? ORDER BY id", Long.class,
                memberId);
    }

    void clearTeacher(long memberId, Instant now) {
        jdbc.update("UPDATE courses SET teacher_member_id = NULL, updated_at = ? WHERE teacher_member_id = ?",
                utc(now), memberId);
    }

    /**
     * PT-146 유예 시작: 연결된 담당 선생님(ACTIVE · 탈퇴하지 않은 계정)이 없는 강좌에 지금 시각을 적는다. 이미 적힌 강좌는
     * 처음 시각을 그대로 둔다. 새로 적힌 강좌만 돌려준다. 호출하는 쪽이 강좌 행을 잠갔다.
     */
    List<CourseRef> markTeacherMissing(List<Long> courseIds, Instant now) {
        if (courseIds.isEmpty()) {
            return List.of();
        }
        return jdbc.query("""
                UPDATE courses c SET teacher_missing_since = ?, updated_at = ?
                WHERE c.id = ANY (?) AND c.teacher_missing_since IS NULL
                  AND NOT EXISTS (SELECT 1 FROM org_members m JOIN users u ON u.id = m.user_id
                                  WHERE m.id = c.teacher_member_id AND m.status = 'ACTIVE' AND u.provider <> ?)
                RETURNING c.id, c.org_id
                """, (row, i) -> new CourseRef(row.getLong("id"), row.getLong("org_id")), utc(now), utc(now),
                courseIds.toArray(Long[]::new), User.WITHDRAWN_PROVIDER);
    }

    /** PT-146 유예 끝 (연결된 담당 선생님이 정해짐). 실제로 지운 강좌만 돌려준다. */
    List<CourseRef> clearTeacherMissing(List<Long> courseIds, Instant now) {
        if (courseIds.isEmpty()) {
            return List.of();
        }
        return jdbc.query("""
                UPDATE courses SET teacher_missing_since = NULL, updated_at = ?
                WHERE id = ANY (?) AND teacher_missing_since IS NOT NULL
                RETURNING id, org_id
                """, (row, i) -> new CourseRef(row.getLong("id"), row.getLong("org_id")), utc(now),
                courseIds.toArray(Long[]::new));
    }

    /** PT-146 강좌 행을 잠그고(FOR UPDATE, share 면 FOR SHARE) 유예 시작 시각을 읽는다. 없는 강좌 · 유예 아님 = null. */
    Instant lockTeacherMissingSince(long courseId, boolean share) {
        return jdbc.query("SELECT teacher_missing_since FROM courses WHERE id = ?"
                        + (share ? " FOR SHARE" : " FOR UPDATE"), (row, i) -> instant(row, "teacher_missing_since"),
                courseId).stream().filter(Objects::nonNull).findFirst().orElse(null);
    }

    /** PT-146 기관 관리자 경고: 담당 선생님이 없고 열리지 않은 회차가 남은 (보관하지 않은) 강좌, 오래된 순. */
    List<TeacherMissingRow> teacherMissingCourses(long orgId) {
        return jdbc.query("""
                SELECT c.id, c.title, c.teacher_missing_since, count(s.id) AS affected, min(s.scheduled_at) AS next_at
                FROM courses c JOIN study_sessions s ON s.course_id = c.id
                WHERE c.org_id = ? AND c.teacher_missing_since IS NOT NULL AND c.archived_at IS NULL
                  AND s.status = 'SCHEDULED' AND s.ended_at IS NULL
                GROUP BY c.id, c.title, c.teacher_missing_since
                ORDER BY c.teacher_missing_since, c.id
                """, (row, i) -> new TeacherMissingRow(row.getLong("id"), row.getString("title"),
                instant(row, "teacher_missing_since"), row.getLong("affected"), instant(row, "next_at")), orgId);
    }

    /** PT-146 기관별 경고 수 ({@link #teacherMissingCourses} 의 줄 수). 경고가 없는 기관은 빠진다. */
    Map<Long, Long> teacherMissingCounts(List<Long> orgIds) {
        if (orgIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, Long> counts = new HashMap<>();
        jdbc.query("""
                SELECT c.org_id, count(DISTINCT c.id) AS alerts
                FROM courses c JOIN study_sessions s ON s.course_id = c.id
                WHERE c.org_id = ANY (?) AND c.teacher_missing_since IS NOT NULL AND c.archived_at IS NULL
                  AND s.status = 'SCHEDULED' AND s.ended_at IS NULL
                GROUP BY c.org_id
                """, (RowCallbackHandler) row -> counts.put(row.getLong("org_id"), row.getLong("alerts")),
                (Object) orgIds.toArray(Long[]::new));
        return counts;
    }

    /** 이 학생 명단 행이 속한 강좌 id (보관 포함). */
    List<Long> coursesOfMember(long memberId) {
        return jdbc.queryForList("SELECT course_id FROM course_members WHERE member_id = ? ORDER BY course_id",
                Long.class, memberId);
    }

    boolean addCourseMember(long courseId, long memberId, Instant now) {
        return jdbc.update("INSERT INTO course_members(course_id, member_id, created_at) VALUES (?, ?, ?)"
                + " ON CONFLICT DO NOTHING", courseId, memberId, utc(now)) == 1;
    }

    boolean removeCourseMember(long courseId, long memberId) {
        return jdbc.update("DELETE FROM course_members WHERE course_id = ? AND member_id = ?", courseId, memberId) == 1;
    }

    List<Member> courseMembers(long courseId) {
        return jdbc.query("SELECT " + prefixed("m") + " FROM course_members cm JOIN org_members m ON m.id = cm.member_id"
                + " WHERE cm.course_id = ? AND m.status <> 'REMOVED' ORDER BY m.id",
                (row, i) -> member(row).view(), courseId);
    }

    /** 수업에 넣을 학생 계정: 강좌 명단 중 연결된(ACTIVE) ORG_STUDENT, 탈퇴 계정 제외. */
    List<Long> activeStudentUserIds(long courseId) {
        return jdbc.queryForList("""
                SELECT m.user_id FROM course_members cm
                JOIN org_members m ON m.id = cm.member_id
                JOIN users u ON u.id = m.user_id
                WHERE cm.course_id = ? AND m.status = 'ACTIVE' AND m.org_role = 'ORG_STUDENT' AND u.provider <> ?
                ORDER BY m.user_id
                """, Long.class, courseId, User.WITHDRAWN_PROVIDER);
    }

    // ---- rooms (read only) ----

    /** 끝나지 않은(SCHEDULED · OPEN) 회차 수업 id. */
    List<Long> liveSessionsOfCourses(List<Long> courseIds) {
        if (courseIds.isEmpty()) {
            return List.of();
        }
        return jdbc.queryForList("SELECT id FROM study_sessions WHERE course_id = ANY (?) AND ended_at IS NULL"
                + " ORDER BY id", Long.class, (Object) courseIds.toArray(Long[]::new));
    }

    /** 아직 열리지 않은 회차 (강좌 보관 때 취소). */
    List<Long> scheduledSessionsOfCourse(long courseId) {
        return jdbc.queryForList("SELECT id FROM study_sessions WHERE course_id = ? AND ended_at IS NULL"
                + " AND status = 'SCHEDULED' ORDER BY id", Long.class, courseId);
    }

    /** 회원 탈퇴: 이 계정이 방장인 아직 열리지 않은(SCHEDULED) 기관 수업. */
    List<OwnedRoom> scheduledOrgRoomsOwnedBy(long userId) {
        return jdbc.query("""
                SELECT id, org_id, course_id FROM study_sessions
                WHERE owner_id = ? AND org_id IS NOT NULL AND ended_at IS NULL AND status = 'SCHEDULED'
                ORDER BY id
                """, (row, i) -> new OwnedRoom(row.getLong("id"), row.getLong("org_id"),
                nullableLong(row, "course_id")), userId);
    }

    /** PT-146 유예 중인(teacher_missing_since 가 있는) 강좌의 아직 열리지 않은 회차. */
    List<Long> teacherlessScheduledSessions(List<Long> courseIds) {
        if (courseIds.isEmpty()) {
            return List.of();
        }
        return jdbc.queryForList("""
                SELECT s.id FROM study_sessions s JOIN courses c ON c.id = s.course_id
                WHERE s.course_id = ANY (?) AND c.teacher_missing_since IS NOT NULL
                  AND s.status = 'SCHEDULED' AND s.ended_at IS NULL
                ORDER BY s.id
                """, Long.class, (Object) courseIds.toArray(Long[]::new));
    }

    /** PT-146 기관 수업 한 개 (스케줄러가 강좌 행을 잠그기 전에 읽는다). */
    Optional<RoomRef> room(long sessionId) {
        return jdbc.query("SELECT id, org_id, course_id, scheduled_end_at FROM study_sessions"
                        + " WHERE id = ? AND org_id IS NOT NULL", (row, i) -> new RoomRef(row.getLong("id"),
                        row.getLong("org_id"), nullableLong(row, "course_id"), instant(row, "scheduled_end_at")),
                sessionId).stream().findFirst();
    }

    boolean occurrenceExists(long courseId, Instant scheduledAt) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM study_sessions
                               WHERE course_id = ? AND scheduled_at = ? AND status <> 'CANCELLED')
                """, Boolean.class, courseId, utc(scheduledAt)));
    }

    Optional<SessionRef> courseSession(long orgId, long courseId, long sessionId) {
        return jdbc.query("""
                SELECT id, course_id, status, ended_at FROM study_sessions
                WHERE id = ? AND org_id = ? AND course_id = ?
                """, (row, i) -> new SessionRef(row.getLong("id"), row.getLong("course_id"),
                SessionStatus.valueOf(row.getString("status")), row.getObject("ended_at") != null),
                sessionId, orgId, courseId).stream().findFirst();
    }

    List<Occurrence> occurrences(long courseId) {
        return jdbc.query("""
                SELECT s.id, s.course_id, s.title, s.scheduled_at, s.scheduled_end_at, s.status, s.ended_at,
                    (SELECT count(*) FROM session_participants p WHERE p.session_id = s.id) AS participants
                FROM study_sessions s WHERE s.course_id = ? ORDER BY s.scheduled_at, s.id
                """, (row, i) -> new Occurrence(row.getLong("id"), row.getLong("course_id"), row.getString("title"),
                instant(row, "scheduled_at"), instant(row, "scheduled_end_at"), status(row),
                row.getLong("participants")), courseId);
    }

    /** 내가 참가자인 끝나지 않은 기관 수업 (예정 시각 순). */
    List<UpcomingSession> upcoming(long userId, int limit) {
        return jdbc.query("""
                SELECT s.id, s.org_id, s.course_id, s.title, s.scheduled_at, s.scheduled_end_at, s.status, s.ended_at,
                    p.role
                FROM session_participants p JOIN study_sessions s ON s.id = p.session_id
                WHERE p.user_id = ? AND s.org_id IS NOT NULL AND s.ended_at IS NULL
                ORDER BY s.scheduled_at NULLS LAST, s.id LIMIT ?
                """, (row, i) -> new UpcomingSession(row.getLong("id"), row.getLong("org_id"),
                nullableLong(row, "course_id"), row.getString("title"), instant(row, "scheduled_at"),
                instant(row, "scheduled_end_at"), status(row), SessionRole.valueOf(row.getString("role"))),
                userId, limit);
    }

    /** 스케줄러: 열 시각이 된 SCHEDULED 수업. 담당 선생님이 없는(유예 중인) 강좌의 회차는 열지 않는다 (PT-146). */
    List<Long> dueToOpen(Instant openThreshold, int limit) {
        return jdbc.queryForList("""
                SELECT s.id FROM study_sessions s LEFT JOIN courses c ON c.id = s.course_id
                WHERE s.status = 'SCHEDULED' AND s.ended_at IS NULL AND s.scheduled_at <= ?
                  AND c.teacher_missing_since IS NULL
                ORDER BY s.scheduled_at, s.id LIMIT ?
                """, Long.class, utc(openThreshold), limit);
    }

    /**
     * 스케줄러: 종료 예정 시각이 지난 끝나지 않은 기관 수업. 유예 중인 강좌의 열리지 않은 회차는 빼고
     * {@link #teacherlessDueToCancel} 이 CANCELLED 로 닫는다 (PT-146).
     */
    List<Long> dueToEnd(Instant now, int limit) {
        return jdbc.queryForList("""
                SELECT s.id FROM study_sessions s LEFT JOIN courses c ON c.id = s.course_id
                WHERE s.org_id IS NOT NULL AND s.ended_at IS NULL AND s.scheduled_end_at <= ?
                  AND NOT (s.status = 'SCHEDULED' AND c.teacher_missing_since IS NOT NULL)
                ORDER BY s.scheduled_end_at, s.id LIMIT ?
                """, Long.class, utc(now), limit);
    }

    /**
     * PT-146 스케줄러: 유예 중인 강좌의 열리지 않은 회차 중 유예가 끝났거나(teacher_missing_since <= graceStartedBy)
     * 끝 예정 시각이 지난 것.
     */
    List<Long> teacherlessDueToCancel(Instant graceStartedBy, Instant now, int limit) {
        return jdbc.queryForList("""
                SELECT s.id FROM study_sessions s JOIN courses c ON c.id = s.course_id
                WHERE s.status = 'SCHEDULED' AND s.ended_at IS NULL AND c.teacher_missing_since IS NOT NULL
                  AND (c.teacher_missing_since <= ? OR s.scheduled_end_at <= ?)
                ORDER BY s.id LIMIT ?
                """, Long.class, utc(graceStartedBy), utc(now), limit);
    }

    // ---- audit ----

    void audit(long orgId, Long actorId, String action, String targetType, long targetId, String detail,
               Instant now) {
        jdbc.update("""
                INSERT INTO org_audit_actions(org_id, actor_id, action, target_type, target_id, detail, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, orgId, actorId, action, targetType, targetId, detail, utc(now));
    }

    List<AuditEntry> audit(long orgId, Long before, int limit) {
        return jdbc.query("""
                SELECT id, actor_id, action, target_type, target_id, detail, created_at FROM org_audit_actions
                WHERE org_id = ? AND (?::bigint IS NULL OR id < ?) ORDER BY id DESC LIMIT ?
                """, (row, i) -> new AuditEntry(row.getLong("id"), nullableLong(row, "actor_id"),
                row.getString("action"), row.getString("target_type"), row.getLong("target_id"),
                row.getString("detail"), instant(row, "created_at")), orgId, before, before, limit);
    }

    // ---- helpers ----

    private long insert(String sql, Object... args) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement(sql, new String[] {"id"});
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

    private static String prefixed(String alias) {
        return alias + "." + MEMBER_COLUMNS.replace(", ", ", " + alias + ".");
    }

    private static MemberRow member(ResultSet row) throws SQLException {
        return new MemberRow(row.getLong("id"), row.getLong("org_id"), nullableLong(row, "user_id"),
                OrgRole.valueOf(row.getString("org_role")), row.getString("external_id"),
                row.getString("display_name"), OrgMemberStatus.valueOf(row.getString("status")),
                instant(row, "claim_expires_at"), instant(row, "claimed_at"), instant(row, "created_at"));
    }

    private static CourseRow course(ResultSet row) throws SQLException {
        return new CourseRow(row.getLong("id"), row.getLong("org_id"), new CourseFields(row.getString("title"),
                row.getString("topic"), nullableLong(row, "teacher_member_id"), nullableInt(row, "weekday"),
                localTime(row, "start_time"), row.getInt("duration_minutes"), localDate(row, "period_start"),
                localDate(row, "period_end"), row.getInt("ai_retention_days")), row.getObject("archived_at") != null);
    }

    private static SessionStatus status(ResultSet row) throws SQLException {
        SessionStatus stored = SessionStatus.valueOf(row.getString("status"));
        if (row.getObject("ended_at") != null) {
            return stored == SessionStatus.CANCELLED ? SessionStatus.CANCELLED : SessionStatus.ENDED;
        }
        return stored == SessionStatus.SCHEDULED ? SessionStatus.SCHEDULED : SessionStatus.OPEN;
    }

    private static String name(Enum<?> value) {
        return value == null ? null : value.name();
    }

    private static OffsetDateTime utc(Instant value) {
        return value == null ? null : value.atOffset(ZoneOffset.UTC);
    }

    private static Time time(LocalTime value) {
        return value == null ? null : Time.valueOf(value);
    }

    private static Date date(LocalDate value) {
        return value == null ? null : Date.valueOf(value);
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        OffsetDateTime value = row.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static Long nullableLong(ResultSet row, String column) throws SQLException {
        long value = row.getLong(column);
        return row.wasNull() ? null : value;
    }

    private static Integer nullableInt(ResultSet row, String column) throws SQLException {
        int value = row.getInt(column);
        return row.wasNull() ? null : value;
    }

    private static LocalTime localTime(ResultSet row, String column) throws SQLException {
        return row.getObject(column, LocalTime.class);
    }

    private static LocalDate localDate(ResultSet row, String column) throws SQLException {
        return row.getObject(column, LocalDate.class);
    }
}
