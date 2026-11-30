package com.my.tutipal_back.learning.conversation.service;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import com.my.tutipal_back.ai.client.AiClient;
import com.my.tutipal_back.ai.client.AiSlots;
import com.my.tutipal_back.ai.dto.AgentDtos;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.learning.conversation.ConversationProperties;
import com.my.tutipal_back.learning.conversation.repository.ConversationStore;

/**
 * PT-106 AC-21: refreshes a conversation's summary outside the chat turn (contract 6.5), after the turn's response
 * completed and its turn guard was released.
 *
 * <ul>
 *   <li>At most one run per conversation at a time (a second call returns at once); other conversations run
 *       concurrently.</li>
 *   <li>At most summary.max-concurrent runs server-wide (production: 1, so summaries never take every AiSlots seat
 *       from chat); without a free summary seat the run is skipped at once.</li>
 *   <li>Waits only a short configured time for an AiSlots seat, otherwise skips (the next turn retries).</li>
 *   <li>No CHAT quota: the user did not ask for it. Skipped while the Agent path is disabled.</li>
 *   <li>Failure keeps the previous summary. Logs only the conversation id and the error type, never text.</li>
 *   <li>The result is discarded if another summary became active or the conversation was deleted meanwhile.</li>
 * </ul>
 */
@Component
public class ConversationSummarizer {

    private static final Logger log = LoggerFactory.getLogger(ConversationSummarizer.class);
    /** Contract 6.5: summary text is at most 4000 characters (V21 CHECK). */
    static final int MAX_SUMMARY_LENGTH = 4000;

    private final ConversationStore store;
    private final ConversationService conversations;
    private final AiClient ai;
    private final AiSlots slots;
    private final SummaryPolicy policy;
    private final ConversationProperties properties;
    private final boolean agentEnabled;
    private final Set<Long> running = ConcurrentHashMap.newKeySet();
    /** Server-wide summary seats (separate from AiSlots: a summary holds one of each). */
    private final Semaphore seats;

    public ConversationSummarizer(ConversationStore store, ConversationService conversations, AiClient ai,
                                  AiSlots slots, SummaryPolicy policy, ConversationProperties properties,
                                  @Value("${app.ai.agent.enabled:false}") boolean agentEnabled) {
        this.store = store;
        this.conversations = conversations;
        this.ai = ai;
        this.slots = slots;
        this.policy = policy;
        this.properties = properties;
        this.agentEnabled = agentEnabled;
        this.seats = new Semaphore(properties.summary().maxConcurrent());
    }

    /** Never throws. */
    public void summarizeIfNeeded(long conversationId) {
        if (!agentEnabled || !running.add(conversationId)) {
            return;
        }
        try {
            summarize(conversationId);
        } catch (RuntimeException e) {
            log.warn("conversation summary skipped: conversation={} reason={}", conversationId,
                    e.getClass().getSimpleName());
        } finally {
            running.remove(conversationId);
        }
    }

    /** PT-130 uses the same provider/summary seat, with an unabridged input and no automatic-summary write. */
    public boolean tryStartRequested(long conversationId) { return running.add(conversationId); }
    public void finishRequested(long conversationId) { running.remove(conversationId); }

    /** Reuses inference only; the caller holds the conversation guard until its response finishes. */
    public String summarizeRequested(AgentDtos.Scope scope, List<AgentDtos.ContextMessage> messages,
                                     Runnable beforeCall, Runnable afterCall) {
        if (!seats.tryAcquire()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "요약 요청이 많아요. 잠시 후 다시 시도해 주세요");
        }
        try {
            return slots.run(properties.summary().slotWait(), () -> {
                beforeCall.run();
                String text = ai.summarizeRequested(scope, messages);
                afterCall.run();
                return ConversationService.cut(text.strip(), 1000);
            });
        } finally {
            seats.release();
        }
    }

    private void summarize(long conversationId) {
        Optional<AgentDtos.Scope> scope = conversations.scopeOf(conversationId);
        if (scope.isEmpty()) {
            return;
        }
        ConversationStore.Summary active = store.activeSummary(conversationId).orElse(null);
        long after = active == null ? 0L : active.toMessageId();
        int count = store.countMessagesAfter(conversationId, after);
        if (count - properties.summary().keepRecent() < properties.summary().threshold()) {
            return;
        }
        List<ConversationStore.Message> oldest = store.oldestMessagesAfter(conversationId, after, policy.maxInput());
        Optional<SummaryPlan> plan = policy.plan(active, count, oldest);
        if (plan.isEmpty()) {
            return;
        }
        SummaryPlan p = plan.get();
        if (!seats.tryAcquire()) {
            log.debug("conversation summary skipped, no free summary seat: conversation={}", conversationId);
            return;
        }
        String text;
        try {
            // Seat and slot waits can take seconds: re-check right before the model call so a conversation deleted
            // meanwhile never has its messages sent (a delete during the call itself is caught by saveSummary).
            text = slots.run(properties.summary().slotWait(),
                    () -> conversations.scopeOf(conversationId).isEmpty() ? null
                            : ai.summarize(scope.get(), p.messages(), p.previousSummary()));
        } finally {
            seats.release();
        }
        if (text == null) {
            log.debug("conversation summary skipped, deleted before the model call: conversation={}", conversationId);
            return;
        }
        String stored = ConversationService.cut(text.strip(), MAX_SUMMARY_LENGTH);
        if (stored.isEmpty()) {
            return;
        }
        if (!conversations.saveSummary(conversationId, p, stored)) {
            log.info("conversation summary discarded: conversation={}", conversationId);
        }
    }
}
