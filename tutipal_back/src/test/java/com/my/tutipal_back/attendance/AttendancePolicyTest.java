package com.my.tutipal_back.attendance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

/** PT-135: PRESENT / LATE / ABSENT boundaries and dwell time, with a fixed clock. */
class AttendancePolicyTest {

    private static final Instant START = Instant.parse("2026-11-30T01:00:00Z");
    private static final Instant NOW = START.plus(Duration.ofHours(1));

    private final AttendancePolicy policy =
            new AttendancePolicy(AttendanceProperties.defaults(), Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void neverJoinedIsAbsent() {
        assertThat(policy.status(START, null)).isEqualTo(AttendanceStatus.ABSENT);
    }

    @Test
    void joiningUpToTenMinutesAfterStartIsPresent() {
        assertThat(policy.status(START, START)).isEqualTo(AttendanceStatus.PRESENT);
        assertThat(policy.status(START, START.plus(Duration.ofMinutes(10)))).isEqualTo(AttendanceStatus.PRESENT);
    }

    @Test
    void firstJoinMoreThanTenMinutesAfterStartIsLate() {
        assertThat(policy.status(START, START.plus(Duration.ofMinutes(10)).plusSeconds(1)))
                .isEqualTo(AttendanceStatus.LATE);
    }

    @Test
    void lateAfterIsConfigurable() {
        AttendancePolicy strict = new AttendancePolicy(new AttendanceProperties(Duration.ZERO, 90, 500),
                Clock.fixed(NOW, ZoneOffset.UTC));
        assertThat(strict.status(START, START)).isEqualTo(AttendanceStatus.PRESENT);
        assertThat(strict.status(START, START.plusSeconds(1))).isEqualTo(AttendanceStatus.LATE);
    }

    @Test
    void invalidSettingsStopStartup() {
        assertThatThrownBy(() -> new AttendanceProperties(Duration.ofMinutes(-1), 90, 500))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AttendanceProperties(Duration.ofMinutes(10), 0, 500))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AttendanceProperties(Duration.ofMinutes(10), 90, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void closedDwellIsUsedAsIs() {
        assertThat(policy.dwellSeconds(600, null, null)).isEqualTo(600);
    }

    @Test
    void openIntervalCountsUntilNow() {
        assertThat(policy.dwellSeconds(600, NOW.minus(Duration.ofMinutes(5)), null)).isEqualTo(900);
    }

    @Test
    void openIntervalOfAnEndedSessionStopsAtTheEnd() {
        Instant ended = NOW.minus(Duration.ofMinutes(20));
        assertThat(policy.dwellSeconds(0, ended.minus(Duration.ofMinutes(3)), ended)).isEqualTo(180);
    }

    @Test
    void dwellIsNeverNegative() {
        assertThat(policy.dwellSeconds(-5, NOW.plusSeconds(30), null)).isZero();
    }

    @Test
    void minutesRoundDown() {
        assertThat(AttendancePolicy.minutes(119)).isEqualTo(1);
    }
}
