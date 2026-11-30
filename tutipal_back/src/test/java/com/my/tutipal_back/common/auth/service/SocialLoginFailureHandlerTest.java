package com.my.tutipal_back.common.auth.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;

/** PT-104: a suspended social login gets the same 403 ACCOUNT_SUSPENDED body as the other login paths. */
class SocialLoginFailureHandlerTest {

    private final SocialLoginFailureHandler handler = new SocialLoginFailureHandler();

    @Test
    void suspendedAccountGets403WithCode() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationFailure(new MockHttpServletRequest(), response,
                new OAuth2AuthenticationException(new OAuth2Error("account_suspended")));

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentAsString(StandardCharsets.UTF_8))
                .contains("\"code\":\"ACCOUNT_SUSPENDED\"").contains("이용이 정지된 계정");
    }

    @Test
    void otherFailuresKeepTheDefaultRedirect() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationFailure(new MockHttpServletRequest(), response,
                new OAuth2AuthenticationException(new OAuth2Error("invalid_user_info")));

        assertThat(response.getRedirectedUrl()).isEqualTo("/login?error");
    }
}
