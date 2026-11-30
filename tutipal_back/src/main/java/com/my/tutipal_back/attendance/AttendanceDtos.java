package com.my.tutipal_back.attendance;

import java.time.Instant;
import java.util.List;

/** PT-135 response bodies. */
public final class AttendanceDtos {

    private AttendanceDtos() {
    }

    /**
     * Teacher roster. startedAt = what the LATE rule counts from (SessionStartTimeResolver).
     * students: current student participants (absent ones included) and students who left or were removed.
     */
    public record SessionAttendanceResponse(long sessionId, Instant startedAt, Instant endedAt, long lateAfterMinutes,
                                            List<AttendeeResponse> students) {
    }

    /**
     * One student. inClass = subscribed to the class now (live presence); participant = false when the student left
     * or was removed after joining. A withdrawn account shows the anonymized display name.
     */
    public record AttendeeResponse(long userId, String name, AttendanceStatus status, Instant firstJoinedAt,
                                   Instant lastLeftAt, long dwellMinutes, boolean inClass, boolean participant) {
    }

    /** One class in my own history. */
    public record MyAttendanceResponse(long sessionId, String title, Instant startedAt, Instant endedAt,
                                       AttendanceStatus status, Instant firstJoinedAt, long dwellMinutes) {
    }
}
