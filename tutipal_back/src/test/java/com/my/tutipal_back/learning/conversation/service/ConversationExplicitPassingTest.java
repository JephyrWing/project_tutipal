package com.my.tutipal_back.learning.conversation.service;

import static com.my.tutipal_back.learning.conversation.ConversationTestSupport.NOW;
import static com.my.tutipal_back.learning.conversation.ConversationTestSupport.scriptTutor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.my.tutipal_back.ai.dto.AgentDtos;
import com.my.tutipal_back.ai.quota.MutableClock;
import com.my.tutipal_back.learning.conversation.repository.ConversationStore;
import com.my.tutipal_back.learning.conversation.repository.FakeConversationStore;
import com.my.tutipal_back.learning.tutor.service.ConversationMemory;
import com.my.tutipal_back.learning.tutor.service.OpenedChat;
import com.my.tutipal_back.learning.tutor.service.TutorService;
import com.my.tutipal_back.sessions.entity.SessionRole;
import com.my.tutipal_back.sessions.service.StudySessionService;

/**
 * PT-106 follow-up: the stored conversation is an explicit argument (no ThreadLocal). The SSE stream runs the turn
 * on a different thread than the request that opened it, and pooled threads are reused, so the result must not
 * depend on the thread and nothing may stay behind after a turn.
 */
class ConversationExplicitPassingTest {

    private static final long ME = 2L;
    private static final long SESSION = 10L;
    private static final List<AgentDtos.ContextMessage> SCREEN = List.of(new AgentDtos.ContextMessage("user", "화면"));

    private final FakeConversationStore store = new FakeConversationStore();
    private final StudySessionService sessions = mock(StudySessionService.class);
    private final TutorService tutor = mock(TutorService.class);
    private final ConversationSummarizer summarizer = mock(ConversationSummarizer.class);
    private final ConversationTurnService turns = new ConversationTurnService(
            new ConversationService(store, sessions, new MutableClock(NOW)), tutor, sessions, summarizer);
    private final StoredConversationMemory memory = new StoredConversationMemory(store);

    @Test
    void turnRunOnAnotherThreadPassesThePreparedConversationToTutorChat() throws Exception {
        when(tutor.openChat(anyLong(), any())).thenReturn(mock(OpenedChat.class));
        when(sessions.requireActiveRole(ME, SESSION)).thenReturn(SessionRole.STUDENT);
        scriptTutor(tutor, (request, onDelta) -> onDelta.accept("답"));
        ConversationStore.Conversation c = store.seedConversation(ME, SESSION, "파이썬", NOW);
        List<ConversationStore.Message> messages = store.seedMessages(c.id(), 4, NOW);
        ConversationStore.Summary summary = store.seedSummary(c.id(), "요약", messages.get(0).id(),
                messages.get(1).id(), NOW);
        ConversationTurnService.OpenedTurn turn = turns.open(ME, c.id(), "질문");

        // the stream continues on another thread than open(), like the SSE executor
        CompletableFuture.runAsync(() -> turns.run(turn, sources -> { }, delta -> { }, event -> { }, () -> { }))
                .get(5, TimeUnit.SECONDS);
        turns.finish(turn, true);

        verify(tutor).chat(eq(ME), any(), any(), any(), any(), any(), any(),
                eq(new ConversationMemory.StoredConversation(ME, AgentDtos.Scope.session(SESSION), c.id(),
                        summary.id(), messages.get(1).id())));
    }

    @Test
    void recallOnAnotherThreadUsesTheGivenConversation() throws Exception {
        ConversationStore.Conversation c = store.seedConversation(ME, null, "수학", NOW);
        store.seedMessage(c.id(), "user", "저장 질문", NOW);
        store.seedMessage(c.id(), "assistant", "저장 답", NOW);
        ConversationMemory.StoredConversation conversation =
                new ConversationMemory.StoredConversation(ME, AgentDtos.Scope.personal(), c.id(), null, 0L);

        ConversationMemory.Recall recall = CompletableFuture.supplyAsync(() -> memory.recall(ME,
                AgentDtos.Scope.personal(), "질문", SCREEN, conversation)).get(5, TimeUnit.SECONDS);

        assertThat(recall.messages()).extracting(AgentDtos.ContextMessage::content)
                .containsExactly("저장 질문", "저장 답");
    }

    @Test
    void concurrentRecallsOfTwoConversationsOnSharedThreadsDoNotMix() throws Exception {
        ConversationStore.Conversation first = store.seedConversation(ME, null, "수학", NOW);
        store.seedMessage(first.id(), "user", "FIRST", NOW);
        ConversationStore.Conversation second = store.seedConversation(ME, null, "수학", NOW);
        store.seedMessage(second.id(), "user", "SECOND", NOW);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<String>> results = new ArrayList<>();
            List<String> expected = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                ConversationStore.Conversation c = i % 2 == 0 ? first : second;
                ConversationMemory.StoredConversation conversation = new ConversationMemory.StoredConversation(ME,
                        AgentDtos.Scope.personal(), c.id(), null, 0L);
                expected.add(i % 2 == 0 ? "FIRST" : "SECOND");
                results.add(pool.submit(() -> memory.recall(ME, AgentDtos.Scope.personal(), "질문", SCREEN,
                        conversation).messages().getFirst().content()));
            }
            List<String> seen = new ArrayList<>();
            for (Future<String> result : results) {
                seen.add(result.get(5, TimeUnit.SECONDS));
            }
            assertThat(seen).containsExactlyElementsOf(expected);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void recallWithoutAConversationOnAThreadThatRanAStoredRecallUsesNothingStored() throws Exception {
        ConversationStore.Conversation c = store.seedConversation(ME, null, "수학", NOW);
        store.seedMessage(c.id(), "user", "저장 질문", NOW);
        store.seedMemory(ME, null, c.id(), "기억", NOW);
        ExecutorService thread = Executors.newSingleThreadExecutor();
        try {
            thread.submit(() -> memory.recall(ME, AgentDtos.Scope.personal(), "질문", SCREEN,
                    new ConversationMemory.StoredConversation(ME, AgentDtos.Scope.personal(), c.id(), null, 0L)))
                    .get(5, TimeUnit.SECONDS);

            ConversationMemory.Recall after = thread.submit(() -> memory.recall(ME, AgentDtos.Scope.personal(),
                    "질문", SCREEN)).get(5, TimeUnit.SECONDS);

            assertThat(after.messages()).isEqualTo(SCREEN);
            assertThat(after.summary()).isNull();
            assertThat(after.memories()).isEmpty();
        } finally {
            thread.shutdownNow();
        }
    }
}
