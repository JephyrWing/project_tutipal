package com.my.tutipal_back.users.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.test.util.ReflectionTestUtils;

import com.my.tutipal_back.users.admin.AdminBootstrap;
import com.my.tutipal_back.users.dto.SocialProfile;
import com.my.tutipal_back.users.entity.Role;
import com.my.tutipal_back.users.entity.User;
import com.my.tutipal_back.users.repository.AccountLocks;
import com.my.tutipal_back.users.repository.UserRepository;

/** PT-121 bootstrap on login (session gets the new role) and PT-104 refusal of suspended social logins. */
class UserServiceAccountStatusTest {

    private UserRepository repository;
    private AccountLocks locks;
    private AdminBootstrap bootstrap;
    private UserService service;
    private User stored;

    @BeforeEach
    void setup() {
        repository = mock(UserRepository.class);
        locks = mock(AccountLocks.class);
        bootstrap = mock(AdminBootstrap.class);
        service = new UserService(repository, locks, bootstrap);
        stored = new User("google", "1234", "운영자");
        ReflectionTestUtils.setField(stored, "id", 5L);
        when(repository.findByProviderAndProviderId("google", "1234")).thenReturn(Optional.of(stored));
    }

    @Test
    void promotedAccountIsReadAgainSoTheLoginCarriesAdmin() {
        User reloaded = new User("google", "1234", "운영자");
        ReflectionTestUtils.setField(reloaded, "id", 5L);
        ReflectionTestUtils.setField(reloaded, "role", Role.ADMIN);
        when(bootstrap.promoteIfListed(stored)).thenReturn(true);
        when(repository.findById(5L)).thenReturn(Optional.of(reloaded));

        User user = service.upsert(new SocialProfile("google", "1234", "운영자"));

        assertThat(user.getRole()).isEqualTo(Role.ADMIN);
        OAuth2User principal = SocialOAuth2UserService.principalOf(user);
        assertThat(principal.getAuthorities()).extracting(Object::toString).containsExactly("ROLE_ADMIN");
    }

    @Test
    void unlistedAccountIsReturnedAsIs() {
        when(bootstrap.promoteIfListed(any())).thenReturn(false);

        assertThat(service.upsert(new SocialProfile("google", "1234", "운영자"))).isSameAs(stored);
        verify(repository, never()).findById(any());
    }

    @Test
    void suspendedAccountCannotFinishASocialLogin() {
        SocialOAuth2UserService oauth = new SocialOAuth2UserService(service);
        when(locks.isSuspended(5L)).thenReturn(true);

        assertThatThrownBy(() -> oauth.login(new SocialProfile("google", "1234", "운영자")))
                .isInstanceOfSatisfying(OAuth2AuthenticationException.class,
                        e -> assertThat(e.getError().getErrorCode()).isEqualTo("account_suspended"));

        when(locks.isSuspended(5L)).thenReturn(false);
        assertThat(oauth.login(new SocialProfile("google", "1234", "운영자")).getAttributes())
                .isEqualTo(Map.of("id", "5", "role", "USER"));
    }
}
