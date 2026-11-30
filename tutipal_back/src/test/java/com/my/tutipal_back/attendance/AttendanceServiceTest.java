package com.my.tutipal_back.attendance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import com.my.tutipal_back.attendance.AttendanceDtos.AttendeeResponse;
import com.my.tutipal_back.attendance.AttendanceDtos.MyAttendanceResponse;
import com.my.tutipal_back.attendance.AttendanceDtos.SessionAttendanceResponse;
import com.my.tutipal_back.attendance.AttendanceStore.HistoryRow;
import com.my.tutipal_back.attendance.AttendanceStore.Row;
import com.my.tutipal_back.attendance.AttendanceStore.SessionTimes;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.common.realtime.Presence;
import com.my.tutipal_back.sessions.service.StudySessionService;
import com.my.tutipal_back.users.entity.User;
import com.my.tutipal_back.users.service.UserService;

/** PT-135: roster (absent included, withdrawn name, removed students), teacher-only access, retention cut-off. */
class AttendanceServiceTest {

    private static final long TEACHER = 1L;
    private static final long SESSION = 10L;
    private static final Instant START = Instant.parse("2026-11-30T01:00:00Z");
    private static final Instant NOW = START.plus(Duration.ofHours(1));

    private final AttendanceStore store = mock(AttendanceStore.class);
    private final StudySessionService sessions = mock(StudySessionService.class);
    private final UserService users = mock(UserService.class);
    private final Presence presence = mock(Presence.class);
    private final AttendanceProperties properties = AttendanceProperties.defaults();
    private final AttendanceService service = new AttendanceService(store,
            new AttendancePolicy(properties, Clock.fixed(NOW, ZoneOffset.UTC)), properties, sessions, users, presence);

    @Test
    void rosterListsPresentLateAbsentAndRemovedStudents() {
        when(store.sessionTimes(SESSION)).thenReturn(Optional.of(new SessionTimes(START, null)));
        when(store.roster(SESSION)).thenReturn(List.of(
                new Row(2L, true, START.plusSeconds(60), null, NOW.minus(Duration.ofMinutes(30)), 600),
                new Row(3L, true, START.plus(Duration.ofMinutes(25)), NOW.minus(Duration.ofMinutes(5)), null, 1200),
                new Row(4L, true, null, null, null, 0),
                new Row(5L, false, START, START.plus(Duration.ofMinutes(3)), null, 180)));
        when(users.namesOf(any())).thenReturn(Map.of(2L, "가영", 3L, User.WITHDRAWN_NAME, 4L, "다솜"));
        when(presence.isOnline(SESSION, 2L)).thenReturn(true);
        when(presence.isOnline(SESSION, 5L)).thenReturn(true);    // removed but tab still subscribed: not in class

        SessionAttendanceResponse r = service.roster(TEACHER, SESSION);

        verify(sessions).requireTeacherOf(TEACHER, SESSION);
        assertThat(r.startedAt()).isEqualTo(START);
        assertThat(r.lateAfterMinutes()).isEqualTo(10);
        assertThat(r.students()).containsExactly(
                new AttendeeResponse(2L, "가영", AttendanceStatus.PRESENT, START.plusSeconds(60), null, 40, true, true),
                new AttendeeResponse(3L, User.WITHDRAWN_NAME, AttendanceStatus.LATE, START.plus(Duration.ofMinutes(25)),
                        NOW.minus(Duration.ofMinutes(5)), 20, false, true),
                new AttendeeResponse(4L, "다솜", AttendanceStatus.ABSENT, null, null, 0, false, true),
                new AttendeeResponse(5L, "(알 수 없음)", AttendanceStatus.PRESENT, START,
                        START.plus(Duration.ofMinutes(3)), 3, false, false));
    }

    @Test
    void inClassFollowsLivePresenceEvenBeforeTheRowIsReopened() {
        // re-joined on a tab that stayed subscribed: the stored interval is still closed for up to one sweep
        when(store.sessionTimes(SESSION)).thenReturn(Optional.of(new SessionTimes(START, null)));
        when(store.roster(SESSION)).thenReturn(List.of(
                new Row(2L, true, START, START.plusSeconds(120), null, 120)));
        when(users.namesOf(any())).thenReturn(Map.of(2L, "가영"));
        when(presence.isOnline(SESSION, 2L)).thenReturn(true);

        assertThat(service.roster(TEACHER, SESSION).students().get(0).inClass()).isTrue();
    }

    @Test
    void nonTeacherIsRejectedBeforeAnyRead() {
        doThrow(new ApiException(HttpStatus.FORBIDDEN, "이 방의 선생님만 할 수 있어요"))
                .when(sessions).requireTeacherOf(2L, SESSION);

        assertThatThrownBy(() -> service.roster(2L, SESSION))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
        verify(store, never()).roster(anyLong());
    }

    @Test
    void endedClassPastRetentionIsGone() {
        when(store.sessionTimes(SESSION)).thenReturn(Optional.of(
                new SessionTimes(START.minus(Duration.ofDays(100)), NOW.minus(Duration.ofDays(91)))));

        assertThatThrownBy(() -> service.roster(TEACHER, SESSION))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.GONE));
        verify(store, never()).roster(anyLong());
    }

    @Test
    void endedClassStopsCountingAnOpenIntervalAtTheEnd() {
        Instant ended = START.plus(Duration.ofMinutes(20));
        when(store.sessionTimes(SESSION)).thenReturn(Optional.of(new SessionTimes(START, ended)));
        when(store.roster(SESSION)).thenReturn(List.of(new Row(2L, true, START, null, START, 0)));
        when(users.namesOf(any())).thenReturn(Map.of(2L, "가영"));

        AttendeeResponse a = service.roster(TEACHER, SESSION).students().get(0);
        assertThat(a.dwellMinutes()).isEqualTo(20);
        assertThat(a.inClass()).isFalse();
    }

    @Test
    void historyUsesTheRetentionCutoffAndComputesStatus() {
        Instant cutoff = NOW.minus(Duration.ofDays(90));
        when(store.history(5L, cutoff, AttendanceService.HISTORY_LIMIT)).thenReturn(List.of(
                new HistoryRow(10L, "3주차", START, null, START.plus(Duration.ofMinutes(11)), null, 125),
                new HistoryRow(9L, "2주차", START.minus(Duration.ofDays(7)), START.minus(Duration.ofDays(7)), null,
                        null, 0)));

        List<MyAttendanceResponse> mine = service.history(5L);

        assertThat(mine).containsExactly(
                new MyAttendanceResponse(10L, "3주차", START, null, AttendanceStatus.LATE,
                        START.plus(Duration.ofMinutes(11)), 2),
                new MyAttendanceResponse(9L, "2주차", START.minus(Duration.ofDays(7)), START.minus(Duration.ofDays(7)),
                        AttendanceStatus.ABSENT, null, 0));
    }
}
