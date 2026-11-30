package com.my.tutipal_back.learning.conversation.service;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import com.my.tutipal_back.ai.client.AiCallAbandonedException;
import com.my.tutipal_back.ai.dto.AgentDtos;
import com.my.tutipal_back.ai.quota.AiFeature;
import com.my.tutipal_back.ai.quota.AiQuota;
import com.my.tutipal_back.ai.quota.AiQuotaTicket;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.learning.conversation.repository.ConversationStore;
import com.my.tutipal_back.sessions.entity.SessionRole;
import com.my.tutipal_back.sessions.service.StudySessionService;

/** PT-130: explicit, ephemeral summary of a fixed stored transcript; never writes automatic summaries. */
@Service
public class RequestedSummaryService {
    private final ConversationStore store;
    private final StudySessionService sessions;
    private final ConversationSummarizer summarizer;
    private final AiQuota quota;

    public RequestedSummaryService(ConversationStore store, StudySessionService sessions,
                                   ConversationSummarizer summarizer, AiQuota quota) {
        this.store = store;
        this.sessions = sessions;
        this.summarizer = summarizer;
        this.quota = quota;
    }

    public final class Opened implements AutoCloseable {
        private final long userId;
        private final ConversationStore.Conversation conversation;
        private final List<AgentDtos.ContextMessage> messages;
        private final AiQuotaTicket ticket;
        private final AtomicBoolean closed = new AtomicBoolean();
        private Opened(long userId, ConversationStore.Conversation c,
                       List<AgentDtos.ContextMessage> messages, AiQuotaTicket ticket) {
            this.userId = userId;
            this.conversation = c;
            this.messages = messages;
            this.ticket = ticket;
        }
        @Override public void close() {
            if (closed.compareAndSet(false, true)) {
                ticket.releaseIfUnused();
                summarizer.finishRequested(conversation.id());
            }
        }
    }

    public Opened open(long userId, long id) {
        ConversationStore.Conversation c = accessible(userId, id);
        if (!summarizer.tryStartRequested(id)) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "이 대화를 요약하고 있어요. 끝난 뒤 다시 요청해 주세요");
        }
        try {
            // 41 is a sentinel: never silently choose only the oldest/newest 40 messages.
            List<ConversationStore.Message> rows = store.oldestMessagesAfter(id, 0, 41);
            if (rows.size() > 40 || rows.stream().anyMatch(m -> m.content().length() > 8000)
                    || rows.stream().mapToInt(m -> m.content().length()).sum() > 12000) {
                throw new ApiException(HttpStatus.BAD_REQUEST,
                        "요약 범위는 최대 40메시지·합계 12000자·메시지당 8000자예요. 이보다 짧은 대화에서 요청해 주세요");
            }
            if (rows.size() < 2 || !rows.getFirst().role().equals("user")
                    || !rows.getLast().role().equals("assistant") || rows.size() % 2 != 0) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "저장된 질문과 답변이 한 쌍 이상 있어야 요약할 수 있어요");
            }
            accessible(userId, id);
            List<AgentDtos.ContextMessage> messages = rows.stream()
                    .map(m -> new AgentDtos.ContextMessage(m.role(), m.content())).toList();
            return new Opened(userId, c, messages, quota.reserve(userId, AiFeature.CHAT));
        } catch (RuntimeException | Error e) {
            summarizer.finishRequested(id);
            throw e;
        }
    }

    public String run(Opened opened, Runnable heartbeat) {
        return opened.ticket.run(() -> summarizer.summarizeRequested(scope(opened.conversation), opened.messages,
                () -> {
                    try {
                        accessible(opened.userId, opened.conversation.id());
                        heartbeat.run();
                    } catch (RuntimeException e) { throw new AiCallAbandonedException(e); }
                }, () -> accessible(opened.userId, opened.conversation.id())));
    }

    private ConversationStore.Conversation accessible(long userId, long id) {
        var c = store.findOwned(userId, id).orElseThrow(
                () -> new ApiException(HttpStatus.NOT_FOUND, "대화를 찾을 수 없어요"));
        if (c.sessionId() != null && sessions.requireActiveRole(userId, c.sessionId()) != SessionRole.STUDENT) {
            throw new ApiException(HttpStatus.FORBIDDEN, "수업 대화 요약은 참여 중인 학생만 만들 수 있어요");
        }
        return c;
    }

    private static AgentDtos.Scope scope(ConversationStore.Conversation c) {
        return c.sessionId() == null ? AgentDtos.Scope.personal() : AgentDtos.Scope.session(c.sessionId());
    }
}
