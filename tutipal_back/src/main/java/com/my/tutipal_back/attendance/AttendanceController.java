package com.my.tutipal_back.attendance;

import java.util.List;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.my.tutipal_back.attendance.AttendanceDtos.MyAttendanceResponse;
import com.my.tutipal_back.attendance.AttendanceDtos.SessionAttendanceResponse;

/** PT-135 attendance. */
@RestController
@RequestMapping("/api")
class AttendanceController {

    private final AttendanceService service;

    AttendanceController(AttendanceService service) {
        this.service = service;
    }

    /** Teacher of the class only (non-participant 404, student 403, ended past retention 410). */
    @GetMapping("/sessions/{id}/attendance")
    SessionAttendanceResponse roster(@AuthenticationPrincipal OAuth2User me, @PathVariable Long id) {
        return service.roster(userId(me), id);
    }

    /** My own attendance, newest class first (at most 100). */
    @GetMapping("/users/me/attendance")
    List<MyAttendanceResponse> mine(@AuthenticationPrincipal OAuth2User me) {
        return service.history(userId(me));
    }

    private static Long userId(OAuth2User me) {
        return Long.valueOf(me.getName());
    }
}
