package com.my.tutipal_back.attendance;

import java.time.LocalDate;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.my.tutipal_back.attendance.OrgAttendanceDtos.CourseAttendance;
import com.my.tutipal_back.attendance.OrgAttendanceDtos.OccurrenceAttendance;

/**
 * PT-147 attendance for the institution admin, under the org admin API prefix. The filter only checks the login
 * (/api/** authenticated); OrgAttendanceService checks ORG_ADMIN of that org (403) and the course / occurrence (404).
 */
@RestController
@RequestMapping("/api/orgs/{orgId}/admin/courses/{courseId}")
class OrgAttendanceController {

    private final OrgAttendanceService service;

    OrgAttendanceController(OrgAttendanceService service) {
        this.service = service;
    }

    /** One occurrence's roster (410 past retention). */
    @GetMapping("/occurrences/{sessionId}/attendance")
    OccurrenceAttendance occurrence(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId,
                                    @PathVariable long courseId, @PathVariable long sessionId) {
        return service.occurrence(userId(me), orgId, courseId, sessionId);
    }

    /** Per-occurrence counts of the course over a period (dates in the org's time zone, at most 366 days). */
    @GetMapping("/attendance")
    CourseAttendance course(@AuthenticationPrincipal OAuth2User me, @PathVariable long orgId,
                            @PathVariable long courseId,
                            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                            LocalDate from,
                            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                            LocalDate to) {
        return service.course(userId(me), orgId, courseId, from, to);
    }

    private static long userId(OAuth2User me) {
        return Long.parseLong(me.getName());
    }
}
