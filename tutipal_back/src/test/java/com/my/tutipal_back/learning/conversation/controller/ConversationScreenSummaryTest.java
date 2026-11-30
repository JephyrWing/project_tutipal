package com.my.tutipal_back.learning.conversation.controller;

import static com.my.tutipal_back.learning.conversation.ConversationTestSupport.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import com.my.tutipal_back.ai.quota.MutableClock;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.learning.conversation.ConversationTestSupport;
import com.my.tutipal_back.learning.conversation.repository.FakeConversationStore;
import com.my.tutipal_back.learning.conversation.service.*;
import com.my.tutipal_back.learning.tutor.service.*;
import com.my.tutipal_back.sessions.entity.SessionRole;
import com.my.tutipal_back.sessions.service.StudySessionService;

/** PT-124: request-only screen data through the real DTO/controller/turn services; no model involved. */
class ConversationScreenSummaryTest {
    private final FakeConversationStore store = new FakeConversationStore();
    private final StudySessionService sessions = mock(StudySessionService.class);
    private final TutorService tutor = mock(TutorService.class);
    private final ConversationSummarizer summarizer = mock(ConversationSummarizer.class);
    private final ConversationService conversations = new ConversationService(store, sessions, new MutableClock(NOW));
    private final ConversationTurnService turns = new ConversationTurnService(conversations, tutor, sessions, summarizer);
    private final MockMvc mvc = ConversationTestSupport.mvc(new ConversationTurnController(turns));

    @BeforeEach void setup() {
        login(2L);
        when(tutor.openChat(anyLong(), any())).thenReturn(mock(OpenedChat.class));
        scriptTutor(tutor, (request, delta) -> delta.accept("고정 답변"));
    }
    @AfterEach void cleanup() { logout(); }

    @ParameterizedTest
    @ValueSource(strings = {"123", "true", "false", "[]", "{}", "[\"text\"]"})
    void wrongSummaryTypeIs400BeforeTutor(String raw) throws Exception {
        long id = store.seedConversation(2L, null, "수학", NOW).id();
        mvc.perform(post("/api/conversations/{id}/messages", id).contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"질문\",\"screenSummary\":" + raw + "}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(tutor);
        assertThat(store.messagesOf(id)).isEmpty();
    }

    @Test void over4000Utf16Is400BeforeTutor() throws Exception {
        long id = store.seedConversation(2L, null, "수학", NOW).id();
        mvc.perform(post("/api/conversations/{id}/messages", id).contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(Map.of("content", "질문", "screenSummary", "😀".repeat(2001)))))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(tutor);
    }

    @ParameterizedTest @ValueSource(strings = {"", " ", "4000"})
    void allowedSummaryTraversesControllerAndIsNotStored(String value) throws Exception {
        String summary = value.equals("4000") ? "😀".repeat(2000) : value;
        long id = store.seedConversation(2L, null, "수학", NOW).id();
        var result = mvc.perform(post("/api/conversations/{id}/messages", id).contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(Map.of("content", "질문", "screenSummary", summary))))
                .andExpect(request().asyncStarted()).andReturn();
        result.getAsyncResult(5000);
        assertThat(eventNames(result.getResponse().getContentAsString(StandardCharsets.UTF_8))).contains("saved", "done");
        assertThat(chatRequests(tutor).getFirst().screenSummary()).isEqualTo(summary);
        assertThat(store.messagesOf(id).stream().map(m -> m.content())).containsExactly("질문", "고정 답변");
    }

    @Test void summaryIsTurnLocalAndSameKeyReplaysWithoutAnotherAiCall() {
        long id = store.seedConversation(2L, null, "수학", NOW).id();
        UUID key = UUID.randomUUID();
        var first = turns.open(2L, id, "질문", key, "PT124_PRIVATE_SCREEN");
        turns.run(first, x -> {}, x -> {}, x -> {}, () -> {});
        turns.finish(first, true);
        var replay = turns.open(2L, id, "질문", key, "CHANGED_SUMMARY");
        assertThat(replay.isReplay()).isTrue();
        turns.run(replay, x -> {}, x -> {}, x -> {}, () -> {});
        turns.finish(replay, true);
        assertThatThrownBy(() -> turns.open(2L, id, "다른 질문", key, "PT124_PRIVATE_SCREEN"))
                .isInstanceOf(ApiException.class).satisfies(e -> assertThat(((ApiException)e).getStatus()).isEqualTo(HttpStatus.CONFLICT));
        var next = turns.open(2L, id, "다음 질문");
        turns.run(next, x -> {}, x -> {}, x -> {}, () -> {});
        turns.finish(next, true);
        assertThat(chatRequests(tutor)).hasSize(2);
        assertThat(chatRequests(tutor).get(1).screenSummary()).isNull();
        assertThat(JSON.writeValueAsString(store.messagesOf(id))).doesNotContain("PT124_PRIVATE_SCREEN", "CHANGED_SUMMARY");
        assertThat(chatRequests(tutor).get(1).messages().stream().map(m -> m.content()))
                .containsExactly("질문", "고정 답변", "다음 질문");
        verify(tutor, times(2)).openChat(anyLong(), any());
    }

    @ParameterizedTest @ValueSource(ints = {403, 404, 410})
    void sessionDenialsStillPrecedeAiWithSummary(int status) throws Exception {
        long id = store.seedConversation(2L, 10L, "수학", NOW).id();
        if (status == 403) when(sessions.requireActiveRole(2L, 10L)).thenReturn(SessionRole.TEACHER);
        else when(sessions.requireActiveRole(2L, 10L)).thenThrow(new ApiException(HttpStatus.valueOf(status), "거절"));
        mvc.perform(post("/api/conversations/{id}/messages", id).contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"질문\",\"screenSummary\":\"화면\"}"))
                .andExpect(status().is(status));
        verifyNoInteractions(tutor);
        assertThat(store.messagesOf(id)).isEmpty();
    }

    @Test void otherOwnerIs404BeforeAi() throws Exception {
        long id = store.seedConversation(3L, null, "수학", NOW).id();
        mvc.perform(post("/api/conversations/{id}/messages", id).contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"질문\",\"screenSummary\":\"화면\"}"))
                .andExpect(status().isNotFound());
        verifyNoInteractions(tutor);
    }

    @Test void stopAfterDeltaDoesNotSaveAndReleasesGuard() {
        long id = store.seedConversation(2L, null, "수학", NOW).id();
        var turn = turns.open(2L, id, "질문", UUID.randomUUID(), "PRIVATE_SCREEN");
        AtomicBoolean gone = new AtomicBoolean();
        scriptTutor(tutor, (request, delta) -> { delta.accept("부분 답"); gone.set(true); });
        assertThatThrownBy(() -> turns.run(turn, x -> {}, x -> {}, x -> {}, () -> {
            if (gone.get()) throw new IllegalStateException("stopped");
        })).isInstanceOf(IllegalStateException.class);
        turns.finish(turn, false);
        assertThat(store.messagesOf(id)).isEmpty();
        var next = turns.open(2L, id, "새 질문");
        turns.finish(next, false);
        verifyNoInteractions(summarizer);
    }

    @Test void deletionDuringGenerationCannotSaveSummaryOrPair() {
        long id = store.seedConversation(2L, null, "수학", NOW).id();
        var turn = turns.open(2L, id, "질문", UUID.randomUUID(), "PRIVATE_SCREEN");
        scriptTutor(tutor, (request, delta) -> { delta.accept("답"); conversations.delete(2L, id); });
        assertThatThrownBy(() -> turns.run(turn, x -> {}, x -> {}, x -> {}, () -> {}))
                .isInstanceOf(ApiException.class).satisfies(e -> assertThat(((ApiException)e).getStatus()).isEqualTo(HttpStatus.GONE));
        turns.finish(turn, false);
        assertThat(store.calls).noneMatch(c -> c.startsWith("insertPair:"));
        assertThatThrownBy(() -> turns.open(2L, id, "질문", UUID.randomUUID(), "PRIVATE_SCREEN"))
                .isInstanceOf(ApiException.class);
        verifyNoInteractions(summarizer);
    }
}
