package com.my.tutipal_back.attendance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import com.my.tutipal_back.attendance.AttendanceStore.OccurrenceRow;
import com.my.tutipal_back.attendance.AttendanceStore.OrgStudent;
import com.my.tutipal_back.attendance.AttendanceStore.Row;
import com.my.tutipal_back.attendance.OrgAttendanceDtos.AttendanceCounts;
import com.my.tutipal_back.attendance.OrgAttendanceDtos.CourseAttendance;
import com.my.tutipal_back.attendance.OrgAttendanceDtos.OccurrenceAttendance;
import com.my.tutipal_back.attendance.OrgAttendanceDtos.OccurrenceSummary;
import com.my.tutipal_back.attendance.OrgAttendanceDtos.OrgAttendee;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.org.OrgAccess;
import com.my.tutipal_back.org.OrgRole;
import com.my.tutipal_back.sessions.entity.SessionStatus;
import com.my.tutipal_back.users.entity.User;

/**
 * PT-147: ORG_ADMIN attendance — counts and roster (org display names, withdrawn anonymized), ORG_ADMIN only (403
 * before any read), course / occurrence of another org or course 404, retention 410 / expired, not-held occurrences,
 * period defaults and bounds.
 */
class OrgAttendanceServiceTest {

    private static final long ADMIN = 1L;
    private static final long ORG = 7L;
    private static final long COURSE = 70L;
    private static final long SESSION = 700L;
    private static final Instant START = Instant.parse("2026-11-30T01:00:00Z");
    private static final Instant NOW = START.plus(Duration.ofHours(2));

    private final AttendanceStore store = mock(AttendanceStore.class);
    private final OrgAccess access = mock(OrgAccess.class);
    private final AttendanceProperties properties = AttendanceProperties.defaults();
    private final OrgAttendanceService service = new OrgAttendanceService(store,
            new AttendancePolicy(properties, Clock.fixed(NOW, ZoneOffset.UTC)), access);

    @BeforeEach
    void courseExists() {
        when(store.courseInOrg(ORG, COURSE)).thenReturn(true);
        when(store.orgTimeZone(ORG)).thenReturn(Optional.of("Asia/Seoul"));
    }

    private static OccurrenceRow occ(long id, SessionStatus status, Instant start, Instant endedAt, boolean attended) {
        return new OccurrenceRow(id, COURSE, status, start, start.plus(Duration.ofMinutes(50)), start, endedAt,
                attended);
    }

    private static List<Row> fourStudents() {
        return List.of(
                new Row(2L, true, START.plusSeconds(60), START.plus(Duration.ofMinutes(50)), null, 2940),
                new Row(3L, true, START.plus(Duration.ofMinutes(25)), null, null, 1500),
                new Row(4L, true, null, null, null, 0),
                new Row(5L, false, START, START.plus(Duration.ofMinutes(3)), null, 180));
    }

    @Test
    void occurrenceListsStudentsWithOrgNamesAndCounts() {
        Instant ended = START.plus(Duration.ofMinutes(50));
        when(store.orgOccurrence(ORG, COURSE, SESSION))
                .thenReturn(Optional.of(occ(SESSION, SessionStatus.ENDED, START, ended, true)));
        when(store.roster(SESSION)).thenReturn(fourStudents());
        when(store.orgStudents(eq(ORG), any())).thenReturn(Map.of(
                2L, new OrgStudent(2L, 21L, "김가영", "account-name", false),
                3L, new OrgStudent(3L, 31L, "실명 남은 행", User.WITHDRAWN_NAME, true),
                4L, new OrgStudent(4L, null, null, "다솜", false)));

        OccurrenceAttendance r = service.occurrence(ADMIN, ORG, COURSE, SESSION);

        verify(access).requireOrgRole(ADMIN, ORG, OrgRole.ORG_ADMIN);
        assertThat(r.held()).isTrue();
        assertThat(r.status()).isEqualTo(SessionStatus.ENDED);
        assertThat(r.startedAt()).isEqualTo(START);
        assertThat(r.endedAt()).isEqualTo(ended);
        assertThat(r.lateAfterMinutes()).isEqualTo(10);
        assertThat(r.counts()).isEqualTo(new AttendanceCounts(2, 1, 1, 4));
        assertThat(r.students()).containsExactly(
                new OrgAttendee(2L, 21L, "김가영", AttendanceStatus.PRESENT, START.plusSeconds(60), 49, true),
                new OrgAttendee(3L, null, User.WITHDRAWN_NAME, AttendanceStatus.LATE,
                        START.plus(Duration.ofMinutes(25)), 25, true),
                new OrgAttendee(4L, null, "다솜", AttendanceStatus.ABSENT, null, 0, true),
                new OrgAttendee(5L, null, "(알 수 없음)", AttendanceStatus.PRESENT, START, 3, false));
    }

    @Test
    void openIntervalOfARunningClassCountsUpToNow() {
        when(store.orgOccurrence(ORG, COURSE, SESSION))
                .thenReturn(Optional.of(occ(SESSION, SessionStatus.OPEN, START, null, true)));
        when(store.roster(SESSION)).thenReturn(List.of(new Row(2L, true, START, null, NOW.minusSeconds(600), 0)));
        when(store.orgStudents(eq(ORG), any())).thenReturn(Map.of(2L, new OrgStudent(2L, 21L, "김가영", "a", false)));

        OccurrenceAttendance r = service.occurrence(ADMIN, ORG, COURSE, SESSION);

        assertThat(r.students().getFirst().dwellMinutes()).isEqualTo(10);
        assertThat(r.counts()).isEqualTo(new AttendanceCounts(1, 0, 0, 1));
    }

    @Test
    void scheduledAndUnattendedCancelledOccurrencesAreNotHeld() {
        when(store.orgOccurrence(ORG, COURSE, SESSION))
                .thenReturn(Optional.of(occ(SESSION, SessionStatus.SCHEDULED, NOW.plus(Duration.ofDays(1)), null,
                        false)));
        OccurrenceAttendance scheduled = service.occurrence(ADMIN, ORG, COURSE, SESSION);
        assertThat(scheduled.held()).isFalse();
        assertThat(scheduled.counts()).isEqualTo(new AttendanceCounts(0, 0, 0, 0));
        assertThat(scheduled.students()).isEmpty();

        when(store.orgOccurrence(ORG, COURSE, SESSION))
                .thenReturn(Optional.of(occ(SESSION, SessionStatus.CANCELLED, START, START, false)));
        assertThat(service.occurrence(ADMIN, ORG, COURSE, SESSION).held()).isFalse();
        verify(store, never()).roster(anyLong());

        // ended by the scheduler without ever opening (server down through the slot): nobody marked absent
        when(store.orgOccurrence(ORG, COURSE, SESSION))
                .thenReturn(Optional.of(occ(SESSION, SessionStatus.ENDED, START, NOW, false)));
        OccurrenceAttendance unattended = service.occurrence(ADMIN, ORG, COURSE, SESSION);
        assertThat(unattended.held()).isFalse();
        assertThat(unattended.counts()).isEqualTo(new AttendanceCounts(0, 0, 0, 0));
        verify(store, never()).roster(anyLong());

        // cancelled while open, after students joined: counted like an ended class
        when(store.orgOccurrence(ORG, COURSE, SESSION))
                .thenReturn(Optional.of(occ(SESSION, SessionStatus.CANCELLED, START, NOW, true)));
        when(store.roster(SESSION)).thenReturn(fourStudents());
        OccurrenceAttendance cancelled = service.occurrence(ADMIN, ORG, COURSE, SESSION);
        assertThat(cancelled.held()).isTrue();
        assertThat(cancelled.counts().total()).isEqualTo(4);
    }

    @Test
    void notAnOrgAdminIsRejectedBeforeAnyRead() {
        doThrow(new ApiException(HttpStatus.FORBIDDEN, "이 기관의 관리자만 할 수 있어요"))
                .when(access).requireOrgRole(ADMIN, ORG, OrgRole.ORG_ADMIN);

        assertThatThrownBy(() -> service.occurrence(ADMIN, ORG, COURSE, SESSION))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
        assertThatThrownBy(() -> service.course(ADMIN, ORG, COURSE, null, null))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
        verifyNoInteractions(store);
    }

    @Test
    void courseOfAnotherOrgAndOccurrenceOfAnotherCourseAre404() {
        when(store.courseInOrg(ORG, 99L)).thenReturn(false);
        assertThatThrownBy(() -> service.occurrence(ADMIN, ORG, 99L, SESSION))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
        assertThatThrownBy(() -> service.course(ADMIN, ORG, 99L, null, null))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));

        when(store.orgOccurrence(ORG, COURSE, 801L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.occurrence(ADMIN, ORG, COURSE, 801L))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
        verify(store, never()).roster(anyLong());
    }

    @Test
    void occurrencePastRetentionIs410() {
        when(store.orgOccurrence(ORG, COURSE, SESSION)).thenReturn(Optional.of(occ(SESSION, SessionStatus.ENDED,
                NOW.minus(Duration.ofDays(92)), NOW.minus(Duration.ofDays(91)), true)));

        assertThatThrownBy(() -> service.occurrence(ADMIN, ORG, COURSE, SESSION))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.GONE));
        verify(store, never()).roster(anyLong());
    }

    @Test
    void courseOverviewCountsHeldOccurrencesInOneRosterRead() {
        OccurrenceRow expired = occ(801L, SessionStatus.ENDED, NOW.minus(Duration.ofDays(92)),
                NOW.minus(Duration.ofDays(91)), true);
        OccurrenceRow ended = occ(802L, SessionStatus.ENDED, START, START.plus(Duration.ofMinutes(50)), true);
        OccurrenceRow empty = occ(803L, SessionStatus.ENDED, START.plus(Duration.ofHours(1)), NOW, false);
        OccurrenceRow scheduled = occ(804L, SessionStatus.SCHEDULED, NOW.plus(Duration.ofDays(1)), null, false);
        when(store.orgOccurrences(eq(ORG), eq(COURSE), any(), any(), eq(101)))
                .thenReturn(List.of(expired, ended, empty, scheduled));
        when(store.rosters(List.of(802L))).thenReturn(Map.of(802L, fourStudents()));

        CourseAttendance r = service.course(ADMIN, ORG, COURSE, LocalDate.of(2026, 8, 1), LocalDate.of(2026, 12, 31));

        assertThat(r.truncated()).isFalse();
        assertThat(r.timeZone()).isEqualTo("Asia/Seoul");
        assertThat(r.occurrences()).extracting(OccurrenceSummary::sessionId).containsExactly(801L, 802L, 803L, 804L);
        OccurrenceSummary e = r.occurrences().get(0);
        assertThat(e.expired()).isTrue();
        assertThat(e.counts()).isNull();
        assertThat(e.rate()).isNull();
        OccurrenceSummary held = r.occurrences().get(1);
        assertThat(held.counts()).isEqualTo(new AttendanceCounts(2, 1, 1, 4));
        assertThat(held.rate()).isEqualTo(0.75);
        assertThat(r.occurrences().get(2).held()).isFalse();     // ended, nobody ever joined
        assertThat(r.occurrences().get(2).counts()).isEqualTo(new AttendanceCounts(0, 0, 0, 0));
        assertThat(r.occurrences().get(2).rate()).isNull();
        OccurrenceSummary s = r.occurrences().get(3);
        assertThat(s.held()).isFalse();
        assertThat(s.counts()).isEqualTo(new AttendanceCounts(0, 0, 0, 0));
        assertThat(s.rate()).isNull();
    }

    @Test
    void periodUsesTheOrgTimeZoneAndDefaultsToTheLast30Days() {
        when(store.orgOccurrences(anyLong(), anyLong(), any(), any(), anyInt())).thenReturn(List.of());

        CourseAttendance r = service.course(ADMIN, ORG, COURSE, null, null);

        // NOW = 2026-11-30T03:00Z = 12:00 in Seoul
        assertThat(r.to()).isEqualTo(LocalDate.of(2026, 11, 30));
        assertThat(r.from()).isEqualTo(LocalDate.of(2026, 11, 1));
        verify(store).orgOccurrences(ORG, COURSE, Instant.parse("2026-10-31T15:00:00Z"),
                Instant.parse("2026-11-30T15:00:00Z"), 101);
    }

    @Test
    void periodBoundsAre400() {
        assertThatThrownBy(() -> service.course(ADMIN, ORG, COURSE, LocalDate.of(2026, 12, 2),
                LocalDate.of(2026, 12, 1)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> service.course(ADMIN, ORG, COURSE, LocalDate.of(2025, 1, 1),
                LocalDate.of(2026, 1, 2)))   // 367 days
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));
        verify(store, never()).orgOccurrences(anyLong(), anyLong(), any(), any(), anyInt());
        // exactly 366 days is allowed
        when(store.orgOccurrences(anyLong(), anyLong(), any(), any(), anyInt())).thenReturn(List.of());
        assertThat(service.course(ADMIN, ORG, COURSE, LocalDate.of(2024, 1, 1), LocalDate.of(2024, 12, 31)).to())
                .isEqualTo(LocalDate.of(2024, 12, 31));
    }

    @Test
    void moreThan100OccurrencesAreTruncated() {
        List<OccurrenceRow> many = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            many.add(occ(1000L + i, SessionStatus.SCHEDULED, NOW.plus(Duration.ofDays(i + 1)), null, false));
        }
        when(store.orgOccurrences(anyLong(), anyLong(), any(), any(), anyInt())).thenReturn(many);

        CourseAttendance r = service.course(ADMIN, ORG, COURSE, null, null);

        assertThat(r.truncated()).isTrue();
        assertThat(r.occurrences()).hasSize(100);
    }
}
