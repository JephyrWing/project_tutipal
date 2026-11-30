package com.my.tutipal_back.org;

import java.time.Clock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * PT-136 만료된 가져오기(미리보기 · 반영 기록)를 지운다 (app.org.import.cleanup-interval 마다). 명단 이름이 가져오기 표에
 * 오래 남지 않게 한다. 한 번에 BATCH 행씩, 다 지울 때까지 (문장마다 자동 커밋).
 */
@Component
class OrgImportCleanupJob {

    private static final Logger log = LoggerFactory.getLogger(OrgImportCleanupJob.class);
    static final int BATCH = 500;
    private static final int MAX_ROUNDS = 100;

    private final OrgImportStore store;
    private final Clock clock;

    @Autowired
    OrgImportCleanupJob(OrgImportStore store) {
        this(store, Clock.systemUTC());
    }

    OrgImportCleanupJob(OrgImportStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    @Scheduled(initialDelayString = "PT1M", fixedDelayString = "${app.org.import.cleanup-interval:PT10M}")
    void scheduledRun() {
        try {
            int deleted = run();
            if (deleted > 0) {
                log.info("org import batches deleted={}", deleted);
            }
        } catch (RuntimeException e) {
            log.warn("org import cleanup failed: reason={}", e.getClass().getSimpleName());
        }
    }

    int run() {
        int total = 0;
        for (int round = 0; round < MAX_ROUNDS; round++) {
            int deleted = store.deleteExpired(clock.instant(), BATCH);
            total += deleted;
            if (deleted < BATCH) {
                break;
            }
        }
        return total;
    }
}
