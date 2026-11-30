package com.my.tutipal_back.common.auth.service;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.stereotype.Component;

import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.users.entity.Role;
import com.my.tutipal_back.users.entity.User;
import com.my.tutipal_back.users.repository.AccountLocks;
import com.my.tutipal_back.users.service.SocialOAuth2UserService;

/**
 * 소셜 로그인 화면을 거치지 않고 세션 쿠키 로그인을 만든다 (앱 딥링크 교환 · 개발용 로그인).
 * 세션에 넣는 모양은 소셜 로그인과 같다 (principal.getName() == users.id).
 * 한 계정은 한 기기에서만 로그인한다: 새로 로그인하면 같은 계정의 다른 세션을 무효화한다.
 * <p>회원 탈퇴와의 경합 (Codex P1-2): 계정별 잠금(ActiveSessions.exclusiveForUser) 안에서 계정이 아직 활성인지 DB 로 다시
 * 확인한 뒤에만 인증을 저장한다. 탈퇴는 커밋 뒤 같은 잠금 안에서 세션을 무효화하므로
 * <ul>
 *   <li>로그인이 먼저 잠금 → 세션 저장 → 탈퇴 커밋 뒤 무효화가 그 세션도 끊는다</li>
 *   <li>탈퇴(커밋 완료)의 무효화가 먼저 잠금 → 로그인은 재확인에서 401</li>
 *   <li>탈퇴가 아직 커밋 전 → 로그인 세션이 저장되지만 커밋 뒤 무효화가 끊는다</li>
 * </ul>
 * 관리자 정지(PT-104)도 같은 방식이다: 정지는 커밋 뒤 같은 잠금 안에서 세션을 무효화하고, 로그인은 잠금 안에서 정지 여부를 다시 본다 (403).
 */
@Component
public class SessionLogin {

    private final HttpSessionSecurityContextRepository contextRepository = new HttpSessionSecurityContextRepository();
    private final ActiveSessions activeSessions;
    private final AccountLocks accounts;

    public SessionLogin(ActiveSessions activeSessions, AccountLocks accounts) {
        this.activeSessions = activeSessions;
        this.accounts = accounts;
    }

    public void login(User user, HttpServletRequest request, HttpServletResponse response) {
        request.getSession(true);
        request.changeSessionId();   // 로그인 전 세션 번호를 재사용하지 않게 (세션 고정 방지)
        // 한 계정당 기기 1대: 새 로그인이 이기고 먼저 로그인한 기기의 세션은 끊는다 (PT-13, 2026-11-26).
        // 인증 저장과 다른 세션 무효화를 계정별 잠금 안에서 함께 해야 동시 로그인 두 건이 서로를 끊지 않는다.
        activeSessions.exclusiveForUser(user.getId(), () -> {
            if (!accounts.isActive(user.getId())) {
                throw new ApiException(HttpStatus.UNAUTHORIZED, "탈퇴했거나 없는 계정이에요");
            }
            if (accounts.isSuspended(user.getId())) {
                throw suspended();
            }
            // 역할도 잠금 안에서 DB 값을 다시 읽는다: 관리자 회수 · 지정(PT-121)이 앞서 커밋되고 세션 정리까지 끝났어도
            // 이전 역할로 새 세션을 만들지 않게.
            Role role = accounts.currentRole(user.getId()).orElse(user.getRole());
            OAuth2User principal = SocialOAuth2UserService.principalOf(user.getId(), role);
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                    principal, null, principal.getAuthorities()));
            SecurityContextHolder.setContext(context);
            contextRepository.saveContext(context, request, response);
            activeSessions.invalidateUserExcept(user.getId(), request.getSession());
        });
    }

    /** 정지된 계정의 로그인 거절 (앱 교환 · 개발용 로그인 · 소셜 로그인 성공 처리 공통). */
    public static ApiException suspended() {
        return new ApiException(HttpStatus.FORBIDDEN, "이용이 정지된 계정이에요. 관리자에게 문의해 주세요", "ACCOUNT_SUSPENDED");
    }
}
