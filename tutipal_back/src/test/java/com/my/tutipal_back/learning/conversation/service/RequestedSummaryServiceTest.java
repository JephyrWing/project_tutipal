package com.my.tutipal_back.learning.conversation.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import com.my.tutipal_back.ai.client.*;
import com.my.tutipal_back.ai.dto.AgentDtos;
import com.my.tutipal_back.ai.quota.*;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.learning.conversation.ConversationProperties;
import com.my.tutipal_back.learning.conversation.repository.FakeConversationStore;
import com.my.tutipal_back.sessions.entity.SessionRole;
import com.my.tutipal_back.sessions.service.StudySessionService;

class RequestedSummaryServiceTest {
    final Instant now = Instant.parse("2026-11-30T00:00:00Z");
    final FakeConversationStore store = new FakeConversationStore();
    final StudySessionService sessions = mock(StudySessionService.class);
    final AiClient ai = mock(AiClient.class);
    final AiQuotaProperties.Limit limit = new AiQuotaProperties.Limit(1, Duration.ofHours(1));
    final AiQuota quota = new AiQuota(new AiQuotaProperties(limit, limit, limit, limit, limit, Duration.ofMinutes(1)));
    RequestedSummaryService service;
    long id;
    @BeforeEach void setup() {
        var props = ConversationProperties.defaults();
        var summaries = new ConversationSummarizer(store, new ConversationService(store, sessions), ai,
                new AiSlots(1, Duration.ZERO), new SummaryPolicy(props), props, true);
        service = new RequestedSummaryService(store, sessions, summaries, quota);
        id = store.seedConversation(2, null, "수학", now).id();
        when(ai.summarizeRequested(any(), anyList())).thenReturn("요약");
    }
    void pair(String q, String a) { store.insertPair(id, q, a, "수학", now); }
    void error(Runnable action, HttpStatus status) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.getStatus()).isEqualTo(status));
    }
    @Test void onePairUsesOneChatAndDoesNotWriteSummaryOrMemory() {
        pair("질문", "답변");
        try (var opened = service.open(2, id)) { assertThat(service.run(opened, () -> {})).isEqualTo("요약"); }
        verify(ai).summarizeRequested(AgentDtos.Scope.personal(), List.of(
                new AgentDtos.ContextMessage("user", "질문"), new AgentDtos.ContextMessage("assistant", "답변")));
        assertThat(store.activeSummary(id)).isEmpty();
        assertThat(store.memoriesOf(id)).isEmpty();
        assertThat(store.countMessagesAfter(id, 0)).isEqualTo(2);
        assertThatThrownBy(() -> service.open(2, id)).isInstanceOf(AiQuotaExceededException.class);
    }
    @Test void emptyAndForeignRequestsDoNotUseQuota() {
        error(() -> service.open(3, id), HttpStatus.NOT_FOUND);
        error(() -> service.open(2, id), HttpStatus.BAD_REQUEST);
        pair("q", "a");
        try (var opened = service.open(2, id)) { service.run(opened, () -> {}); }
    }
    @ParameterizedTest @ValueSource(ints = {8001, 12001})
    void oversizeIsRejectedBeforeTheModelOrQuota(int size) {
        pair("q".repeat(size == 8001 ? size : 6000), "a".repeat(size == 8001 ? 1 : 6001));
        error(() -> service.open(2, id), HttpStatus.BAD_REQUEST);
        verifyNoInteractions(ai);
        quota.reserve(2, AiFeature.CHAT).releaseIfUnused();
    }
    @Test void exactCharacterLimitIsSentIntactAndOutputIsBoundedWithoutBrokenSurrogate() {
        pair("q".repeat(8000), "a".repeat(4000));
        when(ai.summarizeRequested(any(), anyList())).thenReturn("x".repeat(999) + "😀");
        try (var opened = service.open(2, id)) { assertThat(service.run(opened, () -> {})).hasSize(999); }
        verify(ai).summarizeRequested(any(), argThat(m -> m.get(0).content().length() == 8000
                && m.get(1).content().length() == 4000));
    }
    @Test void fortyMessagesAllowedButFortyTwoRejected() {
        for (int i = 0; i < 20; i++) pair("q", "a");
        try (var opened = service.open(2, id)) { /* unused reservation is returned */ }
        pair("q", "a");
        error(() -> service.open(2, id), HttpStatus.BAD_REQUEST);
        verifyNoInteractions(ai);
    }
    @Test void concurrentDuplicateCannotReserveAndCloseIsIdempotent() {
        pair("q", "a");
        var first = service.open(2, id);
        error(() -> service.open(2, id), HttpStatus.TOO_MANY_REQUESTS);
        first.close(); first.close();
        try (var second = service.open(2, id)) { service.run(second, () -> {}); }
    }
    @Test void requestSnapshotExcludesLaterMessages() {
        pair("q", "a");
        try (var opened = service.open(2, id)) {
            pair("later", "later answer");
            service.run(opened, () -> {});
        }
        verify(ai).summarizeRequested(any(), argThat(m -> m.size() == 2));
    }
    @Test void deleteWhileWaitingPreventsModelAndRefunds() {
        pair("q", "a");
        try (var opened = service.open(2, id)) {
            store.softDeleteConversation(id, now);
            assertThatThrownBy(() -> service.run(opened, () -> {})).isInstanceOf(AiCallAbandonedException.class);
        }
        verifyNoInteractions(ai);
        quota.reserve(2, AiFeature.CHAT).releaseIfUnused();
    }
    @Test void stopBeforeCallRefundsAndReleasesTheConversation() {
        pair("q", "a");
        try (var opened = service.open(2, id)) {
            assertThatThrownBy(() -> service.run(opened, () -> { throw new IllegalStateException(); }))
                    .isInstanceOf(AiCallAbandonedException.class);
        }
        try (var opened = service.open(2, id)) { service.run(opened, () -> {}); }
        verify(ai, times(1)).summarizeRequested(any(), anyList());
    }
    @Test void modelUnavailableRefunds() {
        pair("q", "a");
        when(ai.summarizeRequested(any(), anyList())).thenThrow(new AiUnavailableException());
        try (var opened = service.open(2, id)) {
            assertThatThrownBy(() -> service.run(opened, () -> {})).isInstanceOf(AiUnavailableException.class);
        }
        quota.reserve(2, AiFeature.CHAT).releaseIfUnused();
    }
    @Test void deleteDuringInferenceDiscardsResultAndChargesModelWork() {
        pair("q", "a");
        when(ai.summarizeRequested(any(), anyList())).thenAnswer(i -> { store.softDeleteConversation(id, now); return "late"; });
        try (var opened = service.open(2, id)) { error(() -> service.run(opened, () -> {}), HttpStatus.NOT_FOUND); }
        assertThatThrownBy(() -> quota.reserve(2, AiFeature.CHAT)).isInstanceOf(AiQuotaExceededException.class);
    }
    @Test void endedOrDepartedSessionIsRejectedBeforeModelAndQuota() {
        id = store.seedConversation(2, 10L, "수업", now).id(); pair("q", "a");
        when(sessions.requireActiveRole(2L, 10L)).thenThrow(new ApiException(HttpStatus.GONE, "종료"));
        error(() -> service.open(2, id), HttpStatus.GONE);
        doThrow(new ApiException(HttpStatus.NOT_FOUND, "퇴장")).when(sessions).requireActiveRole(2L, 10L);
        error(() -> service.open(2, id), HttpStatus.NOT_FOUND);
        doReturn(SessionRole.TEACHER).when(sessions).requireActiveRole(2L, 10L);
        error(() -> service.open(2, id), HttpStatus.FORBIDDEN);
        verifyNoInteractions(ai);
    }
    @Test void sessionAuthorityIsRecheckedAfterInference() {
        id = store.seedConversation(2, 10L, "수업", now).id(); pair("q", "a");
        when(sessions.requireActiveRole(2L, 10L)).thenReturn(SessionRole.STUDENT);
        when(ai.summarizeRequested(any(), anyList())).thenAnswer(i -> {
            when(sessions.requireActiveRole(2L, 10L)).thenThrow(new ApiException(HttpStatus.GONE, "종료"));
            return "late";
        });
        try (var opened = service.open(2, id)) { error(() -> service.run(opened, () -> {}), HttpStatus.GONE); }
    }
}
