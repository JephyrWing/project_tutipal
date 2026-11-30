package com.my.tutipal_back.org;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import jakarta.servlet.Filter;
import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import com.my.tutipal_back.common.auth.service.AppLoginSuccessHandler;
import com.my.tutipal_back.common.config.SecurityConfig;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.common.exception.GlobalExceptionHandler;
import com.my.tutipal_back.org.OrgDtos.ClaimResult;
import com.my.tutipal_back.users.entity.Role;
import com.my.tutipal_back.users.entity.User;
import com.my.tutipal_back.users.service.SocialOAuth2UserService;

/**
 * PT-134 over the real SecurityConfig filter chain (no DB): /api/orgs/** needs a login (401), /api/admin/orgs/** needs
 * ROLE_ADMIN before the controller (403), cross-org 403 from OrgAccess reaches the client, the principal is always the
 * logged-in account, invalid bodies never reach the services, and the claim limit answers 429 + Retry-After.
 */
@SpringJUnitWebConfig(OrgWebSecurityTest.Config.class)
class OrgWebSecurityTest {

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @Import({SecurityConfig.class, GlobalExceptionHandler.class, SystemOrgController.class, OrgAdminController.class,
            OrgMembershipController.class})
    static class Config {
        @Bean SystemOrgService systemOrgService() { return mock(SystemOrgService.class); }
        @Bean OrgRosterService orgRosterService() { return mock(OrgRosterService.class); }
        @Bean OrgClaimService orgClaimService() { return mock(OrgClaimService.class); }
        @Bean OrgMembershipService orgMembershipService() { return mock(OrgMembershipService.class); }
        @Bean SocialOAuth2UserService oauth() { return mock(SocialOAuth2UserService.class); }
        @Bean AppLoginSuccessHandler loginSuccess() { return mock(AppLoginSuccessHandler.class); }
    }

    @Autowired WebApplicationContext context;
    @Autowired SystemOrgService system;
    @Autowired OrgRosterService roster;
    @Autowired OrgClaimService claims;
    @Autowired OrgMembershipService membership;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        reset(system, roster, claims, membership);
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
    }

    /** CookieCsrfTokenRepository + plain request handler: the same value in the cookie and the header passes. */
    private static RequestPostProcessor csrf() {
        return request -> {
            request.setCookies(new Cookie("XSRF-TOKEN", "test-csrf"));
            request.addHeader("X-XSRF-TOKEN", "test-csrf");
            return request;
        };
    }

    private static MockHttpSession login(long id, Role role) {
        User user = new User("google", "org-" + id, "사용자");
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
    void anonymousIsRejectedBeforeAnyService() throws Exception {
        mvc.perform(get("/api/orgs/me")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/orgs/1/admin/members")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/orgs/claim").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"code\":\"ABCD-EFGH-JKMN\"}")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/orgs")).andExpect(status().isUnauthorized());
        verifyNoInteractions(system, roster, claims, membership);
    }

    @Test
    void ordinaryUserCannotReachSystemOrgAdministration() throws Exception {
        mvc.perform(get("/api/admin/orgs").session(login(7L, Role.USER))).andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/orgs").with(csrf()).session(login(7L, Role.USER))
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"학원\"}"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(system);
    }

    @Test
    void systemAdminReachesTheServiceAsThemselves() throws Exception {
        when(system.orgs(1L)).thenReturn(List.of());
        mvc.perform(get("/api/admin/orgs").session(login(1L, Role.ADMIN))).andExpect(status().isOk());
        verify(system).orgs(1L);
    }

    @Test
    void crossOrgForbiddenFromOrgAccessReachesTheClient() throws Exception {
        when(roster.members(7L, 2L, null, null))
                .thenThrow(new ApiException(HttpStatus.FORBIDDEN, "이 기관의 관리자만 할 수 있어요"));
        mvc.perform(get("/api/orgs/2/admin/members").session(login(7L, Role.USER)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("이 기관의 관리자만 할 수 있어요"));
        // even a system ADMIN goes through OrgAccess for an org's admin API
        when(roster.members(1L, 2L, null, null))
                .thenThrow(new ApiException(HttpStatus.FORBIDDEN, "이 기관의 관리자만 할 수 있어요"));
        mvc.perform(get("/api/orgs/2/admin/members").session(login(1L, Role.ADMIN)))
                .andExpect(status().isForbidden());
    }

    @Test
    void alertsAnswerTheExactShapeAndCrossOrgIsForbidden() throws Exception {
        Instant since = Instant.parse("2026-11-28T18:00:00Z");
        when(roster.alerts(7L, 1L)).thenReturn(List.of(new OrgDtos.OrgAlert(
                OrgDtos.OrgAlertType.COURSE_TEACHER_MISSING, 5L, "수학 A", since, since.plus(Duration.ofDays(3)), 2,
                Instant.parse("2026-12-01T10:00:00Z"))));
        mvc.perform(get("/api/orgs/1/admin/alerts").session(login(7L, Role.USER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].type").value("COURSE_TEACHER_MISSING"))
                .andExpect(jsonPath("$[0].courseId").value(5))
                .andExpect(jsonPath("$[0].courseTitle").value("수학 A"))
                .andExpect(jsonPath("$[0].missingSince").value("2026-11-28T18:00:00Z"))
                .andExpect(jsonPath("$[0].deleteAt").value("2026-12-01T18:00:00Z"))
                .andExpect(jsonPath("$[0].affectedOccurrences").value(2))
                .andExpect(jsonPath("$[0].nextOccurrenceAt").value("2026-12-01T10:00:00Z"));
        when(roster.alerts(7L, 2L)).thenThrow(new ApiException(HttpStatus.FORBIDDEN, "이 기관의 관리자만 할 수 있어요"));
        mvc.perform(get("/api/orgs/2/admin/alerts").session(login(7L, Role.USER))).andExpect(status().isForbidden());
        mvc.perform(get("/api/orgs/1/admin/alerts")).andExpect(status().isUnauthorized());
    }

    @Test
    void myOrgsCarriesTheAlertCount() throws Exception {
        when(membership.me(7L)).thenReturn(new OrgDtos.MyOrgs(List.of(new OrgDtos.MyOrg(1L, "학원",
                List.of(OrgRole.ORG_ADMIN), 3)), List.of()));
        mvc.perform(get("/api/orgs/me").session(login(7L, Role.USER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orgs[0].alertCount").value(3));
    }

    @Test
    void writesNeedCsrf() throws Exception {
        mvc.perform(delete("/api/orgs/1/admin/members/3").session(login(7L, Role.USER)))
                .andExpect(status().isForbidden());
        verifyNoInteractions(roster);
        mvc.perform(delete("/api/orgs/1/admin/members/3").with(csrf()).session(login(7L, Role.USER)))
                .andExpect(status().isNoContent());
        verify(roster).removeMember(7L, 1L, 3L);
    }

    @Test
    void invalidBodiesNeverReachTheServices() throws Exception {
        MockHttpSession session = login(7L, Role.USER);
        for (String body : List.of("{}", "{\"code\":\"\"}", "{\"code\":\"" + "A".repeat(41) + "\"}")) {
            mvc.perform(post("/api/orgs/claim").with(csrf()).session(session).contentType(MediaType.APPLICATION_JSON)
                    .content(body)).andExpect(status().isBadRequest());
        }
        mvc.perform(post("/api/orgs/1/admin/members").with(csrf()).session(session)
                .contentType(MediaType.APPLICATION_JSON).content("{\"displayName\":\"학생\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/orgs/1/admin/courses/5/occurrences").with(csrf()).session(session)
                .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(claims, roster);
    }

    @Test
    void claimUsesTheLoggedInAccountAndTheLimitAnswers429WithRetryAfter() throws Exception {
        when(claims.claim(7L, "ABCD-EFGH-JKMN"))
                .thenReturn(new ClaimResult(1L, "학원", OrgRole.ORG_STUDENT, "학생"));
        mvc.perform(post("/api/orgs/claim?userId=99").with(csrf()).session(login(7L, Role.USER))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"ABCD-EFGH-JKMN\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orgRole").value("ORG_STUDENT"));

        when(claims.claim(eq(7L), anyString()))
                .thenThrow(new ClaimAttemptLimiter.RetryLater(Duration.ofSeconds(42)));
        mvc.perform(post("/api/orgs/claim").with(csrf()).session(login(7L, Role.USER))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"ZZZZ-ZZZZ-ZZZZ\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "42"));
    }

    @Test
    void myOrgsIsForTheLoggedInAccount() throws Exception {
        when(membership.me(anyLong())).thenReturn(new OrgDtos.MyOrgs(List.of(), List.of()));
        mvc.perform(get("/api/orgs/me").session(login(7L, Role.USER))).andExpect(status().isOk());
        verify(membership).me(7L);
        verifyNoInteractions(roster);
    }
}
