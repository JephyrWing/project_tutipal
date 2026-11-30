package com.my.tutipal_back.sessions.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.common.realtime.Presence;
import com.my.tutipal_back.common.realtime.SessionEvents;
import com.my.tutipal_back.sessions.dto.CreateSessionRequest;
import com.my.tutipal_back.sessions.dto.SessionResponse;
import com.my.tutipal_back.sessions.entity.SessionParticipant;
import com.my.tutipal_back.sessions.entity.SessionRole;
import com.my.tutipal_back.sessions.entity.SessionStatus;
import com.my.tutipal_back.sessions.entity.StudySession;
import com.my.tutipal_back.sessions.repository.SessionParticipantRepository;
import com.my.tutipal_back.sessions.repository.StudySessionRepository;
import com.my.tutipal_back.sessions.service.StudySessionService.ScheduledRoom;
import com.my.tutipal_back.users.service.UserService;

/**
 * PT-134 pre-created org rooms in the session domain: created SCHEDULED with the teacher as owner and the roster as
 * students; nobody new joins an org room by invite code (same 404 as an unknown code); scheduled rooms stay out of the
 * home list; open / end / cancel / owner transfer; personal rooms keep working as before.
 */
class StudySessionOrgRoomTest {

    private static final long ORG_ROOM = 10L;
    private static final long PERSONAL_ROOM = 11L;
    private static final long TEACHER = 1L;
    private static final long STUDENT = 2L;
    private static final long OUTSIDER = 3L;
    private static final long ADMIN = 4L;
    private static final Instant START = Instant.parse("2026-12-01T10:00:00Z");

    private StudySessionRepository sessions;
    private SessionParticipantRepository participants;
    private SessionEvents events;
    private ApplicationEventPublisher publisher;
    private UserService users;
    private StudySessionService service;
    private StudySession orgRoom;
    private StudySession personalRoom;
    private final List<SessionParticipant> saved = new ArrayList<>();

    @BeforeEach
    void setUp() {
        sessions = mock(StudySessionRepository.class);
        participants = mock(SessionParticipantRepository.class);
        events = mock(SessionEvents.class);
        publisher = mock(ApplicationEventPublisher.class);
        users = mock(UserService.class);
        service = new StudySessionService(sessions, participants, users, events, mock(Presence.class), publisher);

        orgRoom = StudySession.scheduled("수학 A", "수학", "ORG234", TEACHER, 30, 5L, 7L, START,
                START.plus(Duration.ofMinutes(50)));
        ReflectionTestUtils.setField(orgRoom, "id", ORG_ROOM);
        personalRoom = new StudySession("개인", "코딩", "PER234", TEACHER, 30);
        ReflectionTestUtils.setField(personalRoom, "id", PERSONAL_ROOM);
        when(sessions.findById(ORG_ROOM)).thenReturn(Optional.of(orgRoom));
        when(sessions.lockById(ORG_ROOM)).thenReturn(Optional.of(orgRoom));
        when(sessions.findById(PERSONAL_ROOM)).thenReturn(Optional.of(personalRoom));
        when(sessions.lockById(PERSONAL_ROOM)).thenReturn(Optional.of(personalRoom));
        when(sessions.findByInviteCode("ORG234")).thenReturn(Optional.of(orgRoom));
        when(sessions.findByInviteCode("PER234")).thenReturn(Optional.of(personalRoom));
        when(participants.findBySessionIdAndUserId(ORG_ROOM, TEACHER))
                .thenReturn(Optional.of(new SessionParticipant(ORG_ROOM, TEACHER, SessionRole.TEACHER)));
        when(participants.findBySessionIdAndUserId(ORG_ROOM, STUDENT))
                .thenReturn(Optional.of(new SessionParticipant(ORG_ROOM, STUDENT, SessionRole.STUDENT)));
        when(participants.findBySessionIdAndUserId(any(), org.mockito.ArgumentMatchers.eq(OUTSIDER)))
                .thenReturn(Optional.empty());
        when(participants.save(any())).thenAnswer(i -> {
            saved.add(i.getArgument(0));
            return i.getArgument(0);
        });
    }

    @Test
    void createScheduledMakesTheTeacherOwnerAndTheRosterStudents() {
        when(sessions.save(any())).thenAnswer(i -> {
            StudySession s = i.getArgument(0);
            ReflectionTestUtils.setField(s, "id", 99L);
            return s;
        });

        long id = service.createScheduled(new ScheduledRoom(5L, 7L, " 수학 A ", "수학", TEACHER, 30, START,
                START.plus(Duration.ofMinutes(50)), List.of(STUDENT, OUTSIDER, STUDENT, TEACHER)));

        assertThat(id).isEqualTo(99L);
        verify(users).lockActiveAccount(TEACHER);
        ArgumentCaptor<StudySession> room = ArgumentCaptor.forClass(StudySession.class);
        verify(sessions).save(room.capture());
        assertThat(room.getValue().getStatus()).isEqualTo(SessionStatus.SCHEDULED);
        assertThat(room.getValue().getTitle()).isEqualTo("수학 A");
        assertThat(room.getValue().getOrgId()).isEqualTo(5L);
        assertThat(room.getValue().getCourseId()).isEqualTo(7L);
        assertThat(room.getValue().getOwnerId()).isEqualTo(TEACHER);
        assertThat(room.getValue().getAiRetentionDays()).isEqualTo(30);
        assertThat(saved).extracting(SessionParticipant::getUserId, SessionParticipant::getRole).containsExactly(
                org.assertj.core.groups.Tuple.tuple(TEACHER, SessionRole.TEACHER),
                org.assertj.core.groups.Tuple.tuple(STUDENT, SessionRole.STUDENT),
                org.assertj.core.groups.Tuple.tuple(OUTSIDER, SessionRole.STUDENT));
    }

    @Test
    void outsiderCannotJoinAnOrgRoomByInviteCodeAndGetsTheUnknownCodeAnswer() {
        assertThatThrownBy(() -> service.join(OUTSIDER, "org234"))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(e.getMessage()).isEqualTo("코드에 맞는 방이 없어요");
                });
        verify(participants, never()).save(any());
        verify(events, never()).toTeacher(any(), anyString(), any());
    }

    @Test
    void rosterStudentRejoiningKeepsTheirRoleAndOrgRoomHidesTheCode() {
        SessionResponse response = service.join(STUDENT, "ORG234");

        assertThat(response.myRole()).isEqualTo(SessionRole.STUDENT);
        assertThat(response.inviteCode()).isNull();
        assertThat(response.status()).isEqualTo(SessionStatus.SCHEDULED);
        assertThat(response.orgId()).isEqualTo(5L);
        assertThat(response.scheduledAt()).isEqualTo(START);
        verify(participants, never()).save(any());
    }

    @Test
    void personalRoomsStillCreateAndJoinByCode() {
        when(sessions.save(any())).thenAnswer(i -> i.getArgument(0));
        SessionResponse created = service.create(TEACHER, new CreateSessionRequest("개인", "코딩", 7));
        assertThat(created.status()).isEqualTo(SessionStatus.OPEN);
        assertThat(created.inviteCode()).hasSize(6);
        assertThat(created.orgId()).isNull();

        SessionResponse joined = service.join(OUTSIDER, "per-234");
        assertThat(joined.myRole()).isEqualTo(SessionRole.STUDENT);
        assertThat(joined.inviteCode()).isEqualTo("PER234");
        assertThat(saved).extracting(SessionParticipant::getUserId).contains(OUTSIDER);
    }

    @Test
    void scheduledRoomsStayOutOfTheHomeListUntilOpened() {
        when(participants.findByUserId(STUDENT)).thenReturn(List.of(
                new SessionParticipant(ORG_ROOM, STUDENT, SessionRole.STUDENT),
                new SessionParticipant(PERSONAL_ROOM, STUDENT, SessionRole.STUDENT)));
        when(sessions.findAllById(any())).thenReturn(List.of(orgRoom, personalRoom));

        assertThat(service.mySessions(STUDENT)).extracting(SessionResponse::id).containsExactly(PERSONAL_ROOM);

        assertThat(service.openScheduled(ORG_ROOM)).isTrue();
        assertThat(service.openScheduled(ORG_ROOM)).isFalse();
        verify(events).toSession(ORG_ROOM, "opened", ORG_ROOM);
        assertThat(service.mySessions(STUDENT)).extracting(SessionResponse::id)
                .containsExactly(PERSONAL_ROOM, ORG_ROOM);
    }

    @Test
    void scheduledEndUsesTheSameEndLogicAndNeverTouchesPersonalRooms() {
        assertThat(service.endScheduled(PERSONAL_ROOM)).isFalse();
        assertThat(personalRoom.isEnded()).isFalse();

        assertThat(service.endScheduled(ORG_ROOM)).isTrue();
        assertThat(orgRoom.isEnded()).isTrue();
        assertThat(orgRoom.getStatus()).isEqualTo(SessionStatus.ENDED);
        verify(publisher).publishEvent(new SessionEnded(ORG_ROOM));
        verify(events).toSession(ORG_ROOM, "ended", ORG_ROOM);
        assertThat(service.endScheduled(ORG_ROOM)).isFalse();
    }

    @Test
    void cancelClosesLikeEndButKeepsCancelledStatus() {
        assertThat(service.cancelScheduled(ORG_ROOM)).isTrue();

        assertThat(orgRoom.isEnded()).isTrue();
        assertThat(orgRoom.getStatus()).isEqualTo(SessionStatus.CANCELLED);
        verify(publisher).publishEvent(new SessionEnded(ORG_ROOM));
        assertThat(service.cancelScheduled(ORG_ROOM)).isFalse();
        assertThat(service.cancelScheduled(PERSONAL_ROOM)).isFalse();
    }

    @Test
    void cancelIfScheduledLeavesARoomTheSchedulerAlreadyOpened() {
        orgRoom.open();
        assertThat(service.cancelIfScheduled(ORG_ROOM)).isFalse();
        assertThat(orgRoom.isEnded()).isFalse();
        assertThat(orgRoom.getStatus()).isEqualTo(SessionStatus.OPEN);
        verify(publisher, never()).publishEvent(any(Object.class));
        assertThat(service.cancelIfScheduled(PERSONAL_ROOM)).isFalse();
    }

    @Test
    void cancelIfScheduledCancelsAnUnopenedRoom() {
        assertThat(service.cancelIfScheduled(ORG_ROOM)).isTrue();
        assertThat(orgRoom.getStatus()).isEqualTo(SessionStatus.CANCELLED);
    }

    @Test
    void ownerTransferSwapsTheTeacherParticipantAndSkipsEndedRooms() {
        when(participants.findBySessionIdAndUserId(ORG_ROOM, ADMIN)).thenReturn(Optional.empty());

        assertThat(service.transferOrgOwner(ORG_ROOM, ADMIN)).isTrue();

        assertThat(orgRoom.getOwnerId()).isEqualTo(ADMIN);
        verify(participants).delete(any(SessionParticipant.class));
        verify(publisher).publishEvent(new StudySessionService.ParticipantRemoved(ORG_ROOM, TEACHER));
        assertThat(saved).extracting(SessionParticipant::getUserId, SessionParticipant::getRole)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(ADMIN, SessionRole.TEACHER));
        verify(events).toUser(TEACHER, "removed", ORG_ROOM);

        orgRoom.end(Instant.now());
        assertThat(service.transferOrgOwner(ORG_ROOM, TEACHER)).isFalse();
        assertThat(orgRoom.getOwnerId()).isEqualTo(ADMIN);
        assertThat(service.transferOrgOwner(PERSONAL_ROOM, ADMIN)).isFalse();
    }

    @Test
    void graceDetachesOnlyTheTeacherOfAnUnopenedRoomAndTheSameTeacherCanComeBack() {
        SessionParticipant teacher = new SessionParticipant(ORG_ROOM, TEACHER, SessionRole.TEACHER);
        when(participants.findBySessionIdAndUserId(ORG_ROOM, TEACHER)).thenReturn(Optional.of(teacher));

        // PT-146: owner_id stays, the TEACHER participation goes
        assertThat(service.detachScheduledOwner(ORG_ROOM)).isTrue();
        verify(participants).delete(teacher);
        verify(publisher).publishEvent(new StudySessionService.ParticipantRemoved(ORG_ROOM, TEACHER));
        verify(events).toUser(TEACHER, "removed", ORG_ROOM);
        assertThat(orgRoom.getOwnerId()).isEqualTo(TEACHER);

        // the same teacher is assigned again within the grace: the participation is restored
        when(participants.findBySessionIdAndUserId(ORG_ROOM, TEACHER)).thenReturn(Optional.empty());
        assertThat(service.detachScheduledOwner(ORG_ROOM)).isFalse();
        assertThat(service.transferOrgOwner(ORG_ROOM, TEACHER)).isTrue();
        assertThat(saved).extracting(SessionParticipant::getUserId, SessionParticipant::getRole)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(TEACHER, SessionRole.TEACHER));
        assertThat(orgRoom.getOwnerId()).isEqualTo(TEACHER);

        // open, ended and personal rooms are never detached
        orgRoom.open();
        assertThat(service.detachScheduledOwner(ORG_ROOM)).isFalse();
        assertThat(service.detachScheduledOwner(PERSONAL_ROOM)).isFalse();
    }

    @Test
    void sameOwnerWithTheTeacherParticipationIsANoOp() {
        assertThat(service.transferOrgOwner(ORG_ROOM, TEACHER)).isFalse();
        assertThat(saved).isEmpty();
    }

    @Test
    void ownerTransferPromotesAnExistingStudent() {
        SessionParticipant student = new SessionParticipant(ORG_ROOM, STUDENT, SessionRole.STUDENT);
        when(participants.findBySessionIdAndUserId(ORG_ROOM, STUDENT)).thenReturn(Optional.of(student));

        service.transferOrgOwner(ORG_ROOM, STUDENT);

        assertThat(student.getRole()).isEqualTo(SessionRole.TEACHER);
        assertThat(saved).isEmpty();
    }

    @Test
    void rosterHooksOnlyChangeLiveOrgRooms() {
        assertThat(service.addOrgStudent(ORG_ROOM, OUTSIDER)).isTrue();
        assertThat(service.addOrgStudent(ORG_ROOM, STUDENT)).isFalse();
        assertThat(service.addOrgStudent(PERSONAL_ROOM, OUTSIDER)).isFalse();

        assertThat(service.removeScheduledStudent(ORG_ROOM, STUDENT)).isTrue();
        verify(publisher).publishEvent(new StudySessionService.ParticipantRemoved(ORG_ROOM, STUDENT));
        // the teacher is never removed by roster changes, and open rooms keep their students
        assertThat(service.removeScheduledStudent(ORG_ROOM, TEACHER)).isFalse();
        orgRoom.open();
        assertThat(service.removeScheduledStudent(ORG_ROOM, STUDENT)).isFalse();

        orgRoom.end(Instant.now());
        assertThat(service.addOrgStudent(ORG_ROOM, 8L)).isFalse();
    }

    @Test
    void beforeOpeningOnlyTheTeacherCanUseClassFeatures() {
        assertThat(service.requireActiveRole(TEACHER, ORG_ROOM)).isEqualTo(SessionRole.TEACHER);
        assertThat(service.chatSettings(TEACHER, ORG_ROOM).topic()).isEqualTo("수학");
        assertThat(service.roleOf(TEACHER, ORG_ROOM)).contains(SessionRole.TEACHER);

        for (var call : List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(
                () -> service.requireActiveRole(STUDENT, ORG_ROOM), () -> service.chatSettings(STUDENT, ORG_ROOM))) {
            assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class,
                    e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT));
        }
        assertThat(service.roleOf(STUDENT, ORG_ROOM)).isEmpty();
        // outsiders still get 404 first (no hint that the room exists)
        assertThatThrownBy(() -> service.requireActiveRole(OUTSIDER, ORG_ROOM)).isInstanceOfSatisfying(
                ApiException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));

        orgRoom.open();
        assertThat(service.requireActiveRole(STUDENT, ORG_ROOM)).isEqualTo(SessionRole.STUDENT);
        assertThat(service.roleOf(STUDENT, ORG_ROOM)).contains(SessionRole.STUDENT);
    }

    @Test
    void entityStatusFollowsEndedAtForRowsWrittenOutsideTheApi() {
        StudySession legacy = new StudySession("옛 방", "코딩", "OLD234", TEACHER, 30);
        assertThat(legacy.getStatus()).isEqualTo(SessionStatus.OPEN);
        ReflectionTestUtils.setField(legacy, "endedAt", Instant.now());
        assertThat(legacy.getStatus()).isEqualTo(SessionStatus.ENDED);
        assertThatThrownBy(() -> StudySession.scheduled("x", "y", "ABC234", TEACHER, 30, null, null, START,
                START.plusSeconds(60))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> StudySession.scheduled("x", "y", "ABC234", TEACHER, 30, 5L, null, START, START))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
