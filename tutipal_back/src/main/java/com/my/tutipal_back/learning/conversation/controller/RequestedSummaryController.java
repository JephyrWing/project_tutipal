package com.my.tutipal_back.learning.conversation.controller;

import java.io.IOException;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import com.my.tutipal_back.ai.client.AiCallAbandonedException;
import com.my.tutipal_back.ai.client.AiUnavailableException;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.common.support.SseLiveness;
import com.my.tutipal_back.learning.conversation.service.RequestedSummaryService;

/** A single complete delta followed by done; no saved event, persistence, or partial summary. */
@RestController
public class RequestedSummaryController {
    private final RequestedSummaryService summaries;
    public RequestedSummaryController(RequestedSummaryService summaries) { this.summaries = summaries; }

    @PostMapping(value = "/api/conversations/{id}/requested-summary", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter summarize(@AuthenticationPrincipal OAuth2User me, @PathVariable long id) {
        var opened = summaries.open(Long.parseLong(me.getName()), id);
        var emitter = new SseEmitter(600_000L);
        var live = SseLiveness.of(emitter, Gone::new);
        try {
            Thread.ofVirtual().name("requested-summary").start(() -> {
                try (opened) {
                    String result = summaries.run(opened, live::probe);
                    live.probe();
                    send(emitter, "delta", Map.of("t", result));
                    send(emitter, "done", Map.of());
                    emitter.complete();
                } catch (Gone e) {
                    emitter.complete();
                } catch (AiCallAbandonedException e) {
                    if (e.reason() instanceof Gone) emitter.complete();
                    else finishError(emitter, e.reason().getMessage());
                } catch (ApiException | AiUnavailableException e) {
                    finishError(emitter, e.getMessage());
                } catch (RuntimeException e) {
                    finishError(emitter, "요약을 만들지 못했어요. 다시 시도해 주세요");
                }
            });
        } catch (RuntimeException | Error e) {
            opened.close();
            throw e;
        }
        Thread.ofVirtual().name("requested-summary-ping").start(() -> {
            while (!live.isGone()) {
                try { Thread.sleep(15_000L); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                live.ping();
            }
        });
        return emitter;
    }

    private static void finishError(SseEmitter emitter, String message) {
        try { send(emitter, "error", Map.of("message", message)); }
        catch (Gone ignored) { /* disconnected */ }
        emitter.complete();
    }
    @ExceptionHandler(ApiException.class)
    ResponseEntity<Map<String, Object>> reject(ApiException e) {
        return ResponseEntity.status(e.getStatus()).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("status", e.getStatus().value(), "message", e.getMessage()));
    }
    private static void send(SseEmitter emitter, String name, Object data) {
        try { emitter.send(SseEmitter.event().name(name).data(data, MediaType.APPLICATION_JSON)); }
        catch (IOException | IllegalStateException e) { throw new Gone(); }
    }
    private static final class Gone extends RuntimeException {
        Gone() { super(null, null, false, false); }
    }
}
