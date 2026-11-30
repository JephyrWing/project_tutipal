package com.my.tutipal_back.learning.conversation.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.deser.jdk.StringDeserializer;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/** PT-106 /api/conversations request and response bodies. Ids are strings in JSON (like HELP_CHAT). */
public final class ConversationDtos {

    private ConversationDtos() {
    }

    /** topic: required for a personal conversation; a session conversation uses the session topic. */
    public record CreateRequest(@Size(max = 30, message = "주제는 30자까지 쓸 수 있어요") String topic,
                                @Positive(message = "수업 번호가 올바르지 않아요") Long sessionId) {
    }

    /**
     * clientMessageId: UUID the screen makes per question and keeps for a resend of the same text (idempotency key).
     * Optional for older callers; without it every request is a new turn.
     */
    public record MessageRequest(@NotBlank(message = "질문을 입력해 주세요")
                                 @Size(max = 8000, message = "질문은 8000자까지 쓸 수 있어요") String content,
                                 @Pattern(regexp = UUID_PATTERN, message = "clientMessageId 형식이 올바르지 않아요")
                                 String clientMessageId,
                                 @Size(max = 4000, message = "화면 요약은 4000자까지 보낼 수 있어요")
                                 @JsonDeserialize(using = ScreenSummaryDeserializer.class) String screenSummary) {

        public MessageRequest(String content) {
            this(content, null, null);
        }

        public MessageRequest(String content, String clientMessageId) {
            this(content, clientMessageId, null);
        }

        /** Parsed key (validated by the pattern above), or null when not sent. */
        public UUID clientMessageIdValue() {
            return clientMessageId == null ? null : UUID.fromString(clientMessageId);
        }
    }

    /** Reject scalar coercion for this optional field without changing other API consumers. */
    public static final class ScreenSummaryDeserializer extends StringDeserializer {
        @Override
        public String deserialize(JsonParser parser, DeserializationContext context) {
            if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                return context.reportInputMismatch(String.class, "screenSummary must be a string or null");
            }
            return parser.getString();
        }
    }

    private static final String UUID_PATTERN =
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$";

    public record MemoryRequest(@NotBlank(message = "기억할 내용을 입력해 주세요")
                                @Size(max = 1000, message = "기억은 1000자까지 쓸 수 있어요") String text) {
    }

    /** PUT /{id}/saved: true = keep beyond the retention period ("저장"), false = follow it again. */
    public record SaveRequest(@NotNull(message = "saved 값을 보내 주세요") Boolean saved) {
    }

    /** Response of the save toggle. savedAt: first time it was saved, null when not saved. */
    public record SavedState(String id, boolean saved, Instant savedAt) {
    }

    /** saved / savedAt: the owner's "저장" (kept beyond retention). */
    public record ListItem(String id, String topic, String title, String sessionId, int messageCount,
                           Instant lastMessageAt, boolean saved, Instant savedAt) {
    }

    /** nextCursor: opaque, null on the last page. */
    /**
     * personalRetentionDays: app.ai.conversations.personal-retention-days as the server runs it (unsaved personal
     * conversations are deleted that many days after the last activity), so the screen's notice matches.
     */
    public record Page(List<ListItem> items, String nextCursor, boolean hasMore, int personalRetentionDays) {
    }

    public record SummaryView(String text, Instant updatedAt) {
    }

    public record MemoryView(String id, String text, Instant createdAt) {
    }

    /** personalRetentionDays: the server's personal retention setting (same meaning as in {@link Page}). */
    public record Detail(String id, String topic, String title, String sessionId, int messageCount, Instant createdAt,
                         Instant lastMessageAt, SummaryView summary, List<MemoryView> memories, boolean saved,
                         Instant savedAt, int personalRetentionDays) {
    }

    public record MessageView(String id, String role, String content, Instant createdAt) {
    }

    /** items: ascending inside the page; nextBefore: pass as ?before= for the older page, null when none. */
    public record MessagePage(List<MessageView> items, String nextBefore, boolean hasMore) {
    }

    /**
     * SSE saved event. answer / replaced are sent only when the stored answer is not the one just streamed (a
     * concurrent request with the same clientMessageId saved first): the screen then shows {@code answer}.
     */
    public record Saved(String userMessageId, String assistantMessageId,
                        @JsonInclude(JsonInclude.Include.NON_NULL) String answer,
                        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean replaced) {

        public Saved(String userMessageId, String assistantMessageId) {
            this(userMessageId, assistantMessageId, null, null);
        }
    }
}
