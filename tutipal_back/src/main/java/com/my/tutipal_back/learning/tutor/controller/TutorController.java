package com.my.tutipal_back.learning.tutor.controller;

import java.io.IOException;
import java.util.Map;

import jakarta.validation.Valid;

import org.springframework.http.MediaType;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.my.tutipal_back.learning.tutor.dto.ChatRequest;
import com.my.tutipal_back.learning.tutor.dto.TutorCapabilities;
import com.my.tutipal_back.learning.tutor.service.OpenedChat;
import com.my.tutipal_back.learning.tutor.service.TutorService;
import com.my.tutipal_back.ai.client.AiUnavailableException;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.common.support.SseLiveness;

@RestController
@RequestMapping("/api/tutor")
public class TutorController {

    private static final long TIMEOUT_MS = 10 * 60 * 1000L;
    private static final long PING_MS = 15_000L;

    /** 화면이 연결을 끊었거나(중지 · 창 닫기) 시간이 다 됨 → 더 보낼 곳이 없으니 생성을 멈춘다. */
    private static final class ClientGone extends RuntimeException {
        ClientGone() {
            super(null, null, false, false);
        }
    }

    private final TutorService tutor;

    public TutorController(TutorService tutor) {
        this.tutor = tutor;
    }

    @GetMapping("/capabilities")
    public ResponseEntity<TutorCapabilities> capabilities(@AuthenticationPrincipal OAuth2User me) {
        // 공통 SecurityFilterChain 인증과 함께, 인증 없는 직접 호출도 거절한다.
        if (me == null) {
            throw new ApiException(org.springframework.http.HttpStatus.UNAUTHORIZED, "로그인이 필요해요");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(tutor.capabilities());
    }

    /**
     * SSE 이벤트: (자료를 찾았으면) sources {"items": [출처]} → delta {"t": 조각} 여러 번 → (PT-85 Agent 경로면)
     * agent {route, suggestHelp, variant, answerHidden, retryable, helpDraft} → done, 실패하면 error {"message": …}.
     */
    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chat(@AuthenticationPrincipal OAuth2User me, @Valid @RequestBody ChatRequest request) {
        Long userId = Long.valueOf(me.getName());
        // 권한 확인 + CHAT 한도 예약(+ Agent 턴이면 사용자당 동시 턴 자리)은 스트림을 열기 전에:
        // 거절은 SSE 가 아니라 HTTP 403/410/429 로 나간다
        OpenedChat opened = tutor.openChat(userId, request);
        SseEmitter emitter = new SseEmitter(TIMEOUT_MS);
        // 콜백(timeout · error · completion)은 즉시 gone. 모델 호출 직전 · Agent 줄마다는 probe 로 주석 한 줄을 실제로 써 본다
        SseLiveness liveness = SseLiveness.of(emitter, ClientGone::new);

        // 답변이 끝날 때까지 기다리는 일이라 가상 스레드 하나에 맡긴다
        try {
            Thread.ofVirtual().name("tutor-chat").start(() -> {
                try {
                    tutor.chat(userId, request, opened,
                            sources -> send(emitter, "sources", Map.of("items", sources)), delta -> {
                                liveness.check();   // 다음 조각에서 멈춤 → AI 스트림 닫힘 → GPU 자리 반납
                                send(emitter, "delta", Map.of("t", delta));
                            },
                            event -> send(emitter, "agent", event),
                            // WBS 91: 모델 호출 직전(AiSlots 대기 뒤) · PT-85 출력 없는 구간의 ping 줄마다 능동 확인.
                            // FastAPI ping 줄 자체는 SSE 이벤트로 보내지 않고, 화면이 무시하는 주석 한 줄만 쓴다
                            liveness::probe);
                    send(emitter, "done", Map.of());
                    emitter.complete();
                } catch (ClientGone e) {
                    quietComplete(emitter);
                } catch (ApiException | AiUnavailableException e) {
                    finishWithError(emitter, e.getMessage());
                } catch (RuntimeException e) {
                    finishWithError(emitter, "답변 중 문제가 생겼어요");
                }
            });
        } catch (RuntimeException | Error e) {
            opened.release();                         // 스레드를 못 띄웠으면 모델을 안 불렀으니 예약 · 턴 자리 반납
            throw e;
        }

        // 모델을 처음 올리는 동안 조각이 한참 안 올 수 있음 → 주기적으로 주석 한 줄(": ping")을 보내
        // Cloudflare Tunnel(100초 무응답 시 끊음) 같은 중간 장치가 연결을 닫지 않게 한다. 화면은 주석을 무시.
        Thread.ofVirtual().name("tutor-ping").start(() -> {
            while (!liveness.isGone()) {
                try {
                    Thread.sleep(PING_MS);
                } catch (InterruptedException e) {
                    return;
                }
                liveness.ping();                       // 보낼 수 없으면 화면이 떠난 것 → 생성도 멈춤
            }
        });
        return emitter;
    }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<Map<String, Object>> rejectChat(ApiException error) {
        return ResponseEntity.status(error.getStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .body(error.responseBody());
    }

    private static void finishWithError(SseEmitter emitter, String message) {
        try {
            send(emitter, "error", Map.of("message", message));
            emitter.complete();
        } catch (ClientGone e) {
            quietComplete(emitter);
        }
    }

    private static void quietComplete(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (IllegalStateException ignored) {
            // 이미 끝난 응답
        }
    }

    /** 끊긴 연결에 보내면 IOException, 이미 끝난 emitter 면 IllegalStateException → 둘 다 ClientGone */
    private static void send(SseEmitter emitter, String name, Object data) {
        try {
            emitter.send(SseEmitter.event().name(name).data(data, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            throw new ClientGone();
        }
    }
}
