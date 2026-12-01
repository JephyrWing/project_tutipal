package com.my.tutipal_back.livekit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.util.ReflectionTestUtils;

import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.common.realtime.SessionEvents;
import com.my.tutipal_back.livekit.dto.ScreenShareDtos.JoinInfo;
import com.my.tutipal_back.livekit.entity.HelpRequest;
import com.my.tutipal_back.livekit.entity.HelpRequest.Status;
import com.my.tutipal_back.livekit.repository.HelpRequestRepository;
import com.my.tutipal_back.sessions.service.InMemoryRooms;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * PT-59 (WBS-TUT-0073/0074/0076) LiveKit join rejections with the real chain
 * LiveKitAccess -> ScreenShareService -> StudySessionService -> LiveKitTokens (repositories in memory).
 *
 * <p>Three different things are checked separately:
 * <ul>
 *   <li>Spring approval: the login session plus the room/help permission, checked on issue, on every handshake
 *       ({@code resolve}) and on every relay re-check ({@code upstream}, LiveKitProxy runs it every 5 s).</li>
 *   <li>Client ticket: {@code /livekit/<random key>}, token text {@code session-bound}. It is not a JWT and only
 *       works from the login session that got it.</li>
 *   <li>Internal relay JWT: HS256, 60 s, minted again for each upstream connection and never given to the client.</li>
 * </ul>
 */
class LiveKitJoinRejectionTest {

    private static final String SECRET = "test-secret-at-least-32-bytes-long!!";
    private static final Duration ABSOLUTE = Duration.ofHours(12);
    private static final int IDLE_SECONDS = (int) Duration.ofHours(2).toSeconds();

    private static final long ROOM_A = 100L;
    private static final long ROOM_B = 200L;
    private static final long ORG_ROOM = 300L;
    private static final long TEACHER_A = 1L;
    private static final long TEACHER_B = 2L;
    private static final long STUDENT_B = 3L;
    private static final long ORG_ADMIN = 4L;
    private static final long OTHER_STUDENT_B = 5L;
    private static final long ORG_TEACHER = 6L;
    private static final long HELP_ID = 70L;

    private final JsonMapper json = JsonMapper.builder().build();
    private final LiveKitAccessTest.MutableClock clock = new LiveKitAccessTest.MutableClock();
    private final HelpRequestRepository helps = mock(HelpRequestRepository.class);
    private InMemoryRooms rooms;
    private LiveKitAccess access;
    private ScreenShareService shares;
    private HelpRequest help;

    @BeforeEach
    void setUp() {
        rooms = new InMemoryRooms();
        rooms.personalRoom(ROOM_A, TEACHER_A);
        rooms.personalRoom(ROOM_B, TEACHER_B);
        rooms.student(ROOM_B, STUDENT_B);
        rooms.student(ROOM_B, OTHER_STUDENT_B);
        rooms.openOrgRoom(ORG_ROOM, ORG_TEACHER, 9L);

        LiveKitTokens tokens = new LiveKitTokens("api-key", SECRET, json, clock);
        shares = new ScreenShareService(helps, rooms.service, rooms.users, tokens, mock(SessionEvents.class), "/livekit");
        LiveKitAdmin admin = mock(LiveKitAdmin.class);
        when(admin.ready()).thenReturn(true);
        access = new LiveKitAccess(shares, admin, clock, ABSOLUTE);

        help = new HelpRequest(ROOM_B, STUDENT_B, "synthetic question", true);
        ReflectionTestUtils.setField(help, "id", HELP_ID);
        help.acceptBy(TEACHER_B);
        when(helps.findById(HELP_ID)).thenReturn(Optional.of(help));
        when(helps.sessionIdOf(HELP_ID)).thenReturn(Optional.of(ROOM_B));
        when(helps.lockById(HELP_ID)).thenReturn(Optional.of(help));
    }

    @Test
    void clientTicketIsNotAJwtAndTheRelayJwtIsBoundToOneRoomForSixtySeconds() {
        MockHttpSession login = loggedIn(STUDENT_B);

        JoinInfo ticket = access.issue(STUDENT_B, false, ROOM_B, login);

        assertThat(ticket.url()).startsWith("/livekit/");
        assertThat(ticket.token()).isEqualTo("session-bound");
        assertThat(ticket.token().split("\\.")).hasSize(1);
        JsonNode claims = claims(access.upstream(access.resolve(key(ticket), login)).token());
        assertThat(claims.get("sub").asString()).isEqualTo("u" + STUDENT_B);
        assertThat(claims.get("video").get("room").asString()).isEqualTo("session-" + ROOM_B + "-class");
        assertThat(claims.get("video").get("canPublish").asBoolean()).as("student only watches").isFalse();
        assertThat(claims.get("video").get("canPublishData").asBoolean()).isFalse();
        assertThat(claims.get("exp").asLong() - clock.instant().getEpochSecond()).isEqualTo(60);
    }

    @Test
    void outsiderTeacherOfAnotherRoomAndOrgAdminGetNoClassTicket() {
        assertStatus(() -> access.issue(TEACHER_A, false, ROOM_B, loggedIn(TEACHER_A)), HttpStatus.NOT_FOUND);
        assertStatus(() -> access.issue(ORG_ADMIN, false, ORG_ROOM, loggedIn(ORG_ADMIN)), HttpStatus.NOT_FOUND);
        assertStatus(() -> shares.classToken(TEACHER_A, ROOM_B), HttpStatus.NOT_FOUND);
    }

    @Test
    void ticketOfOneUserDoesNotWorkFromAnotherUsersLoginOrWithAGuessedKey() {
        MockHttpSession student = loggedIn(STUDENT_B);
        String key = key(access.issue(STUDENT_B, false, ROOM_B, student));

        assertStatus(() -> access.resolve(key, loggedIn(TEACHER_B)), HttpStatus.UNAUTHORIZED);
        assertStatus(() -> access.resolve(key, loggedIn(STUDENT_B)), HttpStatus.UNAUTHORIZED);
        assertStatus(() -> access.resolve(key, null), HttpStatus.UNAUTHORIZED);
        assertStatus(() -> access.resolve(key + "x", student), HttpStatus.UNAUTHORIZED);
        assertStatus(() -> access.resolve("", student), HttpStatus.UNAUTHORIZED);
    }

    @Test
    void ticketStopsWorkingWhenTheSameLoginSessionNowBelongsToAnotherAccount() {
        MockHttpSession login = loggedIn(STUDENT_B);
        String key = key(access.issue(STUDENT_B, false, ROOM_B, login));

        authenticate(login, OTHER_STUDENT_B);

        assertStatus(() -> access.resolve(key, login), HttpStatus.UNAUTHORIZED);
    }

    @Test
    void kickedStudentsTicketAndRunningRelayAreRejectedOnTheNextCheck() {
        MockHttpSession login = loggedIn(STUDENT_B);
        String key = key(access.issue(STUDENT_B, false, ROOM_B, login));
        LiveKitAccess.Access running = access.resolve(key, login);

        rooms.service.kick(TEACHER_B, ROOM_B, STUDENT_B);

        assertStatus(() -> access.resolve(key, login), HttpStatus.NOT_FOUND);
        assertStatus(() -> access.upstream(running), HttpStatus.NOT_FOUND);
    }

    @Test
    void endedRoomRejectsTicketsWithGone() {
        MockHttpSession login = loggedIn(STUDENT_B);
        String key = key(access.issue(STUDENT_B, false, ROOM_B, login));

        rooms.service.end(TEACHER_B, ROOM_B);

        assertStatus(() -> access.resolve(key, login), HttpStatus.GONE);
        assertStatus(() -> access.issue(STUDENT_B, false, ROOM_B, login), HttpStatus.GONE);
    }

    @Test
    void reconnectAfterTheRelayJwtExpiredGetsAFreshJwtOnlyWhileStillAllowed() {
        MockHttpSession login = loggedIn(STUDENT_B);
        String key = key(access.issue(STUDENT_B, false, ROOM_B, login));
        long first = claims(access.upstream(access.resolve(key, login)).token()).get("exp").asLong();

        clock.set(clock.millis() + Duration.ofMinutes(10).toMillis());   // the old 10-minute spec value; JWT long expired
        long second = claims(access.upstream(access.resolve(key, login)).token()).get("exp").asLong();

        assertThat(second - first).isEqualTo(Duration.ofMinutes(10).toSeconds());
        assertThat(second - clock.instant().getEpochSecond()).isEqualTo(60);

        login.invalidate();   // logout
        assertStatus(() -> access.resolve(key, login), HttpStatus.UNAUTHORIZED);
    }

    @Test
    void helpRoomTicketOnlyForTheRequestingStudentAndThatRoomsTeacher() {
        assertStatus(() -> shares.helpToken(TEACHER_A, HELP_ID), HttpStatus.NOT_FOUND);      // other room's teacher
        assertStatus(() -> shares.helpToken(OTHER_STUDENT_B, HELP_ID), HttpStatus.FORBIDDEN); // classmate
        assertStatus(() -> shares.helpToken(ORG_ADMIN, HELP_ID), HttpStatus.NOT_FOUND);
        assertStatus(() -> access.issue(OTHER_STUDENT_B, true, HELP_ID, loggedIn(OTHER_STUDENT_B)), HttpStatus.FORBIDDEN);

        JsonNode teacher = claims(shares.helpToken(TEACHER_B, HELP_ID).token()).get("video");
        assertThat(teacher.get("room").asString()).isEqualTo("session-" + ROOM_B + "-help-" + HELP_ID);
        assertThat(teacher.get("canPublish").asBoolean()).as("teacher draws through Spring only").isFalse();
        JsonNode student = claims(shares.helpToken(STUDENT_B, HELP_ID).token()).get("video");
        assertThat(student.get("canPublishSources").get(0).asString()).isEqualTo("screen_share");
    }

    @Test
    void helpTicketNeedsAnAcceptedRequest() {
        help.moveTo(Status.PENDING);
        assertStatus(() -> shares.helpToken(STUDENT_B, HELP_ID), HttpStatus.CONFLICT);
        help.moveTo(Status.DONE);
        assertStatus(() -> shares.helpToken(TEACHER_B, HELP_ID), HttpStatus.CONFLICT);
    }

    @Test
    void studentCannotSkipTheTeacherStepsByCallingTheApiDirectly() {
        help.moveTo(Status.PENDING);

        assertStatus(() -> shares.accept(STUDENT_B, HELP_ID), HttpStatus.FORBIDDEN);
        assertStatus(() -> shares.later(STUDENT_B, HELP_ID), HttpStatus.FORBIDDEN);
        assertStatus(() -> shares.accept(TEACHER_A, HELP_ID), HttpStatus.NOT_FOUND);
        assertThat(help.getStatus()).isEqualTo(Status.PENDING);

        help.moveTo(Status.ACCEPTED);
        assertStatus(() -> shares.drawingRecipient(STUDENT_B, HELP_ID), HttpStatus.FORBIDDEN);
        assertStatus(() -> shares.drawingRecipient(TEACHER_A, HELP_ID), HttpStatus.NOT_FOUND);
        assertStatus(() -> shares.end(OTHER_STUDENT_B, HELP_ID), HttpStatus.FORBIDDEN);
        assertThat(help.getStatus()).isEqualTo(Status.ACCEPTED);
    }

    private MockHttpSession loggedIn(long userId) {
        MockHttpSession session = new MockHttpSession();
        session.setMaxInactiveInterval(IDLE_SECONDS);
        authenticate(session, userId);
        clock.set(session.getLastAccessedTime());
        return session;
    }

    private static void authenticate(MockHttpSession session, long userId) {
        var auth = UsernamePasswordAuthenticationToken.authenticated(String.valueOf(userId), null,
                List.of(new SimpleGrantedAuthority("ROLE_USER")));
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, new SecurityContextImpl(auth));
    }

    private static String key(JoinInfo ticket) {
        return ticket.url().substring("/livekit/".length());
    }

    private JsonNode claims(String jwt) {
        String[] parts = jwt.split("\\.");
        assertThat(parts).hasSize(3);
        return json.readTree(Base64.getUrlDecoder().decode(parts[1]));
    }

    private static void assertStatus(ThrowingCallable call, HttpStatus status) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.getStatus()).isEqualTo(status));
    }
}
