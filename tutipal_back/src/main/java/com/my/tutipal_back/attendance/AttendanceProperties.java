package com.my.tutipal_back.attendance;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * PT-135 tutipal.attendance.*
 * <ul>
 *   <li>lateAfter: first join later than session start + this is LATE (default 10 minutes, 0 = any later join).</li>
 *   <li>retentionDays / retentionBatchSize: rows of sessions that ended more than N days ago are deleted hourly in
 *       batches, and are no longer shown (proposal; see docs/OPERATIONS_POLICY.md 3).</li>
 * </ul>
 * Invalid values stop the application from starting.
 */
@ConfigurationProperties("tutipal.attendance")
public record AttendanceProperties(
        @DefaultValue("10m") Duration lateAfter,
        @DefaultValue("90") int retentionDays,
        @DefaultValue("500") int retentionBatchSize) {

    public AttendanceProperties {
        if (lateAfter == null || lateAfter.isNegative()) {
            throw new IllegalArgumentException("tutipal.attendance.late-after 는 0 이상이어야 해요");
        }
        if (retentionDays < 1 || retentionBatchSize < 1) {
            throw new IllegalArgumentException("tutipal.attendance.retention-days 와 retention-batch-size 는 1 이상이어야 해요");
        }
    }

    public static AttendanceProperties defaults() {
        return new AttendanceProperties(Duration.ofMinutes(10), 90, 500);
    }
}
