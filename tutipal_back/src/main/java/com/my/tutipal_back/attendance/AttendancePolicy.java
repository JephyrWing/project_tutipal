package com.my.tutipal_back.attendance;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** PT-135: status and dwell time from a stored row. Pure; the clock is injected for tests. */
@Component
class AttendancePolicy {

    private final Duration lateAfter;
    private final Duration retention;
    private final Clock clock;

    @Autowired
    AttendancePolicy(AttendanceProperties properties) {
        this(properties, Clock.systemUTC());
    }

    AttendancePolicy(AttendanceProperties properties, Clock clock) {
        this.lateAfter = properties.lateAfter();
        this.retention = Duration.ofDays(properties.retentionDays());
        this.clock = clock;
    }

    Duration lateAfter() {
        return lateAfter;
    }

    Instant now() {
        return clock.instant();
    }

    /** Classes that ended before this are past retention (their rows are or will be deleted): not shown, 410. */
    Instant retainedSince() {
        return clock.instant().minus(retention);
    }

    /** Past retention: the class ended before {@link #retainedSince()}. Running classes never are. */
    boolean expired(Instant sessionEndedAt) {
        return sessionEndedAt != null && sessionEndedAt.isBefore(retainedSince());
    }

    AttendanceStatus status(Instant sessionStart, Instant firstJoinedAt) {
        if (firstJoinedAt == null) {
            return AttendanceStatus.ABSENT;
        }
        return firstJoinedAt.isAfter(sessionStart.plus(lateAfter)) ? AttendanceStatus.LATE : AttendanceStatus.PRESENT;
    }

    /**
     * Closed intervals plus the open one up to now (or up to the session end, if it ended while the interval was
     * still open). Never negative.
     */
    long dwellSeconds(long closedSeconds, Instant openSince, Instant sessionEndedAt) {
        long total = Math.max(0, closedSeconds);
        if (openSince != null) {
            Instant until = clock.instant();
            if (sessionEndedAt != null && sessionEndedAt.isBefore(until)) {
                until = sessionEndedAt;
            }
            total += Math.max(0, Duration.between(openSince, until).toSeconds());
        }
        return total;
    }

    static long minutes(long seconds) {
        return seconds / 60;
    }
}
