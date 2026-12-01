package com.my.tutipal_back.org;

import java.util.List;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.my.tutipal_back.org.OrgDtos.AuditPage;
import com.my.tutipal_back.org.OrgDtos.ClaimCode;
import com.my.tutipal_back.org.OrgDtos.Course;
import com.my.tutipal_back.org.OrgDtos.CourseMemberRequest;
import com.my.tutipal_back.org.OrgDtos.CourseRequest;
import com.my.tutipal_back.org.OrgDtos.GenerateRequest;
import com.my.tutipal_back.org.OrgDtos.IssuedMember;
import com.my.tutipal_back.org.OrgDtos.Member;
import com.my.tutipal_back.org.OrgDtos.NewMember;
import com.my.tutipal_back.org.OrgDtos.Occurrence;
import com.my.tutipal_back.org.OrgDtos.OccurrenceRequest;
import com.my.tutipal_back.org.OrgDtos.OrgAlert;

/**
 * PT-134 기관 관리자 API. 로그인만 필터가 확인하고(/api/** authenticated), 기관 권한은 서비스의 OrgAccess 가 확인한다
 * (남의 기관 → 403).
 */
@RestController
@RequestMapping("/api/orgs/{orgId}/admin")
class OrgAdminController {

    private final OrgRosterService service;

    OrgAdminController(OrgRosterService service) {
        this.service = service;
    }

    // ---- 명단 ----

    @GetMapping("/members")
    public List<Member> members(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId,
                                @RequestParam(required = false) OrgRole role,
                                @RequestParam(required = false) OrgMemberStatus status) {
        return service.members(userId(me), orgId, role, status);
    }

    @PostMapping("/members")
    @ResponseStatus(HttpStatus.CREATED)
    public IssuedMember invite(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId,
                               @Valid @RequestBody NewMember request) {
        return service.inviteMember(userId(me), orgId, request);
    }

    @DeleteMapping("/members/{memberId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void remove(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId,
                       @PathVariable long memberId) {
        service.removeMember(userId(me), orgId, memberId);
    }

    @PostMapping("/members/{memberId}/claim-code")
    public ClaimCode reissue(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId,
                             @PathVariable long memberId) {
        return service.reissueClaimCode(userId(me), orgId, memberId);
    }

    // ---- 강좌 ----

    @GetMapping("/courses")
    public List<Course> courses(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId) {
        return service.courses(userId(me), orgId);
    }

    @PostMapping("/courses")
    @ResponseStatus(HttpStatus.CREATED)
    public Course createCourse(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId,
                               @Valid @RequestBody CourseRequest request) {
        return service.createCourse(userId(me), orgId, request);
    }

    @PutMapping("/courses/{courseId}")
    public Course updateCourse(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId,
                               @PathVariable long courseId, @Valid @RequestBody CourseRequest request) {
        return service.updateCourse(userId(me), orgId, courseId, request);
    }

    /** 삭제 대신 보관 (지난 수업 기록을 지키려고). 아직 열리지 않은 회차는 취소된다. */
    @DeleteMapping("/courses/{courseId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void archiveCourse(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId,
                              @PathVariable long courseId) {
        service.archiveCourse(userId(me), orgId, courseId);
    }

    @GetMapping("/courses/{courseId}/members")
    public List<Member> courseMembers(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId,
                                      @PathVariable long courseId) {
        return service.courseMembers(userId(me), orgId, courseId);
    }

    @PostMapping("/courses/{courseId}/members")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void addCourseMember(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId,
                                @PathVariable long courseId, @Valid @RequestBody CourseMemberRequest request) {
        service.addCourseMember(userId(me), orgId, courseId, request.memberId());
    }

    @DeleteMapping("/courses/{courseId}/members/{memberId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeCourseMember(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId,
                                   @PathVariable long courseId, @PathVariable long memberId) {
        service.removeCourseMember(userId(me), orgId, courseId, memberId);
    }

    // ---- 회차 ----

    @GetMapping("/courses/{courseId}/occurrences")
    public List<Occurrence> occurrences(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId,
                                        @PathVariable long courseId) {
        return service.occurrences(userId(me), orgId, courseId);
    }

    @PostMapping("/courses/{courseId}/occurrences")
    @ResponseStatus(HttpStatus.CREATED)
    public Occurrence createOccurrence(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId,
                                       @PathVariable long courseId, @Valid @RequestBody OccurrenceRequest request) {
        return service.createOccurrence(userId(me), orgId, courseId, request);
    }

    @PostMapping("/courses/{courseId}/occurrences/generate")
    public List<Occurrence> generate(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId,
                                     @PathVariable long courseId,
                                     @RequestBody(required = false) GenerateRequest request) {
        return service.generateOccurrences(userId(me), orgId, courseId, request);
    }

    @DeleteMapping("/courses/{courseId}/occurrences/{sessionId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void cancelOccurrence(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId,
                                 @PathVariable long courseId, @PathVariable long sessionId) {
        service.cancelOccurrence(userId(me), orgId, courseId, sessionId);
    }

    // ---- 경고 (PT-146) ----

    /** 담당 선생님이 없어 열리지 않은 회차가 곧 취소될 강좌들 (없으면 빈 배열). */
    @GetMapping("/alerts")
    public List<OrgAlert> alerts(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId) {
        return service.alerts(userId(me), orgId);
    }

    // ---- 감사 기록 ----

    @GetMapping("/audit")
    public AuditPage audit(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId,
                           @RequestParam(required = false) Long before) {
        return service.audit(userId(me), orgId, before);
    }

    private static long userId(OAuth2User me) {
        return Long.parseLong(me.getName());
    }
}
