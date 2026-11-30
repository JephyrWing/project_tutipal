package com.my.tutipal_back.learning.results.dto;

import java.time.Instant;
import java.util.List;
import com.fasterxml.jackson.annotation.JsonInclude;

/** Explicit allow-list: never serialize quiz entities or grading feedback. */
public record LearningResultsPage(List<Item> items, List<SessionOption> sessions, long totalCount,
                                  int page, int size, long totalPages) {
    public record Item(long answerId, long quizId, long sessionId, String sessionTitle, String topic,
                       String type, String question, List<String> choices, Integer choiceIndex,
                       String text, Instant submittedAt, String verdict, PracticeEligibility practiceEligibility) {
        /** Keep the repository mapper and existing callers source-compatible. Enriched in the service. */
        public Item(long answerId, long quizId, long sessionId, String sessionTitle, String topic,
                    String type, String question, List<String> choices, Integer choiceIndex,
                    String text, Instant submittedAt, String verdict) {
            this(answerId, quizId, sessionId, sessionTitle, topic, type, question, choices, choiceIndex,
                    text, submittedAt, verdict, null);
        }

        public Item withPracticeEligibility(PracticeEligibility eligibility) {
            return new Item(answerId, quizId, sessionId, sessionTitle, topic, type, question, choices, choiceIndex,
                    text, submittedAt, verdict, eligibility);
        }
    }
    /** Only eligibility is exposed; never serialize quiz entities, answers, or grading feedback here. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PracticeEligibility(boolean eligible, String reason) { }
    public record SessionOption(long id, String title) { }
}
