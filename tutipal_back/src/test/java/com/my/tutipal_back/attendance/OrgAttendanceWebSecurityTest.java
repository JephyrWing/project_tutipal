package com.my.tutipal_back.attendance;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import jakarta.servlet.Filter;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import com.my.tutipal_back.attendance.OrgAttendanceDtos.AttendanceCounts;
import com.my.tutipal_back.attendance.OrgAttendanceDtos.CourseAttendance;
import com.my.tutipal_back.attendance.OrgAttendanceDtos.OccurrenceAttendance;
import com.my.tutipal_back.attendance.OrgAttendanceDtos.OccurrenceSummary;
import com.my.tutipal_back.attendance.OrgAttendanceDtos.OrgAttendee;
import com.my.tutipal_back.common.auth.service.AppLoginSuccessHandler;
import com.my.tutipal_back.common.config.SecurityConfig;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.common.exception.GlobalExceptionHandler;
import com.my.tutipal_back.sessions.entity.SessionStatus;
import com.my.tutipal_back.users.entity.Role;
import com.my.tutipal_back.users.entity.User;
import com.my.tutipal_back.users.service.SocialOAuth2UserService;

/**
 * PT-147 over the real SecurityConfig filter chain (no DB): login required (401), the 403 / 404 / 410 of the service
 * reach the client, the principal is always the logged-in account, bad dates never reach the service, and the JSON
 * carries attendance only (no live presence).
 */
@SpringJUnitWebConfig(OrgAttendanceWebSecurityTest.Config.class)
class OrgAttendanceWebSecurityTest {

    private static final String OCCURRENCE = "/api/orgs/2/admin/courses/5/occurrences/9/attendance";
    private static final String COURSE = "/api/orgs/2/admin/courses/5/attendance";

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @Import({SecurityConfig.class, GlobalExceptionHandler.class, OrgAttendanceController.class})
    static class Config {
        @Bean OrgAttendanceService orgAttendanceService() { return mock(OrgAttendanceService.class); }
        @Bean SocialOAuth2UserService oauth() { return mock(SocialOAuth2UserService.class); }
        @Bean AppLoginSuccessHandler loginSuccess() { return mock(AppLoginSuccessHandler.class); }
    }

    @Autowired WebApplicationContext context;
    @Autowired OrgAttendanceService service;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        reset(service);
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
    }

    private static MockHttpSession login(long id, Role role) {
        User user = new User("google", "org-attendance-" + id, "사용자");
        ReflectionTestUtils.setField(user, "id", id);
        ReflectionTestUtils.setField(user, "role", role);
        var principal = SocialOAuth2UserService.principalOf(user);
        var auth = UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities());
        var session = new MockHttpSession();
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                new SecurityContextImpl(auth));
        return session;
    }

    @Test
    void anonymousIsRejectedBeforeTheService() throws Exception {
        mvc.perform(get(OCCURRENCE)).andExpect(status().isUnauthorized());
        mvc.perform(get(COURSE)).andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }

    @Test
    void notAnOrgAdminGets403EvenAsSystemAdmin() throws Exception {
        ApiException forbidden = new ApiException(HttpStatus.FORBIDDEN, "이 기관의 관리자만 할 수 있어요");
        when(service.occurrence(7L, 2L, 5L, 9L)).thenThrow(forbidden);
        when(service.course(1L, 2L, 5L, null, null)).thenThrow(forbidden);

        mvc.perform(get(OCCURRENCE).session(login(7L, Role.USER)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("이 기관의 관리자만 할 수 있어요"));
        mvc.perform(get(COURSE).session(login(1L, Role.ADMIN))).andExpect(status().isForbidden());
    }

    @Test
    void notFoundAndExpiredReachTheClient() throws Exception {
        when(service.occurrence(7L, 2L, 5L, 9L)).thenThrow(new ApiException(HttpStatus.NOT_FOUND, "회차를 찾을 수 없어요"));
        mvc.perform(get(OCCURRENCE).session(login(7L, Role.USER))).andExpect(status().isNotFound());

        reset(service);
        when(service.occurrence(7L, 2L, 5L, 9L)).thenThrow(new ApiException(HttpStatus.GONE, "출석 기록 보관 기간이 지났어요"));
        mvc.perform(get(OCCURRENCE).session(login(7L, Role.USER))).andExpect(status().isGone());
    }

    @Test
    void occurrenceUsesTheLoggedInAccountAndHasNoPresence() throws Exception {
        Instant start = Instant.parse("2026-11-30T01:00:00Z");
        when(service.occurrence(7L, 2L, 5L, 9L)).thenReturn(new OccurrenceAttendance(9L, 5L, SessionStatus.ENDED,
                start, start.plusSeconds(3000), start, start.plusSeconds(3000), true, 10,
                new AttendanceCounts(1, 0, 0, 1),
                List.of(new OrgAttendee(3L, 30L, "김가영", AttendanceStatus.PRESENT, start, 50, true))));

        mvc.perform(get(OCCURRENCE + "?actorId=99").session(login(7L, Role.USER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.counts.present").value(1))
                .andExpect(jsonPath("$.counts.total").value(1))
                .andExpect(jsonPath("$.status").value("ENDED"))
                .andExpect(jsonPath("$.held").value(true))
                .andExpect(jsonPath("$.students[0].memberId").value(30))
                .andExpect(jsonPath("$.students[0].displayName").value("김가영"))
                .andExpect(jsonPath("$.students[0].inClass").doesNotExist())
                .andExpect(jsonPath("$.counts.rate").doesNotExist());
        verify(service).occurrence(7L, 2L, 5L, 9L);
    }

    @Test
    void courseOverviewPassesDatesAndRejectsBadOnes() throws Exception {
        LocalDate from = LocalDate.of(2026, 11, 1);
        LocalDate to = LocalDate.of(2026, 11, 30);
        when(service.course(7L, 2L, 5L, from, to)).thenReturn(new CourseAttendance(5L, from, to, "Asia/Seoul", 10,
                List.of(new OccurrenceSummary(9L, SessionStatus.ENDED, null, null, null, null, true, false,
                        new AttendanceCounts(3, 1, 0, 4), 1.0)), false));

        mvc.perform(get(COURSE + "?from=2026-11-01&to=2026-11-30").session(login(7L, Role.USER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.from").value("2026-11-01"))
                .andExpect(jsonPath("$.occurrences[0].rate").value(1.0))
                .andExpect(jsonPath("$.occurrences[0].counts.late").value(1))
                .andExpect(jsonPath("$.truncated").value(false));

        reset(service);
        mvc.perform(get(COURSE + "?from=not-a-date").session(login(7L, Role.USER)))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
        mvc.perform(get("/api/orgs/2/admin/courses/x/attendance").session(login(7L, Role.USER)))
                .andExpect(status().isBadRequest());
        verify(service, never()).course(anyLong(), anyLong(), anyLong(), any(), any());
    }
}
