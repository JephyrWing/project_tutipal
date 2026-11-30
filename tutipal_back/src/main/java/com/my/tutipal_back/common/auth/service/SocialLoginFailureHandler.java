package com.my.tutipal_back.common.auth.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.security.web.authentication.SimpleUrlAuthenticationFailureHandler;

/**
 * 소셜 로그인 실패. PT-104: 정지된 계정(account_suspended)은 다른 로그인 경로와 같은 403 {status, message, code} 로 알린다
 * (앱 로그인은 시스템 브라우저에서 이 응답을 본다). 그 밖의 실패는 Spring Security 기본 처리(/login?error)를 그대로 쓴다.
 */
public class SocialLoginFailureHandler implements AuthenticationFailureHandler {

    static final String SUSPENDED = "account_suspended";

    private final AuthenticationFailureHandler fallback = new SimpleUrlAuthenticationFailureHandler("/login?error");

    @Override
    public void onAuthenticationFailure(HttpServletRequest request, HttpServletResponse response,
                                        AuthenticationException exception) throws IOException, ServletException {
        if (exception instanceof OAuth2AuthenticationException oauth && SUSPENDED.equals(oauth.getError().getErrorCode())) {
            writeSuspended(response);
            return;
        }
        fallback.onAuthenticationFailure(request, response, exception);
    }

    /** 403 {status, message, code: ACCOUNT_SUSPENDED} (SessionLogin.suspended 와 같은 본문). */
    static void writeSuspended(HttpServletResponse response) throws IOException {
        var body = SessionLogin.suspended();
        response.setStatus(body.getStatus().value());
        response.setContentType("application/json;charset=UTF-8");
        response.getOutputStream().write(("{\"status\":" + body.getStatus().value() + ",\"message\":\"" + body.getMessage()
                + "\",\"code\":\"" + body.getCode() + "\"}").getBytes(StandardCharsets.UTF_8));
    }
}
