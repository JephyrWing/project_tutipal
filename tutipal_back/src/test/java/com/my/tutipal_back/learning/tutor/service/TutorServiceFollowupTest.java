package com.my.tutipal_back.learning.tutor.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

import com.my.tutipal_back.ai.client.*;
import com.my.tutipal_back.ai.dto.AgentDtos;
import com.my.tutipal_back.ai.quota.*;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.learning.quiz.service.QuizVariantAccess;
import com.my.tutipal_back.learning.tutor.dto.ChatRequest;
import com.my.tutipal_back.rag.service.RagSearchService;
import com.my.tutipal_back.sessions.entity.SessionRole;
import com.my.tutipal_back.sessions.service.StudySessionService;

/** 10734/10951: OFF 거절·일반 질문 유지와 출력 전후 중지 정산. 실제 모델 품질 검사는 아니다. */
class TutorServiceFollowupTest {
    private final AiClient ai = mock(AiClient.class);
    private final StudySessionService sessions = mock(StudySessionService.class);
    private final RagSearchService rag = mock(RagSearchService.class);
    private final AiSlots slots = mock(AiSlots.class);
    private final QuizVariantAccess variants = mock(QuizVariantAccess.class);
    private final AiQuota quota = AiQuotaFixtures.quota(1, Duration.ofHours(1),
            new MutableClock(Instant.parse("2026-11-29T00:00:00Z")));

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setup() {
        when(sessions.requireActiveRole(2L, 10L)).thenReturn(SessionRole.STUDENT);
        when(slots.run(any(Supplier.class))).thenAnswer(i -> ((Supplier<?>) i.getArgument(0)).get());
    }

    private TutorService service(boolean on) {
        return new TutorService(ai, sessions, rag, slots, quota, variants,
                new AgentContextAssembler(new NoStoredConversationMemory()), on);
    }

    private ChatRequest request(Long sessionId, Long quizId) {
        return new ChatRequest("수학", List.of(new ChatRequest.Message("user", "설명해 줘")), sessionId, quizId, null);
    }

    @Test
    void offVariantReservesNothingAndOrdinaryChatStillRuns() {
        TutorService service = service(false);
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> service.openChat(2L, request(10L, 77L)))
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                        assertThat(e.getCode()).isEqualTo("VARIANT_DISABLED");
                    });
        }
        verifyNoInteractions(ai, variants, rag, slots);
        assertThat(AiQuotaFixtures.hasRoom(quota, 2L, AiFeature.CHAT)).isTrue();
        doAnswer(i -> { java.util.function.Consumer<String> out = i.getArgument(2); out.accept("일반 답변");
            return null; }).when(ai).chatStream(anyString(), anyList(), any());
        ChatRequest ordinary = request(null, null);
        var out = new java.util.ArrayList<String>();
        service.chat(2L, ordinary, service.openChat(2L, ordinary), s -> { }, out::add);
        assertThat(out).containsExactly("일반 답변");
        verify(ai).chatStream(anyString(), anyList(), any());
        verify(ai, never()).agentStream(any(), any());
    }

    @Test
    void formatTeacherAndSessionDenialsPrecedeOff() {
        TutorService service = service(false);
        assertStatus(() -> service.openChat(2L, request(null, 77L)), HttpStatus.BAD_REQUEST);
        when(sessions.requireActiveRole(2L, 10L)).thenReturn(SessionRole.TEACHER);
        assertStatus(() -> service.openChat(2L, request(10L, 77L)), HttpStatus.FORBIDDEN);
        for (HttpStatus denial : List.of(HttpStatus.NOT_FOUND, HttpStatus.GONE)) {
            doThrow(new ApiException(denial, "거절")).when(sessions).requireActiveRole(2L, 10L);
            assertStatus(() -> service.openChat(2L, request(10L, 77L)), denial);
        }
        verifyNoInteractions(ai, variants, rag, slots);
        assertThat(AiQuotaFixtures.hasRoom(quota, 2L, AiFeature.CHAT)).isTrue();
    }

    private void assertStatus(Runnable call, HttpStatus status) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.getStatus()).isEqualTo(status));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ping", "start", "delta", "delta_ping", "variant"})
    void stopBeforeOutputRefundsButDeltaOrVariantCommits(String stage) {
        TutorService service = service(true);
        RuntimeException gone = new IllegalStateException("receiver stopped");
        int[] beats = {0};
        when(ai.agentStream(any(), any())).thenAnswer(i -> {
            AgentListener listener = i.getArgument(1);
            switch (stage) {
                case "ping" -> listener.onPing();
                case "start" -> listener.onStart(List.of());
                case "delta" -> listener.onDelta("첫 출력");
                case "delta_ping" -> { listener.onDelta("첫 출력"); listener.onPing(); }
                case "variant" -> listener.onVariant(new AgentDtos.VariantResult("failed", 1, null, List.of("invalid_original")));
                default -> throw new AssertionError(stage);
            }
            throw new AssertionError("stop should escape");
        });
        ChatRequest req = request(null, null);
        assertThatThrownBy(() -> service.chat(2L, req, service.openChat(2L, req), s -> { },
                d -> { if (stage.equals("delta")) throw gone; }, e -> { }, () -> { if (++beats[0] > 1) throw gone; }))
                .isSameAs(gone);
        boolean beforeOutput = !stage.startsWith("delta") && !stage.equals("variant");
        assertThat(AiQuotaFixtures.hasRoom(quota, 2L, AiFeature.CHAT)).isEqualTo(beforeOutput);
        if (beforeOutput) {
            OpenedChat next = service.openChat(2L, req);
            next.release();
            assertThat(AiQuotaFixtures.hasRoom(quota, 2L, AiFeature.CHAT)).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"sources", "research"})
    void sourcesAndResearchAreNotOutputWhenReceiverStops(String stage) {
        when(sessions.chatSettings(2L, 10L)).thenReturn(
                new com.my.tutipal_back.sessions.dto.ChatSettings("수학", 2, true, true));
        when(rag.search(eq(10L), anyString(), eq(3))).thenReturn(
                List.of(new com.my.tutipal_back.rag.dto.RagHit("a.pdf", 1, "자료", 0.9)));
        TutorService service = service(true);
        RuntimeException gone = new IllegalStateException("receiver stopped");
        when(ai.agentStream(any(), any())).thenAnswer(i -> {
            if (stage.equals("research")) return new AgentOutcome.NeedSearch("다시", Map.of("v", 1));
            AgentDtos.AgentChatRequest sent = i.getArgument(0);
            AgentListener listener = i.getArgument(1);
            listener.onStart(List.of(sent.materials().getFirst().id()));
            throw new AssertionError("sources send should stop");
        });
        ChatRequest req = request(10L, null);
        int[] beats = {0};
        assertThatThrownBy(() -> service.chat(2L, req, service.openChat(2L, req),
                s -> { throw gone; }, d -> { }, e -> { }, () -> {
                    if (stage.equals("research") && ++beats[0] > 1) throw gone;
                })).isSameAs(gone);
        assertThat(AiQuotaFixtures.hasRoom(quota, 2L, AiFeature.CHAT)).isTrue();
        verify(ai, times(1)).agentStream(any(), any());
    }
}
