package com.my.tutipal_back.org;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import com.my.tutipal_back.sessions.service.StudySessionService;

/**
 * PT-134 scheduler: cancels teacherless rooms whose grace (or end time) passed (PT-146), then ends overdue rooms, then
 * opens rooms starting within open-before through the grace check; one failure is isolated.
 */
class OrgScheduleJobTest {

    private static final Instant NOW = Instant.parse("2026-11-30T10:00:00Z");

    private final OrgStore store = mock(OrgStore.class);
    private final StudySessionService sessions = mock(StudySessionService.class);
    private final OrgTeacherGrace grace = mock(OrgTeacherGrace.class);
    private final OrgProperties properties = new OrgProperties(Duration.ofDays(14), Duration.ofMinutes(15),
            Duration.ofMinutes(1), 200, Duration.ofDays(3));
    private final OrgScheduleJob job = new OrgScheduleJob(store, sessions, grace, properties,
            Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void cancelsExpiredTeacherlessRoomsThenEndsOverdueRoomsThenOpensRoomsStartingWithinOpenBefore() {
        Instant graceStartedBy = NOW.minus(Duration.ofDays(3));
        when(grace.graceStartedBy(NOW)).thenReturn(graceStartedBy);
        when(store.teacherlessDueToCancel(graceStartedBy, NOW, OrgScheduleJob.BATCH)).thenReturn(List.of(7L, 8L));
        when(grace.expire(7L, NOW)).thenReturn(true);
        when(grace.expire(8L, NOW)).thenThrow(new IllegalStateException("db"));
        when(store.dueToEnd(NOW, OrgScheduleJob.BATCH)).thenReturn(List.of(1L, 2L));
        when(store.dueToOpen(NOW.plus(Duration.ofMinutes(15)), OrgScheduleJob.BATCH)).thenReturn(List.of(3L, 4L));
        when(sessions.endScheduled(1L)).thenReturn(true);
        when(sessions.endScheduled(2L)).thenThrow(new IllegalStateException("db"));
        when(grace.open(3L)).thenReturn(true);
        when(grace.open(4L)).thenReturn(false);

        int[] result = job.run();

        assertThat(result).containsExactly(1, 1, 1);
        InOrder order = inOrder(sessions, grace);
        order.verify(grace).expire(7L, NOW);
        order.verify(grace).expire(8L, NOW);
        order.verify(sessions).endScheduled(1L);
        order.verify(sessions).endScheduled(2L);
        // rooms are opened only through the grace check (a teacherless course's room stays closed)
        order.verify(grace).open(3L);
        order.verify(grace).open(4L);
    }

    @Test
    void scheduledRunSwallowsStoreFailures() {
        when(store.teacherlessDueToCancel(null, NOW, OrgScheduleJob.BATCH))
                .thenThrow(new IllegalStateException("db down"));

        job.scheduledRun();
    }

    @Test
    void invalidPropertiesStopStartup() {
        assertThatThrownBy(() -> new OrgProperties(Duration.ZERO, Duration.ofMinutes(10), Duration.ofMinutes(1), 200,
                Duration.ofDays(3))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OrgProperties(Duration.ofDays(1), Duration.ofMinutes(-1), Duration.ofMinutes(1),
                200, Duration.ofDays(3))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OrgProperties(Duration.ofDays(1), Duration.ofMinutes(10), Duration.ofMinutes(1),
                200, Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThat(OrgProperties.defaults().teacherGrace()).isEqualTo(Duration.ofDays(3));
    }
}
