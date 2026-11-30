package com.my.tutipal_back.org;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.my.tutipal_back.common.exception.ApiException;

/**
 * PT-134 명단 연결 코드 실패를 계정마다 제한한다 (초대 코드 InviteCodeJoinService 와 같은 방식: 5분에 5번, 단일 Spring
 * 프로세스 메모리). 같은 계정의 한도 확인 · 연결 트랜잭션 · 실패 집계를 한 번에 직렬화한다. 404(맞지 않거나 만료 · 사용된
 * 코드) 만 실패로 센다.
 */
@Component
class ClaimAttemptLimiter {

    static final int MAX_FAILURES = 5;
    static final Duration WINDOW = Duration.ofMinutes(5);

    private final Clock clock;
    private final ConcurrentHashMap<Long, FailureWindow> failures = new ConcurrentHashMap<>();
    private final Object[] accountLocks = new Object[256];

    @Autowired
    ClaimAttemptLimiter() {
        this(Clock.systemUTC());
    }

    ClaimAttemptLimiter(Clock clock) {
        this.clock = clock;
        Arrays.setAll(accountLocks, index -> new Object());
    }

    <T> T attempt(long userId, Supplier<T> claim) {
        synchronized (accountLocks[Math.floorMod(Long.hashCode(userId), accountLocks.length)]) {
            Instant now = clock.instant();
            FailureWindow window = failures.get(userId);
            if (window != null && now.isBefore(window.expiresAt()) && window.count() >= MAX_FAILURES) {
                throw new RetryLater(Duration.between(now, window.expiresAt()));
            }
            try {
                return claim.get();
            } catch (ApiException error) {
                if (error.getStatus() == HttpStatus.NOT_FOUND) {
                    recordFailure(userId, window, clock.instant());
                }
                throw error;
            }
        }
    }

    private void recordFailure(long userId, FailureWindow window, Instant now) {
        if (window == null || !now.isBefore(window.expiresAt())) {
            failures.put(userId, new FailureWindow(1, now.plus(WINDOW)));
            return;
        }
        failures.put(userId, new FailureWindow(window.count() + 1, window.expiresAt()));
    }

    @Scheduled(fixedDelay = 60_000)
    void discardExpiredWindows() {
        Instant now = clock.instant();
        failures.forEach((userId, window) -> {
            if (!now.isBefore(window.expiresAt())) {
                failures.remove(userId, window);
            }
        });
    }

    int trackedAccounts() {
        return failures.size();
    }

    private record FailureWindow(int count, Instant expiresAt) {
    }

    public static final class RetryLater extends ApiException {
        private final long retryAfterSeconds;

        RetryLater(Duration remaining) {
            super(HttpStatus.TOO_MANY_REQUESTS, "연결 코드 시도 횟수를 초과했어요. 잠시 후 다시 시도해 주세요.");
            retryAfterSeconds = remaining.toSeconds() + (remaining.getNano() == 0 ? 0 : 1);
        }

        public long retryAfterSeconds() {
            return retryAfterSeconds;
        }
    }
}
