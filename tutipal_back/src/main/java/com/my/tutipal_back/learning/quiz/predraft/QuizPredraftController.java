package com.my.tutipal_back.learning.quiz.predraft;

import jakarta.validation.Valid;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.my.tutipal_back.learning.quiz.predraft.QuizPredraftDtos.PredraftStatus;
import com.my.tutipal_back.learning.quiz.predraft.QuizPredraftDtos.PredraftToggleRequest;

/** PT-138 선생님 전용: 사전 퀴즈 초안 켜기 · 상태. 초안 승인 · 보내기는 QuizController 의 drafts API. */
@RestController
@RequestMapping("/api/sessions/{sessionId}/quizzes/predraft")
public class QuizPredraftController {

    private final QuizPredraftService service;

    public QuizPredraftController(QuizPredraftService service) {
        this.service = service;
    }

    @GetMapping
    public PredraftStatus status(@AuthenticationPrincipal OAuth2User me, @PathVariable Long sessionId) {
        return service.status(userId(me), sessionId);
    }

    @PutMapping
    public PredraftStatus toggle(@AuthenticationPrincipal OAuth2User me, @PathVariable Long sessionId,
                                 @Valid @RequestBody PredraftToggleRequest request) {
        return service.setEnabled(userId(me), sessionId, request.enabled());
    }

    private static Long userId(OAuth2User me) {
        return Long.valueOf(me.getName());
    }
}
