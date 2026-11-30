package com.my.tutipal_back.users.service;

import java.util.List;
import java.util.Map;

import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.userinfo.DefaultOAuth2UserService;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.stereotype.Service;

import com.my.tutipal_back.users.dto.SocialProfile;
import com.my.tutipal_back.users.entity.Role;
import com.my.tutipal_back.users.entity.User;

/**
 * 소셜 로그인 성공 → users 테이블에 저장 → 서블릿 세션에는 우리 DB id 와 역할만.
 * principal.getName() == 우리 users.id
 */
@Service
public class SocialOAuth2UserService extends DefaultOAuth2UserService {

    private final UserService userService;

    public SocialOAuth2UserService(UserService userService) {
        this.userService = userService;
    }

    @Override
    public OAuth2User loadUser(OAuth2UserRequest request) throws OAuth2AuthenticationException {
        OAuth2User social = super.loadUser(request);
        String provider = request.getClientRegistration().getRegistrationId();
        SocialProfile profile;
        try {
            profile = SocialProfile.of(provider, social.getAttributes());
        } catch (IllegalArgumentException e) {
            // 응답 모양이 이상하면 500 대신 로그인 실패로 처리
            throw new OAuth2AuthenticationException(new OAuth2Error("invalid_user_info"), e);
        }
        return login(profile);
    }

    /** 가입/재로그인 저장 뒤 세션 정보. PT-104: 정지 중에는 새 로그인을 만들지 않는다 (AppLoginSuccessHandler 가 잠금 안에서 한 번 더 확인). */
    OAuth2User login(SocialProfile profile) {
        User user = userService.upsert(profile);
        if (userService.isSuspended(user.getId())) {
            throw new OAuth2AuthenticationException(new OAuth2Error("account_suspended", "이용이 정지된 계정이에요", null));
        }
        return principalOf(user);
    }

    /** 세션에 넣는 로그인 정보: 우리 DB id 와 계정 역할만. (개발용 로그인도 같은 모양을 씀) */
    public static OAuth2User principalOf(User user) {
        return principalOf(user.getId(), user.getRole());
    }

    public static OAuth2User principalOf(Long userId, Role role) {
        return new DefaultOAuth2User(
                List.of(new SimpleGrantedAuthority("ROLE_" + role.name())),
                Map.of("id", String.valueOf(userId), "role", role.name()),
                "id");
    }
}
