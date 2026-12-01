package com.my.tutipal_back.learning.quiz.predraft;

import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.my.tutipal_back.materials.service.MaterialIndexed;

/**
 * PT-138 사전 퀴즈 초안을 언제 시도할지.
 * <ul>
 *   <li>자료 인덱싱이 DONE 으로 커밋된 직후 그 수업 하나 (MaterialIndexed).</li>
 *   <li>app.quiz.predraft.scan-interval 마다 시작이 window 안으로 들어온 수업 (자료를 일찍 올린 경우 · 훅을 놓친 경우).</li>
 * </ul>
 * AI 를 기다리므로 스케줄러 스레드(다른 작업과 공유)에서 돌리지 않고 가상 스레드 하나에서 차례로 돈다. 주기 검사는
 * 앞 검사가 끝나지 않았으면 건너뛴다. 중복 실행은 QuizPredraftService 의 자리 잡기(유니크 키)가 막는다.
 */
@Component
class QuizPredraftJob {

    private static final Logger log = LoggerFactory.getLogger(QuizPredraftJob.class);
    static final int BATCH = 50;

    private final QuizPredraftStore store;
    private final QuizPredraftService service;
    private final QuizPredraftProperties properties;
    private final Clock clock;
    private final AtomicBoolean scanning = new AtomicBoolean(false);

    @Autowired
    QuizPredraftJob(QuizPredraftStore store, QuizPredraftService service, QuizPredraftProperties properties) {
        this(store, service, properties, Clock.systemUTC());
    }

    QuizPredraftJob(QuizPredraftStore store, QuizPredraftService service, QuizPredraftProperties properties,
                    Clock clock) {
        this.store = store;
        this.service = service;
        this.properties = properties;
        this.clock = clock;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    void onMaterialIndexed(MaterialIndexed event) {
        service.launch(event.sessionId());
    }

    @Scheduled(initialDelayString = "PT45S", fixedDelayString = "${app.quiz.predraft.scan-interval:PT5M}")
    void scheduledScan() {
        if (!scanning.compareAndSet(false, true)) {
            return;
        }
        Thread.ofVirtual().name("quiz-predraft-scan").start(() -> {
            try {
                scan();
            } catch (RuntimeException e) {
                log.warn("quiz predraft scan failed: reason={}", e.getClass().getSimpleName());
            } finally {
                scanning.set(false);
            }
        });
    }

    /** 결과: 이번에 실행한 수업 수. 수업 하나가 실패해도 나머지는 진행한다. */
    int scan() {
        int stale = service.failStale();
        if (stale > 0) {
            log.warn("quiz predraft stale runs failed: count={}", stale);
        }
        Instant now = clock.instant();
        int ran = 0;
        for (Long sessionId : store.dueSessions(now, now.plus(properties.window()), BATCH)) {
            try {
                if (service.runIfDue(sessionId)) {
                    ran++;
                }
            } catch (RuntimeException e) {
                log.warn("quiz predraft run failed: sessionId={} reason={}", sessionId, e.getClass().getSimpleName());
            }
        }
        return ran;
    }
}
