package com.my.tutipal_back.org;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import com.my.tutipal_back.sessions.entity.SessionRole;
import com.my.tutipal_back.sessions.entity.SessionStatus;

/** PT-134 기관 API 요청 · 응답. 학생 학습 데이터(답안 · 대화 · 집중도 등)는 어떤 응답에도 넣지 않는다. */
public final class OrgDtos {

    private OrgDtos() {
    }

    // ---- 시스템 관리자 (/api/admin/orgs) ----

    /** timeZone 생략 = Asia/Seoul (강좌 요일 · 시작 시각을 읽는 시간대). */
    public record CreateOrgRequest(@NotBlank @Size(max = 100) String name, @Size(max = 40) String timeZone) {
    }

    /** 운영 정보만: 인원 수 · 강좌 수. */
    public record OrgSummary(long id, String name, String timeZone, Instant createdAt, long admins, long teachers,
                             long students, long invited, long courses) {
    }

    /** userId 가 있으면 그 계정을 바로 ORG_ADMIN(ACTIVE) 으로, 없으면 displayName 으로 INVITED + 연결 코드. */
    public record AppointAdminRequest(@Positive Long userId, @Size(max = 50) String displayName) {
    }

    // ---- 명단 ----

    /** 기관 관리자가 추가하는 사람 (ORG_TEACHER · ORG_STUDENT). externalId 는 기관 파일의 번호 (기관 안에서 유일). */
    public record NewMember(@NotBlank @Size(max = 50) String displayName, @NotNull OrgRole orgRole,
                            @Size(max = 64) String externalId) {
    }

    public record Member(long id, String displayName, String externalId, OrgRole orgRole, OrgMemberStatus status,
                         boolean linked, Instant claimExpiresAt, Instant claimedAt, Instant createdAt) {
    }

    /** 연결 코드는 이 응답에서 한 번만 보인다 (서버에는 해시만 남음). */
    public record ClaimCode(String code, Instant expiresAt) {
    }

    /** claimCode 는 이미 계정과 연결된 경우 null. */
    public record IssuedMember(Member member, ClaimCode claimCode) {
    }

    // ---- 강좌 ----

    /**
     * weekday(1 = 월 .. 7 = 일) 와 startTime 은 함께 쓰거나 함께 비운다. 생략한 durationMinutes = 50,
     * aiRetentionDays = 90. teacherMemberId 는 같은 기관의 ORG_TEACHER (INVITED 도 가능, 회차를 만들 때는 ACTIVE 필요).
     */
    public record CourseRequest(@NotBlank @Size(max = 50) String title, @NotBlank @Size(max = 30) String topic,
                                @Positive Long teacherMemberId, @Min(1) @Max(7) Integer weekday,
                                LocalTime startTime, @Min(5) @Max(600) Integer durationMinutes,
                                LocalDate periodStart, LocalDate periodEnd,
                                @Min(0) @Max(90) Integer aiRetentionDays) {
    }

    public record Course(long id, String title, String topic, Long teacherMemberId, String teacherName,
                         Integer weekday, LocalTime startTime, int durationMinutes, LocalDate periodStart,
                         LocalDate periodEnd, int aiRetentionDays, boolean archived, long studentCount) {
    }

    public record CourseMemberRequest(@NotNull @Positive Long memberId) {
    }

    // ---- 회차 (미리 만든 수업) ----

    /** endsAt 생략 = startsAt + 강좌 수업 시간. */
    public record OccurrenceRequest(@NotNull Instant startsAt, Instant endsAt) {
    }

    /** from · to 생략 = 오늘(기관 시간대)과 강좌 기간 끝. */
    public record GenerateRequest(LocalDate from, LocalDate to) {
    }

    public record Occurrence(long sessionId, long courseId, String title, Instant scheduledAt, Instant scheduledEndAt,
                             SessionStatus status, long participantCount) {
    }

    // ---- 경고 (PT-146) ----

    public enum OrgAlertType {
        /** 담당 선생님이 없어 열리지 않은 회차가 deleteAt 에 취소될 강좌. */
        COURSE_TEACHER_MISSING
    }

    /**
     * missingSince = 담당 선생님이 없어진 시각, deleteAt = missingSince + app.org.teacher-grace (남은 SCHEDULED 회차 취소),
     * affectedOccurrences = 남은 SCHEDULED 회차 수 (1 이상), nextOccurrenceAt = 그중 가장 이른 시작.
     */
    public record OrgAlert(OrgAlertType type, long courseId, String courseTitle, Instant missingSince, Instant deleteAt,
                           long affectedOccurrences, Instant nextOccurrenceAt) {
    }

    // ---- 감사 기록 ----

    public record AuditEntry(long id, Long actorId, String action, String targetType, long targetId, String detail,
                             Instant createdAt) {
    }

    public record AuditPage(List<AuditEntry> items, Long nextBefore) {
    }

    // ---- 사용자 (/api/orgs) ----

    public record ClaimRequest(@NotBlank @Size(max = 40) String code) {
    }

    public record ClaimResult(long orgId, String orgName, OrgRole orgRole, String displayName) {
    }

    /** alertCount (PT-146) = 내가 ORG_ADMIN 인 기관의 경고 수 (GET .../admin/alerts 의 개수). 관리자가 아니면 0. */
    public record MyOrg(long orgId, String name, List<OrgRole> roles, long alertCount) {
    }

    public record UpcomingSession(long sessionId, long orgId, Long courseId, String title, Instant scheduledAt,
                                  Instant scheduledEndAt, SessionStatus status, SessionRole myRole) {
    }

    public record MyOrgs(List<MyOrg> orgs, List<UpcomingSession> upcoming) {
    }
}
