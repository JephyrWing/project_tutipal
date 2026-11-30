package com.my.tutipal_back.learning.results.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.learning.quiz.service.QuizVariantAccess;
import com.my.tutipal_back.learning.quiz.service.QuizVariantAccess.Eligibility;
import com.my.tutipal_back.learning.quiz.service.QuizVariantAccess.Reason;
import com.my.tutipal_back.learning.results.dto.LearningResultsPage.Item;
import com.my.tutipal_back.learning.results.dto.LearningResultsPage.SessionOption;
import com.my.tutipal_back.learning.results.repository.LearningResultsStore;
import com.my.tutipal_back.learning.results.repository.LearningResultsStore.HistoryRow;

class LearningResultsEligibilityTest {
    private final LearningResultsStore store = mock(LearningResultsStore.class);
    private final QuizVariantAccess variants = mock(QuizVariantAccess.class);
    private final LearningResultsService service = new LearningResultsService(store, variants);

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void formerStudentsReadTheirSubmissionsWithoutActivePracticeChecks(boolean ended) {
        var mine = item(11, 21, 31, "CHOICE");
        var active = item(12, 22, 32, "TEXT");
        when(store.count(7L, null, "ALL")).thenReturn(2L);
        when(store.list(7L, null, "ALL", 20, 0L)).thenReturn(List.of(
                new HistoryRow(mine, ended, false), new HistoryRow(active, false, true)));
        when(variants.check(7L, 32L, 22L)).thenReturn(new Eligibility(true, null));
        var result = service.history(7, 0, 20, null, "ALL");
        assertThat(result.items().getFirst().withPracticeEligibility(null)).isEqualTo(mine);
        assertThat(result.items().getFirst().practiceEligibility().eligible()).isFalse();
        assertThat(result.items().getFirst().practiceEligibility().reason())
                .isEqualTo(ended ? "SESSION_ENDED" : "SESSION_LEFT");
        assertThat(result.items().getLast().practiceEligibility().eligible()).isTrue();
        verify(variants).check(7L, 32L, 22L);
        verifyNoMoreInteractions(variants);
    }

    private Item item(long answerId, long quizId, long sessionId, String type) {
        return new Item(answerId, quizId, sessionId, "수업", "수학", type, "문제", List.of("가", "나"),
                0, "내 답안", Instant.parse("2026-11-25T00:00:00Z"), "INCORRECT");
    }

    @Test
    void enrichesEachAuthorizedItemWithoutChangingFieldsOrPagination() {
        var rows = List.of(item(11, 21, 31, "CHOICE"), item(12, 22, 32, "TEXT"));
        var sessions = List.of(new SessionOption(31, "수업"));
        when(store.count(7L, null, "INCORRECT")).thenReturn(41L);
        when(store.list(7L, null, "INCORRECT", 20, 20L))
                .thenReturn(rows.stream().map(item -> new HistoryRow(item, false, true)).toList());
        when(store.sessions(7L)).thenReturn(sessions);
        when(variants.check(7L, 31L, 21L)).thenReturn(new Eligibility(true, null));
        when(variants.check(7L, 32L, 22L)).thenReturn(new Eligibility(false, Reason.OPEN));

        var result = service.history(7, 1, 20, null, "INCORRECT");

        assertThat(result.totalCount()).isEqualTo(41);
        assertThat(result.page()).isEqualTo(1);
        assertThat(result.size()).isEqualTo(20);
        assertThat(result.totalPages()).isEqualTo(3);
        assertThat(result.sessions()).isEqualTo(sessions);
        assertThat(result.items()).hasSize(2);
        for (int i = 0; i < rows.size(); i++) {
            assertThat(result.items().get(i).withPracticeEligibility(null)).isEqualTo(rows.get(i));
            assertThat(rows.get(i).practiceEligibility()).isNull(); // 12-argument mapper remains unchanged.
        }
        assertThat(result.items().get(0).practiceEligibility().eligible()).isTrue();
        assertThat(result.items().get(0).practiceEligibility().reason()).isNull();
        assertThat(result.items().get(1).practiceEligibility().reason()).isEqualTo("OPEN");
        verify(variants).check(7L, 31L, 21L);
        verify(variants).check(7L, 32L, 22L);
        verifyNoMoreInteractions(variants);
    }

    @Test
    void freshHistoryReflectsSharedRegradeWithoutRemovingTheSubmission() {
        when(store.count(7L, 31L, "ALL")).thenReturn(1L);
        when(store.list(7L, 31L, "ALL", 20, 0L))
                .thenReturn(List.of(new HistoryRow(item(11, 21, 31, "CHOICE"), false, true)));
        when(variants.check(7L, 31L, 21L)).thenReturn(new Eligibility(true, null), new Eligibility(false, Reason.NOT_WRONG));
        assertThat(service.history(7, 0, 20, 31L, "ALL").items().getFirst().practiceEligibility().eligible()).isTrue();
        var regraded = service.history(7, 0, 20, 31L, "ALL");
        assertThat(regraded.items()).hasSize(1);
        assertThat(regraded.items().getFirst().practiceEligibility().reason()).isEqualTo("NOT_WRONG");
        verify(variants, times(2)).check(7L, 31L, 21L);
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 403, 404, 410})
    void permissionAndExistenceFailuresNeverBecomeAnEligibilityReason(int status) {
        when(store.list(7L, null, "ALL", 20, 0L))
                .thenReturn(List.of(new HistoryRow(item(11, 21, 31, "CHOICE"), false, true)));
        var denial = new ApiException(HttpStatus.valueOf(status), "권한/존재 확인 실패");
        when(variants.check(7L, 31L, 21L)).thenThrow(denial);
        assertThatThrownBy(() -> service.history(7, 0, 20, null, "ALL")).isSameAs(denial);
    }

    @Test
    void emptyAuthorizedPageDoesNotInspectOtherRecordsEvenWhenCountIsNonzero() {
        when(store.count(7L, null, "ALL")).thenReturn(40L);
        when(store.list(7L, null, "ALL", 20, 40L)).thenReturn(List.of());
        assertThat(service.history(7, 2, 20, null, "ALL").items()).isEmpty();
        verifyNoInteractions(variants);
    }

    @ParameterizedTest
    @ValueSource(ints = {20, 100})
    void sharedChecksAreLimitedToTheRequestedPage(int size) {
        var page = IntStream.range(0, size).mapToObj(i -> item(1000 + i, 2000 + i, 31, "CHOICE")).toList();
        when(store.count(7L, null, "ALL")).thenReturn(10000L);
        when(store.list(7L, null, "ALL", size, 0L))
                .thenReturn(page.stream().map(item -> new HistoryRow(item, false, true)).toList());
        for (var row : page) when(variants.check(7L, 31L, row.quizId())).thenReturn(new Eligibility(true, null));
        assertThat(service.history(7, 0, size, null, "ALL").items()).hasSize(size);
        for (var row : page) verify(variants).check(7L, 31L, row.quizId());
        verifyNoMoreInteractions(variants);
    }

    @Test
    void invalidQueryNeverLoadsOrChecksItems() {
        assertThatThrownBy(() -> service.history(7, -1, 20, null, "ALL")).isInstanceOf(ApiException.class);
        verifyNoInteractions(store, variants);
    }

    @Test
    void endedSubmissionDoesNotCallActivePracticeCheck() {
        var ended = item(11, 21, 31, "CHOICE");
        var active = item(12, 22, 32, "TEXT");
        when(store.count(7L, null, "ALL")).thenReturn(2L);
        when(store.list(7L, null, "ALL", 20, 0L))
                .thenReturn(List.of(new HistoryRow(ended, true, true), new HistoryRow(active, false, true)));
        when(variants.check(7L, 32L, 22L)).thenReturn(new Eligibility(true, null));

        var result = service.history(7, 0, 20, null, "ALL");

        assertThat(result.items()).extracting(Item::answerId).containsExactly(11L, 12L);
        assertThat(result.items().getFirst().practiceEligibility().reason()).isEqualTo("SESSION_ENDED");
        assertThat(result.items().getFirst().practiceEligibility().eligible()).isFalse();
        assertThat(result.items().getLast().practiceEligibility().eligible()).isTrue();
        verify(variants).check(7L, 32L, 22L);
        verifyNoMoreInteractions(variants);
    }
}
