package com.my.tutipal_back.learning.quiz.predraft;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * PT-138 app.quiz.predraft.*
 * <ul>
 *   <li>count: 한 번에 만드는 초안 수 (1..5). 초안 하나 = AI 문제 만들기 1회 (선생님 QUIZ_GENERATE 한도).</li>
 *   <li>window: 수업 시작 이만큼 전부터 만든다 (너무 일찍 한도를 쓰지 않게).</li>
 *   <li>scanInterval: 다가오는 수업을 훑는 주기. @Scheduled 가 같은 키를 읽는다.</li>
 *   <li>staleAfter: 이보다 오래 RUNNING 인 실행은 서버가 중간에 멈춘 것으로 보고 FAILED 로 바꾼다.</li>
 * </ul>
 */
@ConfigurationProperties("app.quiz.predraft")
public record QuizPredraftProperties(
        @DefaultValue("3") int count,
        @DefaultValue("24h") Duration window,
        @DefaultValue("5m") Duration scanInterval,
        @DefaultValue("30m") Duration staleAfter) {

    @ConstructorBinding
    public QuizPredraftProperties {
        if (count < 1 || count > 5) {
            throw new IllegalArgumentException("app.quiz.predraft.count 는 1..5 여야 해요");
        }
        requirePositive(window, "window");
        requirePositive(scanInterval, "scan-interval");
        requirePositive(staleAfter, "stale-after");
    }

    private static void requirePositive(Duration value, String name) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException("app.quiz.predraft." + name + " 는 0보다 커야 해요");
        }
    }

    public static QuizPredraftProperties defaults() {
        return new QuizPredraftProperties(3, Duration.ofHours(24), Duration.ofMinutes(5), Duration.ofMinutes(30));
    }
}
