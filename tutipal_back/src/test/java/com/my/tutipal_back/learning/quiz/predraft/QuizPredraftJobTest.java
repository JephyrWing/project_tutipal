package com.my.tutipal_back.learning.quiz.predraft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.my.tutipal_back.ai.quota.MutableClock;
import com.my.tutipal_back.materials.service.MaterialIndexed;

/** PT-138: when pre-drafts are tried (right after indexing, and a periodic scan of upcoming rooms). */
class QuizPredraftJobTest {

    private static final Instant NOW = Instant.parse("2026-11-30T00:00:00Z");

    private final QuizPredraftStore store = mock(QuizPredraftStore.class);
    private final QuizPredraftService service = mock(QuizPredraftService.class);
    private final QuizPredraftJob job = new QuizPredraftJob(store, service, QuizPredraftProperties.defaults(),
            new MutableClock(NOW));

    @Test
    void finishedIndexingTriesThatRoom() {
        job.onMaterialIndexed(new MaterialIndexed(10L, 501L));

        verify(service).launch(10L);
    }

    @Test
    void scanFailsStaleRunsThenRunsUpcomingRoomsInTheWindowAndSurvivesOneFailure() {
        when(store.dueSessions(NOW, NOW.plus(Duration.ofHours(24)), QuizPredraftJob.BATCH))
                .thenReturn(List.of(10L, 11L, 12L));
        when(service.runIfDue(10L)).thenThrow(new IllegalStateException("boom"));
        when(service.runIfDue(11L)).thenReturn(true);
        when(service.runIfDue(12L)).thenReturn(false);

        assertThat(job.scan()).isEqualTo(1);

        verify(service).failStale();
        verify(service).runIfDue(12L);
    }
}
