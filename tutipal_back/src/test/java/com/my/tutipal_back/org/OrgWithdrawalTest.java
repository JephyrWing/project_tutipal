package com.my.tutipal_back.org;

import static org.mockito.ArgumentMatchers.anyLong;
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
import java.util.Optional;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import com.my.tutipal_back.org.OrgStore.MemberRow;
import com.my.tutipal_back.org.OrgStore.OwnedRoom;
import com.my.tutipal_back.sessions.service.StudySessionService;

/**
 * PT-134 withdrawal of an org member: unstarted rooms they own move to an ACTIVE org admin (audited) or, with no admin,
 * are CANCELLED so the slot can be re-created; their roster rows become REMOVED (teacher rows also leave their
 * courses); the persistence context is flushed last so the withdrawal's JDBC "owned open rooms" query sees it.
 */
class OrgWithdrawalTest {

    private static final long USER = 7L;
    private static final long ADMIN = 9L;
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
        withdrawal = new OrgWithdrawal(store, sessions, entityManager, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void roomsGoToAnOrgAdminOrAreCancelledAndRosterRowsAreRemovedBeforeTheFlush() {
        when(store.unstartedOrgRoomsOwnedBy(USER, NOW)).thenReturn(List.of(new OwnedRoom(41L, 1L),
                new OwnedRoom(42L, 2L)));
        when(store.firstActiveAdmin(1L, USER)).thenReturn(Optional.of(ADMIN));
        when(store.firstActiveAdmin(2L, USER)).thenReturn(Optional.empty());
        when(sessions.transferOrgOwner(41L, ADMIN)).thenReturn(true);
        when(sessions.cancelScheduled(42L)).thenReturn(true);
        when(store.liveMembershipsOf(USER)).thenReturn(List.of(
                new MemberRow(200L, 1L, USER, OrgRole.ORG_TEACHER, null, "선생님", OrgMemberStatus.ACTIVE, null, NOW,
                        NOW),
                new MemberRow(300L, 2L, USER, OrgRole.ORG_STUDENT, null, "학생", OrgMemberStatus.ACTIVE, null, NOW,
                        NOW)));

        withdrawal.releaseOf(USER);

        InOrder order = inOrder(sessions, store, entityManager);
        order.verify(sessions).transferOrgOwner(41L, ADMIN);
        order.verify(store).audit(eq(1L), isNull(), eq(OrgAudit.SESSION_OWNER_TRANSFERRED), eq(OrgAudit.SESSION),
                eq(41L), anyString(), eq(NOW));
        order.verify(sessions).cancelScheduled(42L);
        order.verify(store).audit(eq(2L), isNull(), eq(OrgAudit.OCCURRENCE_CANCELLED), eq(OrgAudit.SESSION),
                eq(42L), anyString(), eq(NOW));
        order.verify(store).clearTeacher(200L, NOW);
        order.verify(store).remove(200L, NOW);
        order.verify(store).remove(300L, NOW);
        order.verify(entityManager).flush();
        verify(store, never()).clearTeacher(300L, NOW);
        verify(sessions, never()).cancelScheduled(41L);
    }

    @Test
    void nothingToReleaseStillFlushes() {
        when(store.unstartedOrgRoomsOwnedBy(USER, NOW)).thenReturn(List.of());
        when(store.liveMembershipsOf(USER)).thenReturn(List.of());

        withdrawal.releaseOf(USER);

        verify(sessions, never()).transferOrgOwner(anyLong(), anyLong());
        verify(entityManager).flush();
    }
}
