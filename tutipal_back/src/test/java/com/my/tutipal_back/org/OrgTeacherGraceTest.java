package com.my.tutipal_back.org;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import com.my.tutipal_back.org.OrgStore.CourseRef;
import com.my.tutipal_back.org.OrgStore.RoomRef;
import com.my.tutipal_back.sessions.service.StudySessionService;

/**
 * PT-146 (PM 2026-11-30): a teacherless course's SCHEDULED rooms wait 3 days. The scheduler opens a room only after
 * locking its course and seeing a teacher; expiry re-checks the mark under the course lock and cancels only rooms
 * that are still SCHEDULED, once the grace is over or the room's end time passed.
 */
class OrgTeacherGraceTest {

    private static final Instant NOW = Instant.parse("2026-11-30T10:00:00Z");
    private static final long ORG = 1L;
    private static final long COURSE = 500L;
    private static final long ROOM = 41L;

    private final OrgStore store = mock(OrgStore.class);
    private final StudySessionService sessions = mock(StudySessionService.class);
    private final OrgTeacherGrace grace = new OrgTeacherGrace(store, sessions, OrgProperties.defaults());

    private void room(Instant end) {
        when(store.room(ROOM)).thenReturn(Optional.of(new RoomRef(ROOM, ORG, COURSE, end)));
    }

    @Test
    void startMarksAuditsNewlyWaitingCoursesAndDetachesThePreviousOwnerOfUnopenedRooms() {
        when(store.markTeacherMissing(List.of(COURSE, 501L), NOW)).thenReturn(List.of(new CourseRef(COURSE, ORG)));
        when(store.teacherlessScheduledSessions(List.of(COURSE, 501L))).thenReturn(List.of(ROOM));

        grace.start(List.of(COURSE, 501L), 10L, "why", NOW);

        verify(store).audit(ORG, 10L, OrgAudit.COURSE_TEACHER_MISSING, OrgAudit.COURSE, COURSE, "why", NOW);
        verify(store, never()).audit(anyLong(), any(), eq(OrgAudit.COURSE_TEACHER_MISSING), any(), eq(501L), any(),
                any());
        verify(sessions).detachScheduledOwner(ROOM);
        verify(sessions, never()).cancelIfScheduled(any());
    }

    @Test
    void endAuditsOnlyCoursesThatWereWaiting() {
        when(store.clearTeacherMissing(List.of(COURSE), NOW)).thenReturn(List.of());

        grace.end(List.of(COURSE), 10L, "why", NOW);

        verify(store, never()).audit(anyLong(), any(), any(), any(), anyLong(), any(), any());
    }

    @Test
    void schedulerDoesNotOpenARoomWhoseCourseHasNoTeacher() {
        room(NOW.plus(Duration.ofHours(1)));
        when(store.lockTeacherMissingSince(COURSE, true)).thenReturn(NOW.minus(Duration.ofHours(1)));

        assertThat(grace.open(ROOM)).isFalse();

        verify(sessions, never()).openScheduled(any());
    }

    @Test
    void schedulerOpensARoomOfATaughtCourseAfterLockingTheCourse() {
        room(NOW.plus(Duration.ofHours(1)));
        when(sessions.openScheduled(ROOM)).thenReturn(true);

        assertThat(grace.open(ROOM)).isTrue();

        InOrder order = inOrder(store, sessions);
        order.verify(store).lockTeacherMissingSince(COURSE, true);
        order.verify(sessions).openScheduled(ROOM);
    }

    @Test
    void expiryCancelsAStillScheduledRoomOnceTheThreeDaysPassed() {
        room(NOW.plus(Duration.ofDays(2)));
        when(store.lockTeacherMissingSince(COURSE, false)).thenReturn(NOW.minus(Duration.ofDays(3)));
        when(sessions.cancelIfScheduled(ROOM)).thenReturn(true);

        assertThat(grace.expire(ROOM, NOW)).isTrue();

        verify(store).audit(ORG, null, OrgAudit.OCCURRENCE_CANCELLED, OrgAudit.SESSION, ROOM,
                "담당 선생님 미지정 3일 경과", NOW);
    }

    @Test
    void expiryWaitsWhileTheGraceRunsAndTheRoomHasNotEnded() {
        room(NOW.plus(Duration.ofDays(2)));
        when(store.lockTeacherMissingSince(COURSE, false)).thenReturn(NOW.minus(Duration.ofDays(3)).plusSeconds(1));

        assertThat(grace.expire(ROOM, NOW)).isFalse();

        verify(sessions, never()).cancelIfScheduled(any());
    }

    @Test
    void aTeacherlessRoomWhoseEndTimePassesDuringTheGraceIsCancelledNotEnded() {
        room(NOW.minus(Duration.ofMinutes(1)));
        when(store.lockTeacherMissingSince(COURSE, false)).thenReturn(NOW.minus(Duration.ofHours(5)));
        when(sessions.cancelIfScheduled(ROOM)).thenReturn(true);

        assertThat(grace.expire(ROOM, NOW)).isTrue();

        verify(store).audit(eq(ORG), isNull(), eq(OrgAudit.OCCURRENCE_CANCELLED), eq(OrgAudit.SESSION), eq(ROOM),
                eq(OrgTeacherGrace.ENDED_REASON), eq(NOW));
        verify(sessions, never()).endScheduled(any());
    }

    @Test
    void expirySkipsCoursesThatGotATeacherAndRoomsThatAreNoLongerScheduled() {
        room(NOW.minus(Duration.ofMinutes(1)));
        // a teacher was assigned in the meantime: the mark is gone under the lock
        when(store.lockTeacherMissingSince(COURSE, false)).thenReturn(null);
        assertThat(grace.expire(ROOM, NOW)).isFalse();
        verify(sessions, never()).cancelIfScheduled(any());

        // still waiting, but the room is OPEN / already cancelled (re-checked under the session lock)
        when(store.lockTeacherMissingSince(COURSE, false)).thenReturn(NOW.minus(Duration.ofDays(4)));
        when(sessions.cancelIfScheduled(ROOM)).thenReturn(false);
        assertThat(grace.expire(ROOM, NOW)).isFalse();
        verify(store, never()).audit(anyLong(), any(), anyString(), any(), anyLong(), any(), any());
    }

    @Test
    void endingAnOverdueRoomWhoseCourseJustLostItsTeacherCancelsItInstead() {
        room(NOW.minus(Duration.ofMinutes(1)));
        when(store.lockTeacherMissingSince(COURSE, true)).thenReturn(NOW.minusSeconds(5));
        when(sessions.cancelIfScheduled(ROOM)).thenReturn(true);

        assertThat(grace.endDue(ROOM, NOW)).isTrue();

        verify(store).audit(ORG, null, OrgAudit.OCCURRENCE_CANCELLED, OrgAudit.SESSION, ROOM,
                OrgTeacherGrace.ENDED_REASON, NOW);
        verify(sessions, never()).endScheduled(any());
    }

    @Test
    void endingAnOverdueRoomOtherwiseUsesTheNormalEnd() {
        room(NOW.minus(Duration.ofMinutes(1)));
        when(sessions.endScheduled(ROOM)).thenReturn(true);
        // taught course
        assertThat(grace.endDue(ROOM, NOW)).isTrue();
        // waiting course, but the room is already OPEN: it is ended like any open room
        when(store.lockTeacherMissingSince(COURSE, true)).thenReturn(NOW.minusSeconds(5));
        when(sessions.cancelIfScheduled(ROOM)).thenReturn(false);
        assertThat(grace.endDue(ROOM, NOW)).isTrue();

        InOrder order = inOrder(store, sessions);
        order.verify(store).lockTeacherMissingSince(COURSE, true);
        order.verify(sessions).endScheduled(ROOM);
        verify(store, never()).audit(anyLong(), any(), anyString(), any(), anyLong(), any(), any());
    }

    @Test
    void deleteAtIsTheMarkPlusTheGrace() {
        assertThat(grace.deleteAt(NOW)).isEqualTo(NOW.plus(Duration.ofDays(3)));
        assertThat(grace.graceStartedBy(NOW)).isEqualTo(NOW.minus(Duration.ofDays(3)));
    }
}
