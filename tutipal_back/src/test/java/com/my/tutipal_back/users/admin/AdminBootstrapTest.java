package com.my.tutipal_back.users.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.my.tutipal_back.users.entity.User;
import com.my.tutipal_back.users.repository.UserRepository;

/** PT-121: env-listed accounts become ADMIN on login and startup, idempotently and with an audit row. */
class AdminBootstrapTest {

    private AdminUserRepository accounts;
    private UserRepository users;

    @BeforeEach
    void setup() {
        accounts = mock(AdminUserRepository.class);
        users = mock(UserRepository.class);
    }

    private AdminBootstrap bootstrap(String configured) {
        return new AdminBootstrap(configured, accounts, users);
    }

    private static User user(long id, String provider, String providerId) {
        User user = new User(provider, providerId, "운영자");
        ReflectionTestUtils.setField(user, "id", id);
        return user;
    }

    @Test
    void parsesCommaSeparatedEntriesAndIgnoresBlanks() {
        AdminBootstrap bootstrap = bootstrap(" google:1234 , ,kakao:99,google:1234");

        assertThat(bootstrap.size()).isEqualTo(2);
        assertThat(bootstrap.isListed("google", "1234")).isTrue();
        assertThat(bootstrap.isListed("kakao", "99")).isTrue();
        assertThat(bootstrap.isListed("naver", "1234")).isFalse();
        assertThat(bootstrap(null).size()).isZero();
        assertThat(bootstrap("  ").size()).isZero();
    }

    @Test
    void malformedEntriesStopStartupWithoutEchoingTheValue() {
        for (String bad : new String[] {"1234", "github:1", "google:", "google:a b", "google:1:2"}) {
            assertThatThrownBy(() -> bootstrap("kakao:1," + bad))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("2번째")
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain(bad));
        }
    }

    @Test
    void listedAccountIsPromotedOnceWithAnAuditRow() {
        AdminBootstrap bootstrap = bootstrap("google:1234");
        when(users.promoteToAdmin(5L)).thenReturn(1, 0);

        assertThat(bootstrap.promoteIfListed(user(5, "google", "1234"))).isTrue();
        assertThat(bootstrap.promoteIfListed(user(5, "google", "1234"))).as("already ADMIN").isFalse();

        verify(accounts).recordBootstrap(5L, AdminBootstrap.REASON);
    }

    @Test
    void unlistedOrWithdrawnAccountsAreNotTouched() {
        AdminBootstrap bootstrap = bootstrap("google:1234");

        assertThat(bootstrap.promoteIfListed(user(6, "google", "9999"))).isFalse();
        assertThat(bootstrap.promoteIfListed(user(7, "kakao", "1234"))).isFalse();
        assertThat(bootstrap.promoteIfListed(user(8, User.WITHDRAWN_PROVIDER, "1234"))).isFalse();
        verify(users, never()).promoteToAdmin(anyLong());
    }

    @Test
    void startupPromotesExistingListedAccountsOnly() {
        AdminBootstrap bootstrap = bootstrap("google:1234,kakao:55");
        when(users.findByProviderAndProviderId("google", "1234")).thenReturn(Optional.of(user(5, "google", "1234")));
        when(users.findByProviderAndProviderId("kakao", "55")).thenReturn(Optional.empty());
        when(users.promoteToAdmin(5L)).thenReturn(1);

        assertThat(bootstrap.promoteListed()).isEqualTo(1);
        verify(accounts).recordBootstrap(5L, AdminBootstrap.REASON);
    }
}
