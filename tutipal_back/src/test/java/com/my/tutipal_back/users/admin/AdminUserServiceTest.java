package com.my.tutipal_back.users.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import jakarta.servlet.http.HttpSessionEvent;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.util.ReflectionTestUtils;

import com.my.tutipal_back.common.auth.service.ActiveSessions;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.users.admin.AdminUserDtos.ActionType;
import com.my.tutipal_back.users.admin.AdminUserDtos.Item;
import com.my.tutipal_back.users.admin.AdminUserDtos.RoleRequest;
import com.my.tutipal_back.users.admin.AdminUserDtos.SuspensionRequest;
import com.my.tutipal_back.users.entity.Role;
import com.my.tutipal_back.users.entity.User;
import com.my.tutipal_back.users.service.UserService;

/** PT-104 / PT-121 service rules with the repository mocked (SQL itself: AdminUsersPostgresTest). */
class AdminUserServiceTest {

    private static final long ADMIN = 1L;
    private static final long OTHER_ADMIN = 2L;
    private static final long TARGET = 7L;

    private AdminUserRepository repository;
    private UserService users;
    private ActiveSessions sessions;
    private AdminUserService service;
    private final List<Item> rows = new ArrayList<>();

    @BeforeEach
    void setup() {
        repository = mock(AdminUserRepository.class);
        users = mock(UserService.class);
        sessions = new ActiveSessions();
        service = new AdminUserService(repository, users, sessions);
        when(repository.lockForChange(anyLong(), anyLong())).thenAnswer(call -> List.copyOf(rows));
        when(users.getUser(ADMIN)).thenReturn(user(ADMIN, Role.ADMIN));
        when(users.getUser(TARGET)).thenReturn(user(TARGET, Role.USER));
        rows.add(item(ADMIN, Role.ADMIN, false, null, 0));
    }

    private static User user(long id, Role role) {
        User user = new User("google", "g-" + id, "사용자" + id);
        ReflectionTestUtils.setField(user, "id", id);
        ReflectionTestUtils.setField(user, "role", role);
        return user;
    }

    private static Item item(long id, Role role, boolean suspended, Instant until, long version) {
        return new Item(id, "사용자" + id, "google", role, suspended, suspended ? Instant.now() : null,
                until, suspended ? "사유" : null, version);
    }

    private MockHttpSession loggedIn(String id, long userId) {
        MockHttpSession session = new MockHttpSession(null, id);
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                new SecurityContextImpl(new TestingAuthenticationToken(String.valueOf(userId), null, "ROLE_USER")));
        sessions.sessionCreated(new HttpSessionEvent(session));
        return session;
    }

    private static void assertStatus(Runnable call, HttpStatus status) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.getStatus()).isEqualTo(status));
    }

    private static SuspensionRequest suspend(long version, Instant until) {
        return new SuspensionRequest(true, version, " 신고 확인 ", until);
    }

    // ------------------------------------------------------------------ access

    @Test
    void ordinaryUsersAreRefusedEverywhere() {
        rows.set(0, item(ADMIN, Role.USER, false, null, 0));
        when(users.getUser(ADMIN)).thenReturn(user(ADMIN, Role.USER));

        assertStatus(() -> service.list(ADMIN, null, null), HttpStatus.FORBIDDEN);
        assertStatus(() -> service.history(ADMIN, TARGET), HttpStatus.FORBIDDEN);
        rows.add(item(TARGET, Role.USER, false, null, 0));
        assertStatus(() -> service.setSuspension(ADMIN, TARGET, suspend(0, null)), HttpStatus.FORBIDDEN);
        assertStatus(() -> service.setRole(ADMIN, TARGET, new RoleRequest(Role.ADMIN, 0L, "지정")), HttpStatus.FORBIDDEN);
        verify(repository, never()).suspend(anyLong(), anyLong(), any(), any(), any());
        verify(repository, never()).setRole(anyLong(), anyLong(), any(), any());
    }

    @Test
    void missingOrWithdrawnTargetIs404() {
        when(repository.find(TARGET)).thenReturn(Optional.empty());

        assertStatus(() -> service.history(ADMIN, TARGET), HttpStatus.NOT_FOUND);
        assertStatus(() -> service.setSuspension(ADMIN, TARGET, suspend(0, null)), HttpStatus.NOT_FOUND);
        assertStatus(() -> service.setRole(ADMIN, TARGET, new RoleRequest(Role.ADMIN, 0L, "지정")), HttpStatus.NOT_FOUND);
    }

    @Test
    void listPagesLikeModerationAndEscapesTheNameSearch() {
        List<Item> page = new ArrayList<>();
        for (long id = 40; id > 9; id--) {
            page.add(item(id, Role.USER, false, null, 0));
        }
        when(repository.list(any(), any(), anyInt())).thenReturn(page);

        var result = service.list(ADMIN, " 김_100% ", null);

        assertThat(result.items()).hasSize(30);
        assertThat(result.nextBefore()).isEqualTo(11L);
        verify(repository).list("%김!_100!%%", null, 31);
        assertThat(AdminUserService.pattern("  ")).isNull();
        assertThat(AdminUserService.pattern("a!b")).isEqualTo("%a!!b%");
        assertStatus(() -> service.list(ADMIN, "x".repeat(51), null), HttpStatus.BAD_REQUEST);
    }

    // ------------------------------------------------------------------ suspension

    @Test
    void suspensionIsRecordedAndEndsTheTargetsSessionsOnly() {
        rows.add(item(TARGET, Role.USER, false, null, 3));
        MockHttpSession targetSession = loggedIn("target", TARGET);
        MockHttpSession otherSession = loggedIn("other", 8);
        Instant until = Instant.now().plus(3, ChronoUnit.DAYS);

        service.setSuspension(ADMIN, TARGET, suspend(3, until));

        Instant stored = until.truncatedTo(ChronoUnit.MICROS);
        verify(repository).suspend(eq(TARGET), eq(4L), any(), eq(stored), eq("신고 확인"));
        verify(repository).record(eq(TARGET), eq(ADMIN), eq(4L), eq(ActionType.SUSPEND), eq("신고 확인"), eq(stored), any());
        assertThat(targetSession.isInvalid()).isTrue();
        assertThat(otherSession.isInvalid()).isFalse();
    }

    @Test
    void repeatedSuspensionIsANoOpEvenWithAnOldVersion() {
        Instant until = Instant.parse("2099-01-01T00:00:00Z");
        rows.add(item(TARGET, Role.USER, true, until, 4));
        MockHttpSession targetSession = loggedIn("target", TARGET);

        service.setSuspension(ADMIN, TARGET, suspend(3, until));

        verify(repository, never()).suspend(anyLong(), anyLong(), any(), any(), any());
        verify(repository, never()).record(anyLong(), any(), anyLong(), any(), any(), any(), any());
        assertThat(targetSession.isInvalid()).isFalse();
    }

    @Test
    void changingTheEndOfASuspensionNeedsTheCurrentVersion() {
        rows.add(item(TARGET, Role.USER, true, null, 4));

        assertStatus(() -> service.setSuspension(ADMIN, TARGET, suspend(3, Instant.parse("2099-01-01T00:00:00Z"))),
                HttpStatus.CONFLICT);
        service.setSuspension(ADMIN, TARGET, suspend(4, Instant.parse("2099-01-01T00:00:00Z")));

        verify(repository).suspend(eq(TARGET), eq(5L), any(), eq(Instant.parse("2099-01-01T00:00:00Z")), any());
    }

    @Test
    void staleVersionIs409WithoutWriting() {
        rows.add(item(TARGET, Role.USER, false, null, 5));

        assertStatus(() -> service.setSuspension(ADMIN, TARGET, suspend(4, null)), HttpStatus.CONFLICT);
        verify(repository, never()).suspend(anyLong(), anyLong(), any(), any(), any());
    }

    @Test
    void cannotSuspendSelfOrAnAdminOrUntilThePast() {
        rows.add(item(OTHER_ADMIN, Role.ADMIN, false, null, 0));
        rows.add(item(TARGET, Role.USER, false, null, 0));

        assertStatus(() -> service.setSuspension(ADMIN, ADMIN, suspend(0, null)), HttpStatus.BAD_REQUEST);
        assertStatus(() -> service.setSuspension(ADMIN, OTHER_ADMIN, suspend(0, null)), HttpStatus.CONFLICT);
        assertStatus(() -> service.setSuspension(ADMIN, TARGET, suspend(0, Instant.now().minusSeconds(1))),
                HttpStatus.BAD_REQUEST);
        verify(repository, never()).suspend(anyLong(), anyLong(), any(), any(), any());
    }

    @Test
    void reasonIsRequiredWithoutControlCharacters() {
        rows.add(item(TARGET, Role.USER, false, null, 0));

        assertStatus(() -> service.setSuspension(ADMIN, TARGET, new SuspensionRequest(true, 0L, "  ", null)),
                HttpStatus.BAD_REQUEST);
        assertStatus(() -> service.setSuspension(ADMIN, TARGET, new SuspensionRequest(true, 0L, "a\u0000b", null)),
                HttpStatus.BAD_REQUEST);
        assertStatus(() -> service.setRole(ADMIN, TARGET, new RoleRequest(Role.ADMIN, 0L, "\n")), HttpStatus.BAD_REQUEST);
    }

    @Test
    void unsuspendRecordsAndKeepsSessionsAndRepeatsAreNoOps() {
        rows.add(item(TARGET, Role.USER, true, null, 6));

        service.setSuspension(ADMIN, TARGET, new SuspensionRequest(false, 6L, "소명 확인", null));

        verify(repository).unsuspend(eq(TARGET), eq(7L), any());
        verify(repository).record(eq(TARGET), eq(ADMIN), eq(7L), eq(ActionType.UNSUSPEND), eq("소명 확인"), isNull(), any());

        rows.set(1, item(TARGET, Role.USER, false, null, 7));
        service.setSuspension(ADMIN, TARGET, new SuspensionRequest(false, 6L, "중복", null));
        verify(repository).unsuspend(anyLong(), anyLong(), any());
    }

    // ------------------------------------------------------------------ role (PT-121)

    @Test
    void grantingAdminRecordsAndEndsTheTargetsSessionsForANewLogin() {
        rows.add(item(TARGET, Role.USER, false, null, 2));
        MockHttpSession targetSession = loggedIn("target", TARGET);

        service.setRole(ADMIN, TARGET, new RoleRequest(Role.ADMIN, 2L, "운영 담당 추가"));

        verify(repository).setRole(eq(TARGET), eq(3L), eq(Role.ADMIN), any());
        verify(repository).record(eq(TARGET), eq(ADMIN), eq(3L), eq(ActionType.GRANT_ADMIN), eq("운영 담당 추가"), isNull(), any());
        assertThat(targetSession.isInvalid()).isTrue();
    }

    @Test
    void cannotGrantAdminToASuspendedAccount() {
        rows.add(item(TARGET, Role.USER, true, null, 2));

        assertStatus(() -> service.setRole(ADMIN, TARGET, new RoleRequest(Role.ADMIN, 2L, "지정")), HttpStatus.CONFLICT);
    }

    @Test
    void theLastActiveAdminCannotBeRemovedEvenBySelf() {
        assertStatus(() -> service.setRole(ADMIN, ADMIN, new RoleRequest(Role.USER, 0L, "내려놓기")), HttpStatus.CONFLICT);
        verify(repository, never()).setRole(anyLong(), anyLong(), any(), any());
    }

    @Test
    void selfDemotionIsAllowedWhenAnotherAdminRemains() {
        rows.add(item(OTHER_ADMIN, Role.ADMIN, false, null, 0));
        MockHttpSession mine = loggedIn("mine", ADMIN);

        service.setRole(ADMIN, ADMIN, new RoleRequest(Role.USER, 0L, "담당 변경"));

        verify(repository).setRole(eq(ADMIN), eq(1L), eq(Role.USER), any());
        verify(repository).record(eq(ADMIN), eq(ADMIN), eq(1L), eq(ActionType.REVOKE_ADMIN), eq("담당 변경"), isNull(), any());
        assertThat(mine.isInvalid()).isTrue();
    }

    @Test
    void repeatedRoleRequestIsANoOpAndStaleVersionIs409() {
        rows.add(item(OTHER_ADMIN, Role.ADMIN, false, null, 4));

        service.setRole(ADMIN, OTHER_ADMIN, new RoleRequest(Role.ADMIN, 1L, "중복"));
        assertStatus(() -> service.setRole(ADMIN, OTHER_ADMIN, new RoleRequest(Role.USER, 3L, "이전 버전")),
                HttpStatus.CONFLICT);
        verify(repository, never()).setRole(anyLong(), anyLong(), any(), any());
    }

    @Test
    void anActorWhoLostAdminWhileWaitingForTheLockIsRefused() {
        // the session still says ROLE_ADMIN, but the locked row says the role was revoked meanwhile
        rows.set(0, item(ADMIN, Role.USER, false, null, 1));
        rows.add(item(TARGET, Role.USER, false, null, 0));

        assertStatus(() -> service.setSuspension(ADMIN, TARGET, suspend(0, null)), HttpStatus.FORBIDDEN);
    }
}
