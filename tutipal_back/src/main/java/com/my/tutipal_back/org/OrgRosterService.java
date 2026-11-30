package com.my.tutipal_back.org;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.learning.tutor.TopicPrompt;
import com.my.tutipal_back.org.OrgDtos.AuditEntry;
import com.my.tutipal_back.org.OrgDtos.AuditPage;
import com.my.tutipal_back.org.OrgDtos.ClaimCode;
import com.my.tutipal_back.org.OrgDtos.Course;
import com.my.tutipal_back.org.OrgDtos.CourseRequest;
import com.my.tutipal_back.org.OrgDtos.GenerateRequest;
import com.my.tutipal_back.org.OrgDtos.IssuedMember;
import com.my.tutipal_back.org.OrgDtos.Member;
import com.my.tutipal_back.org.OrgDtos.NewMember;
import com.my.tutipal_back.org.OrgDtos.Occurrence;
import com.my.tutipal_back.org.OrgDtos.OccurrenceRequest;
import com.my.tutipal_back.org.OrgDtos.OrgAlert;
import com.my.tutipal_back.org.OrgDtos.OrgAlertType;
import com.my.tutipal_back.org.OrgStore.CourseFields;
import com.my.tutipal_back.org.OrgStore.CourseRow;
import com.my.tutipal_back.org.OrgStore.MemberRow;
import com.my.tutipal_back.org.OrgStore.OrgRow;
import com.my.tutipal_back.org.OrgStore.SessionRef;
import com.my.tutipal_back.sessions.service.StudySessionService;
import com.my.tutipal_back.sessions.service.StudySessionService.ScheduledRoom;
import com.my.tutipal_back.users.service.UserService;

/**
 * PT-134 기관 관리자 기능: 명단 · 강좌 · 회차(미리 만든 수업) · 감사 기록. 모든 메서드가 먼저
 * {@link OrgAccess#requireOrgRole}(ORG_ADMIN) 을 확인하고, 그다음 모든 조회를 그 기관으로 묶는다
 * (다른 기관의 명단 · 강좌 · 수업 id 는 404).
 * <p>
 * PT-136(파일 가져오기)도 이 공개 메서드를 그대로 부른다: {@link #inviteMember} · {@link #findMemberByExternalId} ·
 * {@link #reissueClaimCode} · {@link #createCourse} · {@link #addCourseMember} · {@link #createOccurrence} ·
 * {@link #generateOccurrences}. 한 트랜잭션 안에서 여러 번 불러도 된다 (REQUIRED 로 합류).
 */
@Service
@Transactional(readOnly = true)
public class OrgRosterService {

    private static final int AUDIT_PAGE_SIZE = 50;
    static final Duration MAX_OCCURRENCE_LENGTH = Duration.ofHours(12);

    private final OrgStore store;
    private final OrgAccess access;
    private final OrgRooms rooms;
    private final OrgTeacherGrace grace;
    private final StudySessionService sessions;
    private final UserService users;
    private final OrgProperties properties;
    private final Clock clock;

    @Autowired
    public OrgRosterService(OrgStore store, OrgAccess access, OrgRooms rooms, OrgTeacherGrace grace,
                            StudySessionService sessions, UserService users, OrgProperties properties) {
        this(store, access, rooms, grace, sessions, users, properties, Clock.systemUTC());
    }

    OrgRosterService(OrgStore store, OrgAccess access, OrgRooms rooms, OrgTeacherGrace grace,
                     StudySessionService sessions, UserService users, OrgProperties properties, Clock clock) {
        this.store = store;
        this.access = access;
        this.rooms = rooms;
        this.grace = grace;
        this.sessions = sessions;
        this.users = users;
        this.properties = properties;
        this.clock = clock;
    }

    // ---- 명단 ----

    public List<Member> members(long actorId, long orgId, OrgRole role, OrgMemberStatus status) {
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        return store.members(orgId, role, status).stream().map(MemberRow::view).toList();
    }

    /** INVITED 명단 행 + 한 번만 보이는 연결 코드. 기관 관리자는 ORG_TEACHER · ORG_STUDENT 만 추가한다. */
    @Transactional
    public IssuedMember inviteMember(long actorId, long orgId, NewMember request) {
        users.lockActiveAccount(actorId);
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        if (request.orgRole() == OrgRole.ORG_ADMIN) {
            throw new ApiException(HttpStatus.FORBIDDEN, "기관 관리자는 시스템 관리자가 지정해요");
        }
        String displayName = OrgText.displayName(request.displayName());
        String externalId = OrgText.externalId(request.externalId());
        if (externalId != null && store.externalIdTaken(orgId, externalId)) {
            throw new ApiException(HttpStatus.CONFLICT, "같은 번호의 사람이 이미 명단에 있어요");
        }
        Instant now = clock.instant();
        String code = ClaimCodes.generate();
        Instant expiresAt = now.plus(properties.claimCodeTtl());
        long memberId = store.insertMember(orgId, null, request.orgRole(), externalId, displayName,
                OrgMemberStatus.INVITED, ClaimCodes.hash(ClaimCodes.normalize(code)), expiresAt, now);
        store.audit(orgId, actorId, OrgAudit.MEMBER_INVITED, OrgAudit.MEMBER, memberId,
                "role=" + request.orgRole(), now);
        return new IssuedMember(requireMember(orgId, memberId).view(), new ClaimCode(code, expiresAt));
    }

    /** PT-136: 기관 파일의 번호로 기존 명단 행 찾기 (다시 가져올 때 중복을 피하려고). */
    public Optional<Member> findMemberByExternalId(long actorId, long orgId, String externalId) {
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        String normalized = OrgText.externalId(externalId);
        if (normalized == null) {
            return Optional.empty();
        }
        return store.memberByExternalId(orgId, normalized).map(MemberRow::view);
    }

    /** 아직 연결하지 않은(INVITED) 사람의 연결 코드를 새로 만든다. 이전 코드는 바로 쓸 수 없게 된다. */
    @Transactional
    public ClaimCode reissueClaimCode(long actorId, long orgId, long memberId) {
        users.lockActiveAccount(actorId);
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        MemberRow member = store.lockMember(orgId, memberId).orElseThrow(OrgRosterService::memberNotFound);
        requireManagedRole(member);
        if (member.status() != OrgMemberStatus.INVITED) {
            throw new ApiException(HttpStatus.CONFLICT, "이미 계정을 연결했거나 명단에서 빠진 사람이에요");
        }
        Instant now = clock.instant();
        String code = ClaimCodes.generate();
        Instant expiresAt = now.plus(properties.claimCodeTtl());
        store.setClaim(memberId, ClaimCodes.hash(ClaimCodes.normalize(code)), expiresAt, now);
        store.audit(orgId, actorId, OrgAudit.CLAIM_CODE_REISSUED, OrgAudit.MEMBER, memberId, null, now);
        return new ClaimCode(code, expiresAt);
    }

    /**
     * 명단에서 빼기 (REMOVED, 강좌 명단에서도 빠짐). 선생님이면 담당 강좌의 담당을 비우고 유예를 시작한다 (PT-146: 아직 열리지
     * 않은 회차는 app.org.teacher-grace 동안 열지 않고 남겨 두었다가, 그때까지 담당이 정해지지 않으면 스케줄러가 취소).
     * 열린 수업은 방장을 그대로 두고, 기관 관리자에게 넘기지 않는다 (PM 2026-11-30).
     * 학생이면 아직 열리지 않은 수업에서 뺀다. 끝난 수업은 그대로. 이미 빠진 사람이면 아무것도 하지 않는다.
     */
    @Transactional
    public void removeMember(long actorId, long orgId, long memberId) {
        users.lockActiveAccount(actorId);
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        MemberRow member = store.lockMember(orgId, memberId).orElseThrow(OrgRosterService::memberNotFound);
        requireManagedRole(member);
        if (member.status() == OrgMemberStatus.REMOVED) {
            return;
        }
        Instant now = clock.instant();
        if (member.orgRole() == OrgRole.ORG_TEACHER) {
            List<Long> courseIds = store.coursesTaughtBy(memberId);
            store.lockCourses(courseIds);
            store.clearTeacher(memberId, now);
            grace.start(courseIds, actorId, "teacherMemberId=" + memberId + " removed", now);
        } else if (member.userId() != null) {
            List<Long> courseIds = store.coursesOfMember(memberId);
            store.lockCourses(courseIds);
            rooms.removeStudentFromScheduledRooms(courseIds, member.userId());
        }
        store.remove(memberId, now);
        store.audit(orgId, actorId, OrgAudit.MEMBER_REMOVED, OrgAudit.MEMBER, memberId,
                "role=" + member.orgRole(), now);
    }

    // ---- 강좌 ----

    public List<Course> courses(long actorId, long orgId) {
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        return store.courses(orgId);
    }

    @Transactional
    public Course createCourse(long actorId, long orgId, CourseRequest request) {
        users.lockActiveAccount(actorId);
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        CourseFields fields = courseFields(orgId, request);
        Instant now = clock.instant();
        long courseId = store.insertCourse(orgId, fields, now);
        store.audit(orgId, actorId, OrgAudit.COURSE_CREATED, OrgAudit.COURSE, courseId, null, now);
        return course(orgId, courseId);
    }

    /**
     * 강좌 수정. 담당 선생님이 계정을 연결한 다른 선생님으로 바뀌면 끝나지 않은 회차의 방장을 그 선생님에게 넘기고 유예를
     * 끝낸다. 담당을 비우거나 아직 연결하지 않은 선생님으로 바꾸면 유예를 시작한다 (PT-146: 열리지 않은 회차는 남겨 두고
     * 열지 않음), 열린 수업은 방장 그대로 (기관 관리자는 방장이 되지 않는다, PM 2026-11-30).
     * 이미 만든 회차의 시각 · 제목은 바꾸지 않는다 (회차를 취소하고 다시 만든다).
     */
    @Transactional
    public Course updateCourse(long actorId, long orgId, long courseId, CourseRequest request) {
        users.lockActiveAccount(actorId);
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        CourseFields fields = courseFields(orgId, request);
        CourseRow current = store.lockCourse(orgId, courseId).orElseThrow(OrgRosterService::courseNotFound);
        if (current.archived()) {
            throw new ApiException(HttpStatus.CONFLICT, "보관한 강좌는 고칠 수 없어요");
        }
        Instant now = clock.instant();
        store.updateCourse(courseId, fields, now);
        Long newTeacher = fields.teacherMemberId();
        if (!Objects.equals(newTeacher, current.fields().teacherMemberId())) {
            Long teacherUser = newTeacher == null ? null : linkedTeacherUser(requireMember(orgId, newTeacher));
            String reason = "course teacher changed to memberId=" + newTeacher;
            if (teacherUser != null) {
                rooms.transferRooms(orgId, store.liveSessionsOfCourses(List.of(courseId)), teacherUser, actorId,
                        reason, now);
                grace.end(List.of(courseId), actorId, reason, now);
            } else {
                grace.start(List.of(courseId), actorId, reason, now);
            }
        }
        store.audit(orgId, actorId, OrgAudit.COURSE_UPDATED, OrgAudit.COURSE, courseId, null, now);
        return course(orgId, courseId);
    }

    /** 강좌 보관: 더는 회차를 만들 수 없고, 아직 열리지 않은 회차는 취소한다. 열린 · 끝난 수업은 그대로. */
    @Transactional
    public void archiveCourse(long actorId, long orgId, long courseId) {
        users.lockActiveAccount(actorId);
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        CourseRow course = store.lockCourse(orgId, courseId).orElseThrow(OrgRosterService::courseNotFound);
        if (course.archived()) {
            return;
        }
        Instant now = clock.instant();
        for (Long sessionId : store.scheduledSessionsOfCourse(courseId)) {
            if (sessions.cancelIfScheduled(sessionId)) {
                store.audit(orgId, actorId, OrgAudit.OCCURRENCE_CANCELLED, OrgAudit.SESSION, sessionId,
                        "course archived", now);
            }
        }
        store.archiveCourse(courseId, now);
        store.audit(orgId, actorId, OrgAudit.COURSE_ARCHIVED, OrgAudit.COURSE, courseId, null, now);
    }

    public List<Member> courseMembers(long actorId, long orgId, long courseId) {
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        requireCourse(orgId, courseId);
        return store.courseMembers(courseId);
    }

    /** 강좌 명단에 학생(ORG_STUDENT, INVITED 도 가능) 추가. 연결된 학생이면 끝나지 않은 회차에도 바로 넣는다. */
    @Transactional
    public void addCourseMember(long actorId, long orgId, long courseId, long memberId) {
        users.lockActiveAccount(actorId);
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        MemberRow member = store.lockMember(orgId, memberId).orElseThrow(OrgRosterService::memberNotFound);
        if (member.orgRole() != OrgRole.ORG_STUDENT || member.status() == OrgMemberStatus.REMOVED) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "강좌에는 명단의 학생만 넣을 수 있어요");
        }
        CourseRow course = store.lockCourse(orgId, courseId).orElseThrow(OrgRosterService::courseNotFound);
        if (course.archived()) {
            throw new ApiException(HttpStatus.CONFLICT, "보관한 강좌예요");
        }
        Instant now = clock.instant();
        if (!store.addCourseMember(courseId, memberId, now)) {
            return;
        }
        if (member.status() == OrgMemberStatus.ACTIVE) {
            rooms.addStudentToLiveRooms(List.of(courseId), member.userId());
        }
        store.audit(orgId, actorId, OrgAudit.COURSE_MEMBER_ADDED, OrgAudit.COURSE, courseId,
                "memberId=" + memberId, now);
    }

    /** 강좌 명단에서 빼기. 아직 열리지 않은 회차에서도 뺀다 (열린 · 끝난 수업은 그대로). */
    @Transactional
    public void removeCourseMember(long actorId, long orgId, long courseId, long memberId) {
        users.lockActiveAccount(actorId);
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        MemberRow member = store.lockMember(orgId, memberId).orElseThrow(OrgRosterService::memberNotFound);
        store.lockCourse(orgId, courseId).orElseThrow(OrgRosterService::courseNotFound);
        if (!store.removeCourseMember(courseId, memberId)) {
            return;
        }
        if (member.userId() != null) {
            rooms.removeStudentFromScheduledRooms(List.of(courseId), member.userId());
        }
        store.audit(orgId, actorId, OrgAudit.COURSE_MEMBER_REMOVED, OrgAudit.COURSE, courseId,
                "memberId=" + memberId, now());
    }

    // ---- 회차 ----

    public List<Occurrence> occurrences(long actorId, long orgId, long courseId) {
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        requireCourse(orgId, courseId);
        return store.occurrences(courseId);
    }

    /**
     * 회차 하나 = 미리 만든 수업 (SCHEDULED). 방장 = 담당 선생님 계정(TEACHER), 강좌 명단의 연결된 학생 = STUDENT.
     * 담당 선생님이 계정을 연결해야 만들 수 있다 (409). 시작은 지금 이후, 길이는 12시간 이하.
     */
    @Transactional
    public Occurrence createOccurrence(long actorId, long orgId, long courseId, OccurrenceRequest request) {
        users.lockActiveAccount(actorId);
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        CourseRow course = lockCourseForRooms(orgId, courseId);
        long teacherUserId = activeTeacherUser(orgId, course);
        Instant start = request.startsAt();
        Instant end = request.endsAt() != null ? request.endsAt()
                : start.plus(Duration.ofMinutes(course.fields().durationMinutes()));
        Instant now = clock.instant();
        if (!start.isAfter(now)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "지난 시각에는 회차를 만들 수 없어요");
        }
        if (!end.isAfter(start) || Duration.between(start, end).compareTo(MAX_OCCURRENCE_LENGTH) > 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "회차 끝 시각은 시작 뒤 12시간 안이어야 해요");
        }
        if (store.occurrenceExists(courseId, start)) {
            throw new ApiException(HttpStatus.CONFLICT, "같은 시각의 회차가 이미 있어요");
        }
        long sessionId = createRoom(orgId, course, teacherUserId, start, end, actorId, now);
        return occurrence(courseId, sessionId);
    }

    /**
     * 강좌의 주간 일정(요일 · 시작 시각, 기관 시간대)으로 [from, to] 의 회차를 만든다. 이미 있는 시각 · 지난 시각은 건너뛴다
     * (다시 불러도 중복이 생기지 않음). from 생략 = 오늘과 강좌 시작일 중 늦은 날, to 생략 = 강좌 끝 날짜.
     */
    @Transactional
    public List<Occurrence> generateOccurrences(long actorId, long orgId, long courseId, GenerateRequest request) {
        users.lockActiveAccount(actorId);
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        CourseRow course = lockCourseForRooms(orgId, courseId);
        CourseFields f = course.fields();
        if (f.weekday() == null || f.startTime() == null) {
            throw new ApiException(HttpStatus.CONFLICT, "강좌에 요일과 시작 시각을 먼저 정해 주세요");
        }
        long teacherUserId = activeTeacherUser(orgId, course);
        ZoneId zone = zoneOf(orgId);
        Instant now = clock.instant();
        LocalDate from = latest(request == null ? null : request.from(), LocalDate.ofInstant(now, zone),
                f.periodStart());
        LocalDate to = request != null && request.to() != null ? request.to() : f.periodEnd();
        if (to == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "회차를 만들 마지막 날짜(또는 강좌 끝 날짜)가 필요해요");
        }
        if (f.periodEnd() != null && to.isAfter(f.periodEnd())) {
            to = f.periodEnd();
        }
        DayOfWeek weekday = DayOfWeek.of(f.weekday());
        List<Instant> starts = new ArrayList<>();
        for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1)) {
            if (day.getDayOfWeek() != weekday) {
                continue;
            }
            Instant start = day.atTime(f.startTime()).atZone(zone).toInstant();
            if (start.isAfter(now) && !store.occurrenceExists(courseId, start)) {
                starts.add(start);
            }
            if (starts.size() > properties.maxGeneratedOccurrences()) {
                throw new ApiException(HttpStatus.BAD_REQUEST,
                        "한 번에 만들 수 있는 회차는 " + properties.maxGeneratedOccurrences() + "개까지예요");
            }
        }
        List<Occurrence> created = new ArrayList<>();
        for (Instant start : starts) {
            long sessionId = createRoom(orgId, course, teacherUserId, start,
                    start.plus(Duration.ofMinutes(f.durationMinutes())), actorId, now);
            created.add(occurrence(courseId, sessionId));
        }
        return created;
    }

    /** 회차 취소: 끝나지 않은 수업을 종료와 같은 방식으로 닫고 CANCELLED 로 남긴다. */
    @Transactional
    public void cancelOccurrence(long actorId, long orgId, long courseId, long sessionId) {
        users.lockActiveAccount(actorId);
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        SessionRef room = store.courseSession(orgId, courseId, sessionId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "회차를 찾을 수 없어요"));
        if (room.ended() || !sessions.cancelScheduled(sessionId)) {
            throw new ApiException(HttpStatus.CONFLICT, "이미 끝났거나 취소한 회차예요");
        }
        store.audit(orgId, actorId, OrgAudit.OCCURRENCE_CANCELLED, OrgAudit.SESSION, sessionId, null, now());
    }

    // ---- 경고 (PT-146) ----

    /**
     * 기관 관리자 경고: 담당 선생님이 없어 열리지 않은 회차가 곧 취소될 강좌 (유예 시작이 오래된 순). deleteAt 이 지나면
     * 스케줄러가 남은 SCHEDULED 회차를 취소하고, 그러면 이 목록에서 빠진다.
     */
    public List<OrgAlert> alerts(long actorId, long orgId) {
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        return store.teacherMissingCourses(orgId).stream()
                .map(r -> new OrgAlert(OrgAlertType.COURSE_TEACHER_MISSING, r.courseId(), r.title(), r.missingSince(),
                        grace.deleteAt(r.missingSince()), r.affected(), r.nextAt()))
                .toList();
    }

    // ---- 감사 기록 ----

    public AuditPage audit(long actorId, long orgId, Long before) {
        access.requireOrgRole(actorId, orgId, OrgRole.ORG_ADMIN);
        List<AuditEntry> rows = store.audit(orgId, before, AUDIT_PAGE_SIZE + 1);
        if (rows.size() <= AUDIT_PAGE_SIZE) {
            return new AuditPage(rows, null);
        }
        List<AuditEntry> page = List.copyOf(rows.subList(0, AUDIT_PAGE_SIZE));
        return new AuditPage(page, page.getLast().id());
    }

    // ---- 내부 ----

    private long createRoom(long orgId, CourseRow course, long teacherUserId, Instant start, Instant end,
                            long actorId, Instant now) {
        CourseFields f = course.fields();
        long sessionId = sessions.createScheduled(new ScheduledRoom(orgId, course.id(), f.title(), f.topic(),
                teacherUserId, f.aiRetentionDays(), start, end, store.activeStudentUserIds(course.id())));
        store.audit(orgId, actorId, OrgAudit.OCCURRENCE_CREATED, OrgAudit.SESSION, sessionId,
                "courseId=" + course.id() + "; scheduledAt=" + start, now);
        return sessionId;
    }

    /**
     * 회차를 만들 때의 잠금: 담당 선생님 계정(users FOR SHARE) → 강좌 행 순서. 회원 탈퇴(users → 명단 → 강좌 → 수업)와 같은
     * 순서라 교착이 없다. 잠그는 사이 담당이 바뀌었으면 409.
     */
    private CourseRow lockCourseForRooms(long orgId, long courseId) {
        CourseRow peek = store.course(orgId, courseId).orElseThrow(OrgRosterService::courseNotFound);
        Long teacherMemberId = peek.fields().teacherMemberId();
        if (teacherMemberId != null) {
            Long teacherUser = store.member(orgId, teacherMemberId).map(MemberRow::userId).orElse(null);
            if (teacherUser != null && store.accountActive(teacherUser)) {
                users.lockActiveAccount(teacherUser);
            }
        }
        CourseRow course = lockOpenCourse(orgId, courseId);
        if (!Objects.equals(course.fields().teacherMemberId(), teacherMemberId)) {
            throw new ApiException(HttpStatus.CONFLICT, "강좌 담당이 방금 바뀌었어요. 다시 시도해 주세요");
        }
        return course;
    }

    private CourseRow lockOpenCourse(long orgId, long courseId) {
        CourseRow course = store.lockCourse(orgId, courseId).orElseThrow(OrgRosterService::courseNotFound);
        if (course.archived()) {
            throw new ApiException(HttpStatus.CONFLICT, "보관한 강좌예요");
        }
        return course;
    }

    private long activeTeacherUser(long orgId, CourseRow course) {
        Long teacherMemberId = course.fields().teacherMemberId();
        if (teacherMemberId == null) {
            throw new ApiException(HttpStatus.CONFLICT, "강좌 담당 선생님을 먼저 정해 주세요");
        }
        MemberRow teacher = requireMember(orgId, teacherMemberId);
        if (teacher.status() != OrgMemberStatus.ACTIVE || teacher.userId() == null) {
            throw new ApiException(HttpStatus.CONFLICT, "담당 선생님이 아직 계정을 연결하지 않았어요");
        }
        // 탈퇴한 계정이면 방장 잠금이 401 로 끝나므로(관리자 화면이 로그아웃으로 오해) 먼저 409 로 알린다
        if (!store.accountActive(teacher.userId())) {
            throw new ApiException(HttpStatus.CONFLICT, "담당 선생님 계정이 탈퇴했어요. 담당 선생님을 바꿔 주세요");
        }
        return teacher.userId();
    }

    /** 계정을 연결한(ACTIVE) 선생님이면 그 계정, 아니면 null. */
    private static Long linkedTeacherUser(MemberRow teacher) {
        return teacher.status() == OrgMemberStatus.ACTIVE ? teacher.userId() : null;
    }

    private CourseFields courseFields(long orgId, CourseRequest r) {
        String title = OrgText.title(r.title());
        String topic = TopicPrompt.subject(r.topic());
        if ((r.weekday() == null) != (r.startTime() == null)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "요일과 시작 시각은 함께 정해 주세요");
        }
        if (r.periodStart() != null && r.periodEnd() != null && r.periodStart().isAfter(r.periodEnd())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "강좌 시작일이 끝 날짜보다 늦어요");
        }
        if (r.teacherMemberId() != null) {
            // 잠근 상태에서 확인한다 (동시에 그 선생님을 명단에서 빼는 요청과 직렬화: 명단 행 → 강좌 행 순서)
            MemberRow teacher = store.lockMember(orgId, r.teacherMemberId()).orElse(null);
            if (teacher == null || teacher.orgRole() != OrgRole.ORG_TEACHER
                    || teacher.status() == OrgMemberStatus.REMOVED) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "담당 선생님을 명단에서 찾을 수 없어요");
            }
        }
        return new CourseFields(title, topic, r.teacherMemberId(), r.weekday(), r.startTime(),
                r.durationMinutes() == null ? 50 : r.durationMinutes(), r.periodStart(), r.periodEnd(),
                r.aiRetentionDays() == null ? 90 : r.aiRetentionDays());
    }

    private ZoneId zoneOf(long orgId) {
        OrgRow org = store.org(orgId).orElseThrow(() -> new ApiException(HttpStatus.FORBIDDEN,
                "이 기관의 관리자만 할 수 있어요"));
        return ZoneId.of(org.timeZone());
    }

    private static LocalDate latest(LocalDate... dates) {
        LocalDate latest = null;
        for (LocalDate date : dates) {
            if (date != null && (latest == null || date.isAfter(latest))) {
                latest = date;
            }
        }
        return latest;
    }

    private void requireCourse(long orgId, long courseId) {
        if (!store.courseExists(orgId, courseId)) {
            throw courseNotFound();
        }
    }

    private MemberRow requireMember(long orgId, long memberId) {
        return store.member(orgId, memberId).orElseThrow(OrgRosterService::memberNotFound);
    }

    private Course course(long orgId, long courseId) {
        return store.courses(orgId).stream().filter(c -> c.id() == courseId).findFirst()
                .orElseThrow(OrgRosterService::courseNotFound);
    }

    private Occurrence occurrence(long courseId, long sessionId) {
        return store.occurrences(courseId).stream().filter(o -> o.sessionId() == sessionId).findFirst()
                .orElseThrow(() -> new IllegalStateException("created occurrence not found"));
    }

    private static void requireManagedRole(MemberRow member) {
        if (member.orgRole() == OrgRole.ORG_ADMIN) {
            throw new ApiException(HttpStatus.FORBIDDEN, "기관 관리자는 시스템 관리자가 지정 · 해제해요");
        }
    }

    private Instant now() {
        return clock.instant();
    }

    private static ApiException memberNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "명단에서 찾을 수 없어요");
    }

    private static ApiException courseNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "강좌를 찾을 수 없어요");
    }
}
