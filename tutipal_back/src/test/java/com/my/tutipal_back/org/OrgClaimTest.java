package com.my.tutipal_back.org;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.org.OrgDtos.ClaimResult;
import com.my.tutipal_back.org.OrgDtos.MyOrgs;
import com.my.tutipal_back.org.OrgStore.CourseRef;
import com.my.tutipal_back.org.OrgStore.MemberRow;
import com.my.tutipal_back.org.OrgStore.Membership;
import com.my.tutipal_back.org.OrgStore.OrgRow;
import com.my.tutipal_back.sessions.service.StudySessionService;
import com.my.tutipal_back.users.service.UserService;

/**
 * PT-134 claim codes: wrong, malformed, expired and reused codes all get the same 404 and count towards the per-account
 * limit (5 per 5 minutes → 429 with Retry-After seconds); a valid code links once, then adds the student to the
 * course's live rooms (or makes the teacher owner of them).
 */
class OrgClaimTest {

    private static final long USER = 7L;
    private static final long ORG = 1L;
    private static final long MEMBER = 300L;
    private static final long COURSE = 500L;
    private static final Instant NOW = Instant.parse("2026-11-30T00:00:00Z");
    private static final String CODE = "ABCD-EFGH-JKMN";

    private final AtomicReference<Instant> now = new AtomicReference<>(NOW);
    private OrgStore store;
    private StudySessionService sessions;
    private UserService users;
    private OrgMembershipService membership;
    private OrgClaimService claims;

    @BeforeEach
    void setUp() {
        store = mock(OrgStore.class);
        sessions = mock(StudySessionService.class);
        users = mock(UserService.class);
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(i -> now.get());
        membership = new OrgMembershipService(store, new OrgRooms(store, sessions),
                new OrgTeacherGrace(store, sessions, OrgProperties.defaults()), users, clock);
        claims = new OrgClaimService(new ClaimAttemptLimiter(clock), membership);
        when(store.org(ORG)).thenReturn(Optional.of(new OrgRow(ORG, "수학 학원", "Asia/Seoul")));
    }

    private void invited(OrgRole role, Instant expiresAt) {
        when(store.lockMemberByClaimHash(ClaimCodes.hash("ABCDEFGHJKMN"))).thenReturn(Optional.of(new MemberRow(
                MEMBER, ORG, null, role, "S-1", "학생", OrgMemberStatus.INVITED, expiresAt, null, NOW)));
    }

    @Test
    void studentClaimLinksOnceAndJoinsTheLiveRoomsOfTheirCourses() {
        invited(OrgRole.ORG_STUDENT, NOW.plus(Duration.ofDays(1)));
        when(store.coursesOfMember(MEMBER)).thenReturn(List.of(COURSE));
        when(store.liveSessionsOfCourses(List.of(COURSE))).thenReturn(List.of(41L, 42L));

        // spaces, lowercase and missing hyphens are accepted
        ClaimResult result = claims.claim(USER, " abcd efgh-jkmn ");

        assertThat(result).isEqualTo(new ClaimResult(ORG, "수학 학원", OrgRole.ORG_STUDENT, "학생"));
        verify(users).lockActiveAccount(USER);
        verify(store).activate(MEMBER, USER, NOW);
        verify(store).lockCourses(List.of(COURSE));
        verify(sessions).addOrgStudent(41L, USER);
        verify(sessions).addOrgStudent(42L, USER);
        verify(store).audit(ORG, USER, OrgAudit.MEMBER_CLAIMED, OrgAudit.MEMBER, MEMBER, "role=ORG_STUDENT", NOW);
    }

    @Test
    void teacherClaimTakesOverTheLiveRoomsOfTheirCourses() {
        invited(OrgRole.ORG_TEACHER, NOW.plus(Duration.ofDays(1)));
        when(store.coursesTaughtBy(MEMBER)).thenReturn(List.of(COURSE));
        when(store.liveSessionsOfCourses(List.of(COURSE))).thenReturn(List.of(41L));
        when(sessions.transferOrgOwner(41L, USER)).thenReturn(true);
        // PT-146: the course was waiting for a teacher (assigned to this not-yet-linked teacher); the claim ends it
        when(store.clearTeacherMissing(List.of(COURSE), NOW)).thenReturn(List.of(new CourseRef(COURSE, ORG)));

        claims.claim(USER, CODE);

        verify(sessions).transferOrgOwner(41L, USER);
        verify(store).audit(eq(ORG), eq(USER), eq(OrgAudit.SESSION_OWNER_TRANSFERRED), eq(OrgAudit.SESSION), eq(41L),
                anyString(), eq(NOW));
        verify(store).clearTeacherMissing(List.of(COURSE), NOW);
        verify(store).audit(eq(ORG), eq(USER), eq(OrgAudit.COURSE_TEACHER_ASSIGNED), eq(OrgAudit.COURSE), eq(COURSE),
                anyString(), eq(NOW));
    }

    @Test
    void wrongExpiredReusedAndMalformedCodesAreTheSameGenericError() {
        // unknown hash (wrong or already used: the hash is cleared on claim)
        ApiException wrong = claimError("ZZZZ-ZZZZ-ZZZZ");
        // expired (exactly at expiry counts as expired)
        invited(OrgRole.ORG_STUDENT, NOW);
        ApiException expired = claimError(CODE);
        // a row that is no longer INVITED
        when(store.lockMemberByClaimHash(ClaimCodes.hash("ABCDEFGHJKMN"))).thenReturn(Optional.of(new MemberRow(
                MEMBER, ORG, 8L, OrgRole.ORG_STUDENT, null, "학생", OrgMemberStatus.ACTIVE, null, NOW, NOW)));
        ApiException reused = claimError(CODE);
        // malformed: never hashed or looked up
        ApiException malformed = claimError("ABC-0OIL");

        for (ApiException e : List.of(wrong, expired, reused, malformed)) {
            assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(e.getMessage()).isEqualTo(wrong.getMessage());
        }
        verify(store, never()).activate(anyLong(), anyLong(), any());
        verify(sessions, never()).addOrgStudent(any(), any());
    }

    @Test
    void fiveFailuresBlockTheAccountForFiveMinutesWithRetryAfter() {
        for (int i = 0; i < ClaimAttemptLimiter.MAX_FAILURES; i++) {
            claimError("ZZZZ-ZZZZ-ZZZZ");
        }
        invited(OrgRole.ORG_STUDENT, NOW.plus(Duration.ofDays(1)));

        now.set(NOW.plusSeconds(299).plusMillis(100));
        assertThatThrownBy(() -> claims.claim(USER, CODE))
                .isInstanceOfSatisfying(ClaimAttemptLimiter.RetryLater.class,
                        e -> assertThat(e.retryAfterSeconds()).isEqualTo(1L));
        verify(store, never()).activate(anyLong(), anyLong(), any());
        // another account is not affected
        assertThat(claims.claim(8L, CODE).orgId()).isEqualTo(ORG);

        now.set(NOW.plusSeconds(300));
        when(store.holdsRole(ORG, USER, OrgRole.ORG_STUDENT)).thenReturn(false);
        assertThat(claims.claim(USER, CODE).orgId()).isEqualTo(ORG);
    }

    @Test
    void conflictsDoNotCountAsFailures() {
        invited(OrgRole.ORG_STUDENT, NOW.plus(Duration.ofDays(1)));
        when(store.holdsRole(ORG, USER, OrgRole.ORG_STUDENT)).thenReturn(true);

        for (int i = 0; i < ClaimAttemptLimiter.MAX_FAILURES + 1; i++) {
            assertThat(claimError(CODE).getStatus()).isEqualTo(HttpStatus.CONFLICT);
        }
        verify(store, never()).activate(anyLong(), anyLong(), any());
    }

    @Test
    void withdrawnAccountStopsBeforeTheCodeIsRead() {
        org.mockito.Mockito.doThrow(new ApiException(HttpStatus.UNAUTHORIZED, "탈퇴"))
                .when(users).lockActiveAccount(USER);

        assertThat(claimError(CODE).getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED);
        verify(store, never()).lockMemberByClaimHash(anyString());
    }

    @Test
    void myOrgsGroupsRolesPerOrg() {
        when(store.activeMemberships(USER)).thenReturn(List.of(
                new Membership(ORG, "수학 학원", OrgRole.ORG_TEACHER),
                new Membership(ORG, "수학 학원", OrgRole.ORG_STUDENT),
                new Membership(2L, "영어 학원", OrgRole.ORG_STUDENT)));
        when(store.upcoming(USER, 50)).thenReturn(List.of());

        MyOrgs mine = membership.me(USER);

        assertThat(mine.orgs()).hasSize(2);
        assertThat(mine.orgs().getFirst().roles()).containsExactly(OrgRole.ORG_TEACHER, OrgRole.ORG_STUDENT);
        assertThat(mine.orgs()).extracting(OrgDtos.MyOrg::alertCount).containsExactly(0L, 0L);
        verify(store, times(1)).upcoming(USER, 50);
    }

    @Test
    void alertCountIsShownOnlyForOrgsWhereIAmTheOrgAdmin() {
        when(store.activeMemberships(USER)).thenReturn(List.of(
                new Membership(ORG, "수학 학원", OrgRole.ORG_ADMIN),
                new Membership(2L, "영어 학원", OrgRole.ORG_TEACHER),
                new Membership(3L, "과학 학원", OrgRole.ORG_ADMIN)));
        when(store.teacherMissingCounts(List.of(ORG, 3L))).thenReturn(Map.of(ORG, 2L, 2L, 5L));

        MyOrgs mine = membership.me(USER);

        // org 2 is not mine to administer (even if the store had a number for it); org 3 has no alert
        assertThat(mine.orgs()).extracting(OrgDtos.MyOrg::alertCount).containsExactly(2L, 0L, 0L);
        verify(store).teacherMissingCounts(List.of(ORG, 3L));
    }

    private ApiException claimError(String code) {
        try {
            claims.claim(USER, code);
        } catch (ApiException e) {
            return e;
        }
        throw new AssertionError("claim should fail");
    }
}
