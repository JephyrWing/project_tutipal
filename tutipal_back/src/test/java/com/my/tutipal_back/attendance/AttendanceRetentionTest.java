package com.my.tutipal_back.attendance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

/** PT-135: retention cut-off (ended more than retention-days ago) and batching. */
class AttendanceRetentionTest {

    private static final Instant NOW = Instant.parse("2026-11-30T01:00:00Z");

    private final AttendanceStore store = mock(AttendanceStore.class);
    private final AttendanceRetention retention = new AttendanceRetention(store,
            new AttendanceProperties(Duration.ofMinutes(10), 90, 2), Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void deletesInBatchesUntilABatchIsShort() {
        Instant cutoff = NOW.minus(Duration.ofDays(90));
        when(store.deleteExpired(cutoff, 2)).thenReturn(2, 2, 1);

        assertThat(retention.purgeExpired()).isEqualTo(5);
        verify(store, times(3)).deleteExpired(cutoff, 2);
    }

    @Test
    void scheduledRunSwallowsFailures() {
        doThrow(new IllegalStateException("db down")).when(store).deleteExpired(any(), anyInt());

        retention.scheduledPurge();   // logs, does not throw
    }
}
