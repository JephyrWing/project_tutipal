package com.my.tutipal_back.attendance;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import com.my.tutipal_back.sessions.entity.SessionStatus;

/**
 * PT-147 response bodies for the institution admin (ORG_ADMIN). Attendance is operational data, so it is shown;
 * nothing from in-room learning data (quizzes, chats, focus, insights) is here, and there is no live presence.
 */
public final class OrgAttendanceDtos {

    private OrgAttendanceDtos() {
    }

    /** Counts over the roster. total = present + late + absent. */
    public record AttendanceCounts(long present, long late, long absent, long total) {

        static final AttendanceCounts NONE = new AttendanceCounts(0, 0, 0, 0);

        /** (present + late) / total, null when total is 0. */
        Double rate() {
            return total == 0 ? null : (double) (present + late) / total;
        }
    }

    /**
     * One occurrence. startedAt = what the LATE rule counts from (the scheduled start for course rooms).
     * held = false for a SCHEDULED occurrence, and for an ENDED / CANCELLED one no student ever joined (it cannot be
     * told from one that never opened): counts are then all 0 and students is empty (nobody is marked absent).
     */
    public record OccurrenceAttendance(long sessionId, long courseId, SessionStatus status, Instant scheduledAt,
                                       Instant scheduledEndAt, Instant startedAt, Instant endedAt, boolean held,
                                       long lateAfterMinutes, AttendanceCounts counts,
                                       List<OrgAttendee> students) {
    }

    /**
     * One student. memberId / displayName come from the org roster (ORG_STUDENT row); a withdrawn account shows the
     * anonymized name and no memberId. participant = false when the student left or was removed after joining.
     */
    public record OrgAttendee(long userId, Long memberId, String displayName, AttendanceStatus status,
                              Instant firstJoinedAt, long dwellMinutes, boolean participant) {
    }

    /**
     * Course overview over [from, to] (dates in the org's time zone), earliest occurrence first, at most 100;
     * truncated = more occurrences exist in the period (narrow it).
     */
    public record CourseAttendance(long courseId, LocalDate from, LocalDate to, String timeZone,
                                   long lateAfterMinutes, List<OccurrenceSummary> occurrences, boolean truncated) {
    }

    /**
     * One occurrence in the overview. expired = ended past the attendance retention period: counts and rate are null
     * (the rows are deleted). rate = (present + late) / total, null when not held, expired or total 0.
     */
    public record OccurrenceSummary(long sessionId, SessionStatus status, Instant scheduledAt, Instant scheduledEndAt,
                                    Instant startedAt, Instant endedAt, boolean held, boolean expired,
                                    AttendanceCounts counts, Double rate) {
    }
}
