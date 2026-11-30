package com.my.tutipal_back.learning.results.service;

import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.learning.results.dto.LearningResultsPage;
import com.my.tutipal_back.learning.results.repository.LearningResultsStore;
import com.my.tutipal_back.learning.quiz.service.QuizVariantAccess;

@Service
public class LearningResultsService {
    private final LearningResultsStore store;
    private final QuizVariantAccess variants;
    public LearningResultsService(LearningResultsStore store, QuizVariantAccess variants) {
        this.store = store;
        this.variants = variants;
    }

    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public LearningResultsPage history(long userId, int page, int size, Long sessionId, String verdict) {
        if (page < 0 || size < 1 || size > 100 || (sessionId != null && sessionId < 1)
                || !Set.of("ALL","PENDING","CORRECT","INCORRECT").contains(verdict)) {
            throw new ApiException(HttpStatus.BAD_REQUEST,"조회 조건을 확인해 주세요");
        }
        long count = store.count(userId,sessionId,verdict);
        // Enrich only the authorized page, never the full history. Share execution's current eligibility rule.
        // Permission/existence failures must propagate rather than becoming an eligibility reason.
        var items = store.list(userId,sessionId,verdict,size,(long)page*size).stream().map(item -> {
            var eligibility = variants.check(userId, item.sessionId(), item.quizId());
            return item.withPracticeEligibility(new LearningResultsPage.PracticeEligibility(eligibility.eligible(),
                    eligibility.reason() == null ? null : eligibility.reason().name()));
        }).toList();
        return new LearningResultsPage(items,
                store.sessions(userId),count,page,size,(count+size-1)/size);
    }
}
