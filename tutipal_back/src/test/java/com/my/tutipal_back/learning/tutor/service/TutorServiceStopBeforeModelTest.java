package com.my.tutipal_back.learning.tutor.service;

import static com.my.tutipal_back.ai.quota.AiQuotaFixtures.hasRoom;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.my.tutipal_back.ai.client.AgentOutcome;
import com.my.tutipal_back.ai.client.AiClient;
import com.my.tutipal_back.ai.client.AiSlots;
import com.my.tutipal_back.ai.dto.AgentDtos;
import com.my.tutipal_back.ai.quota.AiFeature;
import com.my.tutipal_back.ai.quota.AiQuota;
import com.my.tutipal_back.ai.quota.AiQuotaFixtures;
import com.my.tutipal_back.ai.quota.MutableClock;
import com.my.tutipal_back.learning.quiz.service.QuizVariantAccess;
import com.my.tutipal_back.learning.tutor.dto.ChatRequest;
import com.my.tutipal_back.rag.dto.RagHit;
import com.my.tutipal_back.rag.service.RagSearchService;
import com.my.tutipal_back.sessions.dto.ChatSettings;
import com.my.tutipal_back.sessions.entity.SessionRole;
import com.my.tutipal_back.sessions.service.StudySessionService;

/**
 * WBS 91: a chat stopped while it waited for an AiSlots seat must not call the model and must not cost a CHAT.
 * The heartbeat stands in for the controller's client-gone check (stop button, closed window, SSE timeout).
 */
class TutorServiceStopBeforeModelTest {

    private static final long USER = 2L;
    private static final long SESSION = 10L;
    private static final ChatRequest PERSONAL = new ChatRequest("수학",
            List.of(new ChatRequest.Message("user", "미분이 뭐야?")), null, null, null);
    private static final ChatRequest STUDENT = new ChatRequest("파이썬",
            List.of(new ChatRequest.Message("user", "range가 뭐예요?")), SESSION, null, null);
    private static final AgentDtos.Meta META = new AgentDtos.Meta("student", "concept", List.of("classify", "respond"),
            1, 1, false, 0, null, false, new AgentDtos.ContextReport(100, 3000,
                    Map.of("messages", 0, "memories", 0, "materials", 0, "screenSummary", 0), List.of()),
            List.of(), null);

    private final AiClient ai = mock(AiClient.class);
    private final StudySessionService sessions = mock(StudySessionService.class);
    private final RagSearchService rag = mock(RagSearchService.class);
    private final AiSlots slots = mock(AiSlots.class);
    private final AiQuota quota = AiQuotaFixtures.quota(1, Duration.ofHours(1),
            new MutableClock(Instant.parse("2026-11-29T00:00:00Z")));
    private final List<String> deltas = new ArrayList<>();
    private final List<AgentDtos.AgentEvent> events = new ArrayList<>();
    private final RuntimeException gone = new IllegalStateException("client gone");

    @BeforeEach
    @SuppressWarnings("unchecked")
    void collaborators() {
        when(slots.run(any(Supplier.class))).thenAnswer(inv -> ((Supplier<?>) inv.getArgument(0)).get());
        when(sessions.requireActiveRole(USER, SESSION)).thenReturn(SessionRole.STUDENT);
        when(sessions.chatSettings(USER, SESSION)).thenReturn(new ChatSettings("파이썬", 2, true, true));
        when(rag.search(eq(SESSION), anyString(), anyInt())).thenReturn(List.of(new RagHit("a.pdf", 1, "자료", 0.9)));
    }

    private TutorService service(boolean agentEnabled) {
        return new TutorService(ai, sessions, rag, slots, quota, mock(QuizVariantAccess.class),
                new AgentContextAssembler(new NoStoredConversationMemory()), agentEnabled, StudentQuestionSink.NONE);
    }

    @Test
    void legacyChatStoppedWhileWaitingForASeatSkipsTheModelAndIsRefunded() {
        TutorService service = service(false);
        OpenedChat opened = service.openChat(USER, PERSONAL);

        assertThatThrownBy(() -> service.chat(USER, PERSONAL, opened, s -> { }, deltas::add, events::add,
                () -> { throw gone; })).isSameAs(gone);

        verify(ai, never()).chatStream(anyString(), anyList(), any());
        assertThat(deltas).isEmpty();
        assertThat(hasRoom(quota, USER, AiFeature.CHAT)).isTrue();
    }

    @Test
    void legacyChatStillWantedRunsTheModelOnceAndIsCounted() {
        TutorService service = service(false);
        AtomicInteger beats = new AtomicInteger();
        OpenedChat opened = service.openChat(USER, PERSONAL);

        service.chat(USER, PERSONAL, opened, s -> { }, deltas::add, events::add, beats::incrementAndGet);

        assertThat(beats).hasValue(1);
        verify(ai).chatStream(anyString(), anyList(), any());
        assertThat(hasRoom(quota, USER, AiFeature.CHAT)).isFalse();
    }

    @Test
    void agentChatStoppedBeforeTheFirstFastApiCallIsRefunded() {
        TutorService service = service(true);
        OpenedChat opened = service.openChat(USER, PERSONAL);

        assertThatThrownBy(() -> service.chat(USER, PERSONAL, opened, s -> { }, deltas::add, events::add,
                () -> { throw gone; })).isSameAs(gone);

        verify(ai, never()).agentStream(any(), any());
        assertThat(events).isEmpty();
        assertThat(hasRoom(quota, USER, AiFeature.CHAT)).isTrue();
    }

    @Test
    void agentChatStoppedAfterResearchButBeforeOutputIsRefunded() {
        when(ai.agentStream(any(), any())).thenReturn(new AgentOutcome.NeedSearch("range 함수", Map.of("v", 1)));
        TutorService service = service(true);
        AtomicInteger beats = new AtomicInteger();
        OpenedChat opened = service.openChat(USER, STUDENT);

        assertThatThrownBy(() -> service.chat(USER, STUDENT, opened, s -> { }, deltas::add, events::add, () -> {
            if (beats.incrementAndGet() > 1) {
                throw gone;          // first beat: before the first call; second: before the re-search call
            }
        })).isSameAs(gone);

        verify(ai, times(1)).agentStream(any(), any());
        assertThat(hasRoom(quota, USER, AiFeature.CHAT)).isTrue();
    }

    @Test
    void stoppedTurnStillReleasesTheConcurrentTurnSeat() {
        TutorService service = service(true);
        OpenedChat first = service.openChat(USER, PERSONAL);

        assertThatThrownBy(() -> service.chat(USER, PERSONAL, first, s -> { }, deltas::add, events::add,
                () -> { throw gone; })).isSameAs(gone);

        // the refund and the released turn seat let the very next question open again (quota limit is 1)
        OpenedChat next = service.openChat(USER, PERSONAL);
        next.release();
    }
}
