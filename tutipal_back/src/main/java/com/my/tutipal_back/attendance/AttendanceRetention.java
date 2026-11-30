package com.my.tutipal_back.attendance;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * PT-135: hourly deletion of attendance rows of classes that ended more than tutipal.attendance.retention-days ago,
 * in batches (same pattern as FocusRetention). Rows of running classes and of withdrawn accounts are kept (PT-13:
 * withdrawal anonymizes the account, records stay). Logs counts only.
 */
@Component
class AttendanceRetention {

    private static final Logger log = LoggerFactory.getLogger(AttendanceRetention.class);

    private final AttendanceStore store;
    private final AttendanceProperties properties;
    private final Clock clock;

    @Autowired
    AttendanceRetention(AttendanceStore store, AttendanceProperties properties) {
        this(store, properties, Clock.systemUTC());
    }

    AttendanceRetention(AttendanceStore store, AttendanceProperties properties, Clock clock) {
        this.store = store;
        this.properties = properties;
        this.clock = clock;
    }

    @Scheduled(initialDelayString = "PT12M", fixedDelayString = "PT1H")
    void scheduledPurge() {
        try {
            int deleted = purgeExpired();
            if (deleted > 0) {
                log.info("expired attendance rows deleted: count={}", deleted);
            }
        } catch (RuntimeException e) {
            log.warn("attendance retention failed: reason={}", e.getClass().getSimpleName());
        }
    }

    int purgeExpired() {
        Instant cutoff = clock.instant().minus(Duration.ofDays(properties.retentionDays()));
        int batch = properties.retentionBatchSize();
        int total = 0;
        int deleted;
        do {
            deleted = store.deleteExpired(cutoff, batch);
            total += deleted;
        } while (deleted >= batch);
        return total;
    }
}
