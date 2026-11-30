package com.my.tutipal_back.org;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import com.my.tutipal_back.org.OrgStore.CourseRef;
import com.my.tutipal_back.org.OrgStore.MemberRow;
import com.my.tutipal_back.org.OrgStore.OwnedRoom;
import com.my.tutipal_back.sessions.service.StudySessionService;

/**
 * PT-134/PT-146 withdrawal of an org member: the courses they taught (and the courses of SCHEDULED rooms they own)
 * start the teacher grace instead of cancelling those rooms (never handed to an org admin, PM 2026-11-30); their
 * roster rows become REMOVED (teacher rows also leave their courses); lock order member rows → course rows → session
 * rows; the persistence context is flushed last so the withdrawal's JDBC "owned open rooms" query sees it.
 */
class OrgWithdrawalTest {

    private static final long USER = 7L;
    private static final Instant NOW = Instant.parse("2026-11-30T00:00:00Z");

    private OrgStore store;
    private StudySessionService sessions;
    private EntityManager entityManager;
    private OrgWithdrawal withdrawal;

    @BeforeEach
    void setUp() {
        store = mock(OrgStore.class);
        sessions = mock(StudySessionService.class);
        entityManager = mock(EntityManager.class);
        withdrawal = new OrgWithdrawal(store, new OrgTeacherGrace(store, sessions, OrgProperties.defaults()),
                sessions, entityManager, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void unopenedRoomsWaitInTheGraceNeverHandedToAnAdminAndRosterRowsAreRemovedBeforeTheFlush() {
        when(store.liveMembershipsOf(USER)).thenReturn(List.of(
                new MemberRow(200L, 1L, USER, OrgRole.ORG_TEACHER, null, "선생님", OrgMemberStatus.ACTIVE, null, NOW,
                        NOW),
                new MemberRow(300L, 2L, USER, OrgRole.ORG_STUDENT, null, "학생", OrgMemberStatus.ACTIVE, null, NOW,
                        NOW)));
        when(store.coursesTaughtBy(200L)).thenReturn(List.of(500L));
        // 41 belongs to the taught course; 42 is a room of a course already waiting for a teacher (owner kept)
        when(store.scheduledOrgRoomsOwnedBy(USER)).thenReturn(List.of(new OwnedRoom(41L, 1L, 500L),
                new OwnedRoom(42L, 2L, 400L)));
        when(store.markTeacherMissing(List.of(400L, 500L), NOW)).thenReturn(List.of(new CourseRef(500L, 1L)));
        when(store.teacherlessScheduledSessions(List.of(400L, 500L))).thenReturn(List.of(41L, 42L));

        withdrawal.releaseOf(USER);

        InOrder order = inOrder(sessions, store, entityManager);
        order.verify(store).liveMembershipsOf(USER);
        order.verify(store).lockCourses(List.of(400L, 500L));
        order.verify(store).clearTeacher(200L, NOW);
        order.verify(store).markTeacherMissing(List.of(400L, 500L), NOW);
        order.verify(store).audit(eq(1L), isNull(), eq(OrgAudit.COURSE_TEACHER_MISSING), eq(OrgAudit.COURSE),
                eq(500L), anyString(), eq(NOW));
        order.verify(sessions).detachScheduledOwner(41L);
        order.verify(sessions).detachScheduledOwner(42L);
        order.verify(store).remove(200L, NOW);
        order.verify(store).remove(300L, NOW);
        order.verify(entityManager).flush();
        verify(store, never()).clearTeacher(300L, NOW);
        verify(sessions, never()).cancelIfScheduled(any());
        verify(sessions, never()).transferOrgOwner(any(), any());
    }

    @Test
    void anOrgRoomWithoutACourseIsStillCancelled() {
        when(store.liveMembershipsOf(USER)).thenReturn(List.of());
        when(store.scheduledOrgRoomsOwnedBy(USER)).thenReturn(List.of(new OwnedRoom(43L, 1L, null)));
        when(sessions.cancelIfScheduled(43L)).thenReturn(true);

        withdrawal.releaseOf(USER);

        verify(sessions).cancelIfScheduled(43L);
        verify(store).audit(eq(1L), isNull(), eq(OrgAudit.OCCURRENCE_CANCELLED), eq(OrgAudit.SESSION), eq(43L),
                anyString(), eq(NOW));
        verify(entityManager).flush();
    }

    @Test
    void nothingToReleaseStillFlushes() {
        when(store.scheduledOrgRoomsOwnedBy(USER)).thenReturn(List.of());
        when(store.liveMembershipsOf(USER)).thenReturn(List.of());

        withdrawal.releaseOf(USER);

        verify(sessions, never()).cancelIfScheduled(any());
        verify(sessions, never()).detachScheduledOwner(any());
        verify(entityManager).flush();
    }
}
