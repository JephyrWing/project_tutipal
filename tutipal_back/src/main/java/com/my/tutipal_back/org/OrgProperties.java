package com.my.tutipal_back.org;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * PT-134 app.org.*
 * <ul>
 *   <li>claimCodeTtl: 명단 연결 코드 유효 기간 (발급 · 재발급 시각부터).</li>
 *   <li>openBefore: 미리 만든 회차 수업을 시작 몇 분 전에 열지 (SCHEDULED → OPEN).</li>
 *   <li>scheduleInterval: 회차 열기 · 닫기 작업 주기. @Scheduled 가 같은 키를 읽는다.</li>
 *   <li>maxGeneratedOccurrences: 강좌 일정으로 한 번에 만들 수 있는 회차 수 상한.</li>
 *   <li>teacherGrace: PT-146 담당 선생님이 없어진 강좌의 열리지 않은 회차를 남겨 두는 기간 (PM 2026-11-30: 3일). 지나면
 *       스케줄러가 CANCELLED 로 닫는다.</li>
 * </ul>
 * 잘못된 값이면 시작 단계에서 실패한다.
 */
@ConfigurationProperties("app.org")
public record OrgProperties(
        @DefaultValue("14d") Duration claimCodeTtl,
        @DefaultValue("10m") Duration openBefore,
        @DefaultValue("1m") Duration scheduleInterval,
        @DefaultValue("200") int maxGeneratedOccurrences,
        @DefaultValue("3d") Duration teacherGrace) {

    @ConstructorBinding
    public OrgProperties {
        requirePositive(claimCodeTtl, "claim-code-ttl");
        requirePositive(scheduleInterval, "schedule-interval");
        requirePositive(teacherGrace, "teacher-grace");
        if (openBefore == null || openBefore.isNegative()) {
            throw new IllegalArgumentException("app.org.open-before 는 0 이상이어야 해요");
        }
        if (maxGeneratedOccurrences < 1) {
            throw new IllegalArgumentException("app.org.max-generated-occurrences 는 1 이상이어야 해요");
        }
    }

    private static void requirePositive(Duration value, String name) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException("app.org." + name + " 는 0보다 커야 해요");
        }
    }

    public static OrgProperties defaults() {
        return new OrgProperties(Duration.ofDays(14), Duration.ofMinutes(10), Duration.ofMinutes(1), 200,
                Duration.ofDays(3));
    }
}
