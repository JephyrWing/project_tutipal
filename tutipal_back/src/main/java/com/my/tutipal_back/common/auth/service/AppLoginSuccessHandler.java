package com.my.tutipal_back.common.auth.service;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.stereotype.Component;

import com.my.tutipal_back.common.auth.controller.AppLoginController;
import com.my.tutipal_back.users.repository.AccountLocks;

/**
 * 소셜 로그인 성공 뒤: 앱에서 시작한 로그인이면 1회용 코드를 만들어 앱으로 돌려보내고,
 * 브라우저 쪽 로그인은 버린다 (앱을 위해 연 브라우저에 로그인이 남지 않게). 아니면 웹 첫 화면으로.
 * <p>웹 첫 화면 쪽은 이미 저장된 브라우저 로그인을 그대로 쓰므로, 계정별 잠금 안에서 탈퇴 · 정지(PT-104)를 다시 확인한다.
 * 정지가 먼저 커밋됐으면 여기서 세션을 끊고, 나중에 커밋되면 정지 쪽 무효화가 이 세션을 끊는다 (SessionLogin 과 같은 순서).
 * 앱 쪽은 코드 교환(SessionLogin)이 같은 확인을 한다.
 */
@Component
public class AppLoginSuccessHandler implements AuthenticationSuccessHandler {

    private final AppLoginService appLogin;
    private final ActiveSessions activeSessions;
    private final AccountLocks accounts;

    public AppLoginSuccessHandler(AppLoginService appLogin, ActiveSessions activeSessions, AccountLocks accounts) {
        this.appLogin = appLogin;
        this.activeSessions = activeSessions;
        this.accounts = accounts;
    }

    @Override
    public void onAuthenticationSuccess(HttpServletRequest request, HttpServletResponse response,
                                        Authentication authentication) throws IOException {
        HttpSession session = request.getSession(false);
        Object challenge = session == null ? null : session.getAttribute(AppLoginController.SESSION_CHALLENGE);
        if (!(challenge instanceof String c) || !AppLoginService.validChallenge(c)) {
            Long userId = Long.valueOf(authentication.getName());
            AtomicBoolean allowed = new AtomicBoolean(true);
            AtomicBoolean suspended = new AtomicBoolean(false);
            activeSessions.exclusiveForUser(userId, () -> {
                String role = accounts.currentRole(userId).map(value -> "ROLE_" + value.name()).orElse(null);
                boolean sameRole = role != null && authentication.getAuthorities().stream()
                        .anyMatch(authority -> role.equals(authority.getAuthority()));
                // 역할이 그사이 바뀌었으면(PT-121) 이전 역할의 브라우저 로그인을 남기지 않는다 (다시 로그인하면 새 역할)
                suspended.set(accounts.isSuspended(userId));
                if (!accounts.isActive(userId) || suspended.get() || !sameRole) {
                    allowed.set(false);
                    invalidate(session);
                }
            });
            if (!allowed.get()) {
                SecurityContextHolder.clearContext();
                if (suspended.get()) {
                    SocialLoginFailureHandler.writeSuspended(response);
                } else {
                    response.sendError(HttpServletResponse.SC_FORBIDDEN);
                }
                return;
            }
            response.sendRedirect("/");
            return;
        }
        String code = appLogin.issue(Long.valueOf(authentication.getName()), c);
        session.invalidate();
        SecurityContextHolder.clearContext();
        response.sendRedirect("/auth/app/done?code=" + code);
    }

    private static void invalidate(HttpSession session) {
        if (session == null) return;
        try {
            session.invalidate();
        } catch (IllegalStateException alreadyInvalidated) {
            // 정지 · 탈퇴 처리가 이미 끊었다.
        }
    }
}
