package com.my.tutipal_back.sessions.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.sessions.dto.UpdateSettingsRequest;
import com.my.tutipal_back.sessions.entity.SessionRole;
import com.my.tutipal_back.sessions.entity.SessionStatus;
import com.my.tutipal_back.sessions.entity.StudySession;

/**
 * PT-59 (WBS-TUT-0111) ownership rejections. Room authority comes only from the participant row of that room
 * (TEACHER = the room owner, study_sessions.owner_id). Being a teacher of another room, being an ORG_ADMIN of the
 * room's org, or still being named in owner_id after the teacher row is gone gives nothing: outsiders get 404 (the room
 * is not revealed), a student of the room gets 403, and a rejected call changes nothing.
 */
class SessionOwnershipRejectionTest {

    private static final long ROOM_A = 100L;
    private static final long ROOM_B = 200L;
    private static final long ORG_ROOM = 300L;
    private static final long ORG_ID = 5L;

    private static final long TEACHER_A = 1L;
    private static final long TEACHER_B = 2L;
    private static final long STUDENT_B = 3L;
    private static final long ORG_ADMIN = 4L;      // org_members.org_role = ORG_ADMIN of ORG_ID, no room participation
    private static final long ORG_TEACHER = 6L;    // owner of ORG_ROOM
    private static final long NEW_ORG_TEACHER = 7L;

    private final UpdateSettingsRequest settings = new UpdateSettingsRequest("파이썬", 5, true, true);
    private InMemoryRooms rooms;
    private StudySessionService service;
    private StudySession roomB;
    private StudySession orgRoom;

    @BeforeEach
    void setUp() {
        rooms = new InMemoryRooms();
        service = rooms.service;
        rooms.personalRoom(ROOM_A, TEACHER_A);
        roomB = rooms.personalRoom(ROOM_B, TEACHER_B);
        rooms.student(ROOM_B, STUDENT_B);
        orgRoom = rooms.openOrgRoom(ORG_ROOM, ORG_TEACHER, ORG_ID);
    }

    @Test
    void teacherOfAnotherRoomIsAnOutsiderOnSomeoneElsesRoom() {
        assertEveryTeacherActionIs(TEACHER_A, ROOM_B, HttpStatus.NOT_FOUND);
        assertStatus(() -> service.get(TEACHER_A, ROOM_B), HttpStatus.NOT_FOUND);
        assertStatus(() -> service.requireActiveRole(TEACHER_A, ROOM_B), HttpStatus.NOT_FOUND);
        assertThat(service.roleOf(TEACHER_A, ROOM_B)).isEmpty();

        assertRoomBUntouched();
    }

    @Test
    void teacherWhoJoinedAnotherRoomAsStudentGetsForbiddenThere() {
        rooms.student(ROOM_B, TEACHER_A);

        assertEveryTeacherActionIs(TEACHER_A, ROOM_B, HttpStatus.FORBIDDEN);
        assertThat(service.roleOf(TEACHER_A, ROOM_B)).contains(SessionRole.STUDENT);
        assertRoomBUntouched();
    }

    @Test
    void kickCannotReachAParticipantOfAnotherRoomThroughOwnRoomId() {
        // IDOR: the teacher of room A sends room A's id with a user id that belongs to room B.
        assertStatus(() -> service.kick(TEACHER_A, ROOM_A, STUDENT_B), HttpStatus.NOT_FOUND);

        assertThat(rooms.isMember(ROOM_B, STUDENT_B)).isTrue();
        assertThat(rooms.isBlocked(ROOM_A, STUDENT_B)).isFalse();
        assertThat(rooms.isBlocked(ROOM_B, STUDENT_B)).isFalse();
        verify(rooms.events, never()).toUser(anyLong(), anyString(), any());
    }

    @Test
    void teacherCannotKickTheOwnerTeacher() {
        assertStatus(() -> service.kick(TEACHER_B, ROOM_B, TEACHER_B), HttpStatus.BAD_REQUEST);
        assertThat(rooms.isMember(ROOM_B, TEACHER_B)).isTrue();
    }

    @Test
    void orgAdminIsNotTreatedAsTheRoomOwner() {
        // PT-134: ORG_ADMIN manages the org (courses, roster, attendance) but is never a room owner or participant.
        assertEveryTeacherActionIs(ORG_ADMIN, ORG_ROOM, HttpStatus.NOT_FOUND);
        assertStatus(() -> service.get(ORG_ADMIN, ORG_ROOM), HttpStatus.NOT_FOUND);
        assertStatus(() -> service.requireActiveRole(ORG_ADMIN, ORG_ROOM), HttpStatus.NOT_FOUND);
        assertStatus(() -> service.chatSettings(ORG_ADMIN, ORG_ROOM), HttpStatus.NOT_FOUND);
        assertThat(service.roleOf(ORG_ADMIN, ORG_ROOM)).isEmpty();

        assertThat(orgRoom.isEnded()).isFalse();
        assertThat(orgRoom.getOwnerId()).isEqualTo(ORG_TEACHER);
    }

    @Test
    void previousOwnerLosesEveryTeacherRightAfterOwnerTransfer() {
        assertThat(service.transferOrgOwner(ORG_ROOM, NEW_ORG_TEACHER)).isTrue();

        assertThat(orgRoom.getOwnerId()).isEqualTo(NEW_ORG_TEACHER);
        assertEveryTeacherActionIs(ORG_TEACHER, ORG_ROOM, HttpStatus.NOT_FOUND);
        assertThat(service.roleOf(ORG_TEACHER, ORG_ROOM)).isEmpty();
        service.requireTeacherOf(NEW_ORG_TEACHER, ORG_ROOM);
        assertThat(orgRoom.isEnded()).isFalse();
    }

    @Test
    void ownerIdAloneGivesNoTeacherRightOnceTheTeacherRowIsDetached() {
        // PT-146 grace: owner_id still names the old teacher of an unopened room, but the TEACHER row is removed.
        StudySession scheduled = rooms.openOrgRoom(400L, ORG_TEACHER, ORG_ID);
        ReflectionTestUtils.setField(scheduled, "status", SessionStatus.SCHEDULED);

        assertThat(service.detachScheduledOwner(400L)).isTrue();

        assertThat(scheduled.getOwnerId()).isEqualTo(ORG_TEACHER);
        assertEveryTeacherActionIs(ORG_TEACHER, 400L, HttpStatus.NOT_FOUND);
    }

    @Test
    void kickedStudentCannotComeBackByInviteCode() {
        service.kick(TEACHER_B, ROOM_B, STUDENT_B);
        when(rooms.sessions.findByInviteCode(roomB.getInviteCode()))
                .thenReturn(Optional.of(roomB));

        assertStatus(() -> service.join(STUDENT_B, roomB.getInviteCode()), HttpStatus.FORBIDDEN);
        assertThat(rooms.isMember(ROOM_B, STUDENT_B)).isFalse();
        assertStatus(() -> service.requireActiveRole(STUDENT_B, ROOM_B), HttpStatus.NOT_FOUND);
    }

    private void assertEveryTeacherActionIs(long actor, long room, HttpStatus status) {
        assertStatus(() -> service.participants(actor, room), status);
        assertStatus(() -> service.updateSettings(actor, room, settings), status);
        assertStatus(() -> service.updateAiRetention(actor, room, 0), status);
        assertStatus(() -> service.end(actor, room), status);
        assertStatus(() -> service.kick(actor, room, STUDENT_B), status);
        assertStatus(() -> service.requireTeacherOf(actor, room), status);
    }

    private void assertRoomBUntouched() {
        assertThat(roomB.isEnded()).isFalse();
        assertThat(roomB.getTopic()).isEqualTo("자바");
        assertThat(roomB.getAiRetentionDays()).isEqualTo(30);
        assertThat(rooms.isMember(ROOM_B, STUDENT_B)).isTrue();
        assertThat(rooms.isBlocked(ROOM_B, STUDENT_B)).isFalse();
        verify(rooms.events, never()).toSession(anyLong(), anyString(), any());
        verify(rooms.publisher, never()).publishEvent(any(Object.class));
    }

    private static void assertStatus(ThrowingCallable call, HttpStatus status) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.getStatus()).isEqualTo(status));
    }
}
