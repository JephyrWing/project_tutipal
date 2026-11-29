package com.my.tutipal_back.learning.tutor.service;

import static com.my.tutipal_back.ai.quota.AiQuotaFixtures.hasRoom;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.my.tutipal_back.ai.client.AiClient;
import com.my.tutipal_back.ai.client.AiSlots;
import com.my.tutipal_back.ai.quota.AiFeature;
import com.my.tutipal_back.ai.quota.AiQuota;
import com.my.tutipal_back.ai.quota.AiQuotaFixtures;
import com.my.tutipal_back.ai.quota.MutableClock;
import com.my.tutipal_back.common.support.SseLiveness;
import com.my.tutipal_back.learning.tutor.dto.ChatRequest;
import com.my.tutipal_back.rag.service.RagSearchService;
import com.my.tutipal_back.sessions.service.StudySessionService;

/**
 * WBS 91 Codex round 1: a real AiSlots wait. The only seat is busy, the question waits, the client disconnects
 * without any emitter callback firing (the flag stays false), then the seat frees. The active probe (a write that
 * fails like a broken connection) must stop the turn before the model call and refund the CHAT.
 */
class TutorServiceSlotWaitStopTest {

    private static final long USER = 2L;
    private static final ChatRequest PERSONAL = new ChatRequest("수학",
            List.of(new ChatRequest.Message("user", "미분이 뭐야?")), null, null, null);

    private static final class Gone extends RuntimeException {
    }

    private final AiClient ai = mock(AiClient.class);
    private final AiSlots slots = new AiSlots(1, Duration.ofSeconds(5));
    private final AiQuota quota = AiQuotaFixtures.quota(1, Duration.ofHours(1),
            new MutableClock(Instant.parse("2026-11-29T00:00:00Z")));
    private final TutorService service = new TutorService(ai, mock(StudySessionService.class),
            mock(RagSearchService.class), slots, quota, null, null, false, StudentQuestionSink.NONE);

    /** Fake client connection behind the emitter: writes fail once it is closed. */
    private final AtomicBoolean connected = new AtomicBoolean(true);
    private final List<String> written = new CopyOnWriteArrayList<>();
    private final SseLiveness liveness = new SseLiveness(comment -> {
        if (!connected.get()) {
            throw new IOException("broken pipe");
        }
        written.add(comment);
    }, Gone::new);

    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final CountDownLatch seatTaken = new CountDownLatch(1);
    private final CountDownLatch freeSeat = new CountDownLatch(1);

    @AfterEach
    void stop() {
        freeSeat.countDown();
        executor.shutdownNow();
    }

    /** Another AI call holds the only seat until freeSeat. */
    private Future<?> occupyTheOnlySeat() throws InterruptedException {
        Future<?> holder = executor.submit(() -> slots.run(() -> {
            seatTaken.countDown();
            try {
                return freeSeat.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }));
        assertThat(seatTaken.await(2, TimeUnit.SECONDS)).isTrue();
        return holder;
    }

    private Future<?> askAndWaitForASeat() throws Exception {
        OpenedChat opened = service.openChat(USER, PERSONAL);
        Future<?> chat = executor.submit(() -> {
            service.chat(USER, PERSONAL, opened, s -> { }, d -> liveness.check(), e -> { }, liveness::probe);
            return null;
        });
        Thread.sleep(200);
        assertThat(chat).as("the question must still be waiting for the seat").isNotDone();
        return chat;
    }

    @Test
    void clientThatDisconnectedWhileWaitingIsNotSentToTheModelAndIsRefunded() throws Exception {
        Future<?> holder = occupyTheOnlySeat();
        Future<?> chat = askAndWaitForASeat();

        connected.set(false);                  // stop button / closed window: no callback, flag still false
        assertThat(liveness.isGone()).isFalse();
        freeSeat.countDown();
        holder.get(2, TimeUnit.SECONDS);

        assertThatThrownBy(() -> chat.get(2, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class).cause().isInstanceOf(Gone.class);
        verify(ai, never()).chatStream(anyString(), anyList(), any());
        assertThat(liveness.isGone()).isTrue();
        assertThat(hasRoom(quota, USER, AiFeature.CHAT)).isTrue();
        assertThat(slots.run(() -> "seat returned")).isEqualTo("seat returned");
    }

    @Test
    void clientStillConnectedAfterTheWaitGetsOneProbeThenTheModelAndIsCounted() throws Exception {
        doAnswer(inv -> {
            Consumer<String> onDelta = inv.getArgument(2);
            onDelta.accept("답");
            return null;
        }).when(ai).chatStream(anyString(), anyList(), any());
        Future<?> holder = occupyTheOnlySeat();
        Future<?> chat = askAndWaitForASeat();

        freeSeat.countDown();
        holder.get(2, TimeUnit.SECONDS);
        chat.get(2, TimeUnit.SECONDS);

        assertThat(written).containsExactly(SseLiveness.PROBE_COMMENT);
        verify(ai, times(1)).chatStream(anyString(), anyList(), any());
        assertThat(hasRoom(quota, USER, AiFeature.CHAT)).isFalse();
    }
}
