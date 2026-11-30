package com.my.tutipal_back.users.admin;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import jakarta.servlet.Filter;
import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import com.my.tutipal_back.common.auth.controller.CsrfController;
import com.my.tutipal_back.common.auth.service.ActiveSessions;
import com.my.tutipal_back.common.auth.service.AppLoginSuccessHandler;
import com.my.tutipal_back.common.config.SecurityConfig;
import com.my.tutipal_back.common.exception.GlobalExceptionHandler;
import com.my.tutipal_back.users.admin.AdminUserDtos.ActionType;
import com.my.tutipal_back.users.admin.AdminUserDtos.Item;
import com.my.tutipal_back.users.entity.Role;
import com.my.tutipal_back.users.entity.User;
import com.my.tutipal_back.users.service.SocialOAuth2UserService;
import com.my.tutipal_back.users.service.UserService;

/** Real SecurityConfig filter chain + controller + service; only SQL and the user lookup are mocked. */
@SpringJUnitWebConfig(AdminUserWebTest.Config.class)
class AdminUserWebTest {

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @Import({SecurityConfig.class, CsrfController.class, GlobalExceptionHandler.class, AdminUserController.class,
            AdminUserService.class, ActiveSessions.class})
    static class Config {
        @Bean AdminUserRepository adminUserRepository() { return mock(AdminUserRepository.class); }
        @Bean UserService userService() { return mock(UserService.class); }
        @Bean SocialOAuth2UserService oauth() { return mock(SocialOAuth2UserService.class); }
        @Bean AppLoginSuccessHandler loginSuccess() { return mock(AppLoginSuccessHandler.class); }
    }

    @Autowired WebApplicationContext context;
    @Autowired AdminUserRepository repository;
    @Autowired UserService users;
    MockMvc mvc;

    @BeforeEach
    void setup() {
        reset(repository, users);
        when(users.getUser(1L)).thenReturn(user(1, Role.ADMIN));
        when(users.getUser(7L)).thenReturn(user(7, Role.USER));
        when(repository.lockForChange(anyLong(), anyLong())).thenReturn(List.of(
                new Item(1, "관리자", "google", Role.ADMIN, false, null, null, null, 0),
                new Item(7, "학생", "kakao", Role.USER, false, null, null, null, 2)));
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
    }

    private static User user(long id, Role role) {
        User user = new User("google", "g-" + id, "사용자" + id);
        ReflectionTestUtils.setField(user, "id", id);
        ReflectionTestUtils.setField(user, "role", role);
        return user;
    }

    private static MockHttpSession login(long id, Role role) {
        var principal = SocialOAuth2UserService.principalOf(user(id, role));
        var auth = UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities());
        var session = new MockHttpSession();
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, new SecurityContextImpl(auth));
        return session;
    }

    private MockHttpServletRequestBuilder withCsrf(MockHttpServletRequestBuilder request, MockHttpSession session)
            throws Exception {
        Cookie token = mvc.perform(get("/api/auth/csrf").session(session)).andReturn().getResponse().getCookie("XSRF-TOKEN");
        return request.session(session).cookie(token).header("X-XSRF-TOKEN", token.getValue());
    }

    @Test
    void anonymousIs401AndOrdinaryUserIs403() throws Exception {
        mvc.perform(get("/api/admin/users")).andExpect(status().isUnauthorized());
        MockHttpSession student = login(7, Role.USER);
        mvc.perform(get("/api/admin/users").session(student)).andExpect(status().isForbidden());
        mvc.perform(withCsrf(put("/api/admin/users/7/suspension"), student).contentType("application/json")
                .content("{\"suspended\":true,\"version\":2,\"reason\":\"거절\"}")).andExpect(status().isForbidden());
        verify(repository, never()).list(any(), any(), anyInt());
        verify(repository, never()).suspend(anyLong(), anyLong(), any(), any(), any());
    }

    @Test
    void adminListsUsersWithoutProviderIds() throws Exception {
        when(repository.list(any(), any(), anyInt())).thenReturn(List.of(
                new Item(7, "학생", "kakao", Role.USER, false, null, null, null, 2)));

        mvc.perform(get("/api/admin/users").param("q", "학").session(login(1, Role.ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(7))
                .andExpect(jsonPath("$.items[0].suspended").value(false))
                .andExpect(jsonPath("$.items[0].version").value(2))
                .andExpect(jsonPath("$.items[0].providerId").doesNotExist())
                .andExpect(jsonPath("$.nextBefore").isEmpty());
        verify(repository).list("%학%", null, 31);
    }

    @Test
    void suspensionNeedsCsrfAndAReasonAndAnswers204() throws Exception {
        MockHttpSession admin = login(1, Role.ADMIN);
        String body = "{\"suspended\":true,\"version\":2,\"reason\":\"신고 확인\",\"until\":\"2099-01-01T00:00:00Z\"}";

        mvc.perform(put("/api/admin/users/7/suspension").session(admin).contentType("application/json").content(body))
                .andExpect(status().isForbidden());
        mvc.perform(withCsrf(put("/api/admin/users/7/suspension"), admin).contentType("application/json")
                .content("{\"suspended\":true,\"version\":2}")).andExpect(status().isBadRequest());
        mvc.perform(withCsrf(put("/api/admin/users/7/suspension"), admin).contentType("application/json").content(body))
                .andExpect(status().isNoContent());

        verify(repository).record(eq(7L), eq(1L), eq(3L), eq(ActionType.SUSPEND), eq("신고 확인"), any(), any());
    }

    @Test
    void staleVersionIs409AndRoleChangeIs204() throws Exception {
        MockHttpSession admin = login(1, Role.ADMIN);

        mvc.perform(withCsrf(put("/api/admin/users/7/role"), admin).contentType("application/json")
                .content("{\"role\":\"ADMIN\",\"version\":1,\"reason\":\"지정\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.message").exists());
        mvc.perform(withCsrf(put("/api/admin/users/7/role"), admin).contentType("application/json")
                .content("{\"role\":\"ADMIN\",\"version\":2,\"reason\":\"지정\"}"))
                .andExpect(status().isNoContent());
        mvc.perform(withCsrf(put("/api/admin/users/7/role"), admin).contentType("application/json")
                .content("{\"role\":\"OWNER\",\"version\":2,\"reason\":\"지정\"}"))
                .andExpect(status().isBadRequest());

        verify(repository).setRole(eq(7L), eq(3L), eq(Role.ADMIN), any());
    }

    @Test
    void historyIsAdminOnly() throws Exception {
        when(repository.find(7L)).thenReturn(java.util.Optional.of(
                new Item(7, "학생", "kakao", Role.USER, false, null, null, null, 2)));
        when(repository.history(7L, 20)).thenReturn(List.of());

        mvc.perform(get("/api/admin/users/7/history").session(login(1, Role.ADMIN))).andExpect(status().isOk());
        mvc.perform(get("/api/admin/users/7/history").session(login(7, Role.USER))).andExpect(status().isForbidden());
    }
}
