package com.my.tutipal_back.org;

import java.time.Clock;
import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.my.tutipal_back.sessions.service.StudySessionService;

/**
 * PT-134 미리 만든 회차 수업의 자동 열기 · 닫기 (app.org.schedule-interval 마다).
 * <ul>
 *   <li>시작 app.org.open-before 전이 된 SCHEDULED 수업 → OPEN.</li>
 *   <li>scheduled_end_at 이 지난 끝나지 않은 기관 수업 → 선생님 "수업 종료"와 같은 처리로 닫는다 (SessionEnded 이벤트 ·
 *       ended 알림 · ended_at 기준 보관 기간). 서버가 꺼져 있다 켜지면 열기 전 수업도 바로 닫힌다.</li>
 * </ul>
 * 수업마다 따로 트랜잭션을 연다 (하나가 실패해도 나머지는 진행, 다음 주기에 다시 시도). 단일 서버 기준이며, 같은 수업을
 * 두 번 처리해도 행 잠금 뒤 상태를 다시 보므로 결과는 같다.
 */
@Component
class OrgScheduleJob {

    private static final Logger log = LoggerFactory.getLogger(OrgScheduleJob.class);
    static final int BATCH = 200;

    private final OrgStore store;
    private final StudySessionService sessions;
    private final OrgProperties properties;
    private final Clock clock;

    @Autowired
    OrgScheduleJob(OrgStore store, StudySessionService sessions, OrgProperties properties) {
        this(store, sessions, properties, Clock.systemUTC());
    }

    OrgScheduleJob(OrgStore store, StudySessionService sessions, OrgProperties properties, Clock clock) {
        this.store = store;
        this.sessions = sessions;
        this.properties = properties;
        this.clock = clock;
    }

    @Scheduled(initialDelayString = "PT30S", fixedDelayString = "${app.org.schedule-interval:PT1M}")
    void scheduledRun() {
        try {
            run();
        } catch (RuntimeException e) {
            log.warn("org schedule run failed: reason={}", e.getClass().getSimpleName());
        }
    }

    /** 닫기를 먼저 한다 (이미 끝날 시각이 지난 수업을 열었다 닫지 않게). 결과: {열린 수, 닫힌 수}. */
    int[] run() {
        Instant now = clock.instant();
        int ended = 0;
        for (Long sessionId : store.dueToEnd(now, BATCH)) {
            if (apply(sessionId, true)) {
                ended++;
            }
        }
        int opened = 0;
        for (Long sessionId : store.dueToOpen(now.plus(properties.openBefore()), BATCH)) {
            if (apply(sessionId, false)) {
                opened++;
            }
        }
        if (opened > 0 || ended > 0) {
            log.info("org rooms opened={} ended={}", opened, ended);
        }
        return new int[] {opened, ended};
    }

    private boolean apply(Long sessionId, boolean end) {
        try {
            return end ? sessions.endScheduled(sessionId) : sessions.openScheduled(sessionId);
        } catch (RuntimeException e) {
            log.warn("org room {} failed: sessionId={} reason={}", end ? "end" : "open", sessionId,
                    e.getClass().getSimpleName());
            return false;
        }
    }
}
