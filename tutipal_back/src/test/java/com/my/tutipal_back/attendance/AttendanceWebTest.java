package com.my.tutipal_back.attendance;

import static com.my.tutipal_back.learning.conversation.ConversationTestSupport.login;
import static com.my.tutipal_back.learning.conversation.ConversationTestSupport.logout;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;

import com.my.tutipal_back.attendance.AttendanceDtos.AttendeeResponse;
import com.my.tutipal_back.attendance.AttendanceDtos.MyAttendanceResponse;
import com.my.tutipal_back.attendance.AttendanceDtos.SessionAttendanceResponse;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.learning.conversation.ConversationTestSupport;

/** PT-135 over HTTP: teacher roster 200, student 403, non-participant 404, own history. */
class AttendanceWebTest {

    private static final long USER = 2L;
    private static final Instant START = Instant.parse("2026-11-30T01:00:00Z");

    private final AttendanceService service = mock(AttendanceService.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        login(USER);
        mvc = ConversationTestSupport.mvc(new AttendanceController(service));
    }

    @AfterEach
    void tearDown() {
        logout();
    }

    @Test
    void teacherGetsTheRoster() throws Exception {
        when(service.roster(USER, 10L)).thenReturn(new SessionAttendanceResponse(10L, START, null, 10, List.of(
                new AttendeeResponse(3L, "가영", AttendanceStatus.ABSENT, null, null, 0, false, true))));

        mvc.perform(get("/api/sessions/10/attendance"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lateAfterMinutes").value(10))
                .andExpect(jsonPath("$.students[0].status").value("ABSENT"))
                .andExpect(jsonPath("$.students[0].name").value("가영"));
    }

    @Test
    void studentOfTheClassIs403() throws Exception {
        when(service.roster(USER, 10L)).thenThrow(new ApiException(HttpStatus.FORBIDDEN, "이 방의 선생님만 할 수 있어요"));

        mvc.perform(get("/api/sessions/10/attendance")).andExpect(status().isForbidden());
    }

    @Test
    void nonParticipantIs404() throws Exception {
        when(service.roster(USER, 10L)).thenThrow(new ApiException(HttpStatus.NOT_FOUND, "방을 찾을 수 없어요"));

        mvc.perform(get("/api/sessions/10/attendance")).andExpect(status().isNotFound());
    }

    @Test
    void studentGetsOwnHistory() throws Exception {
        when(service.history(USER)).thenReturn(List.of(
                new MyAttendanceResponse(10L, "3주차", START, null, AttendanceStatus.LATE, START.plusSeconds(700), 5)));

        mvc.perform(get("/api/users/me/attendance"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].sessionId").value(10))
                .andExpect(jsonPath("$[0].status").value("LATE"))
                .andExpect(jsonPath("$[0].dwellMinutes").value(5));
    }
}
