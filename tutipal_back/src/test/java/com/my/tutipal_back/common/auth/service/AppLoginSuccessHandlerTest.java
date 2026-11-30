package com.my.tutipal_back.common.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.TestingAuthenticationToken;

import com.my.tutipal_back.users.entity.Role;
import com.my.tutipal_back.users.repository.AccountLocks;

/** PT-104: the web (non-app) branch keeps the saved browser login, so it re-checks suspension inside the account lock. */
class AppLoginSuccessHandlerTest {

    private final AccountLocks accounts = mock(AccountLocks.class);
    private final AppLoginSuccessHandler handler =
            new AppLoginSuccessHandler(new AppLoginService(), new ActiveSessions(), accounts);

    private static MockHttpServletRequest request(MockHttpSession session) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setSession(session);
        return request;
    }

    @Test
    void activeWebLoginGoesToTheFirstPage() throws Exception {
        when(accounts.isActive(anyLong())).thenReturn(true);
        when(accounts.currentRole(7L)).thenReturn(Optional.of(Role.USER));
        MockHttpSession session = new MockHttpSession();
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationSuccess(request(session), response, new TestingAuthenticationToken("7", null, "ROLE_USER"));

        assertThat(response.getRedirectedUrl()).isEqualTo("/");
        assertThat(session.isInvalid()).isFalse();
    }

    @Test
    void suspendedWebLoginIsEndedWith403() throws Exception {
        when(accounts.isActive(anyLong())).thenReturn(true);
        when(accounts.currentRole(7L)).thenReturn(Optional.of(Role.USER));
        when(accounts.isSuspended(7L)).thenReturn(true);
        MockHttpSession session = new MockHttpSession();
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationSuccess(request(session), response, new TestingAuthenticationToken("7", null, "ROLE_USER"));

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentAsString(StandardCharsets.UTF_8)).contains("\"code\":\"ACCOUNT_SUSPENDED\"");
        assertThat(response.getRedirectedUrl()).isNull();
        assertThat(session.isInvalid()).isTrue();
    }

    @Test
    void webLoginWhoseRoleChangedMeanwhileIsEnded() throws Exception {
        when(accounts.isActive(anyLong())).thenReturn(true);
        when(accounts.currentRole(7L)).thenReturn(Optional.of(Role.USER));   // ADMIN revoked after loadUser
        MockHttpSession session = new MockHttpSession();
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationSuccess(request(session), response, new TestingAuthenticationToken("7", null, "ROLE_ADMIN"));

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(session.isInvalid()).isTrue();
    }
}
