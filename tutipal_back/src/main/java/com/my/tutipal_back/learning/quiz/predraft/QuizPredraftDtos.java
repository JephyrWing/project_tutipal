package com.my.tutipal_back.learning.quiz.predraft;

import java.time.Instant;
import java.util.List;

import jakarta.validation.constraints.NotNull;

import com.my.tutipal_back.learning.quiz.dto.QuizDtos.QuizDraft;

/** PT-138 사전 퀴즈 초안 요청/응답 (화면 api/quizzes.js predraft). */
public final class QuizPredraftDtos {

    private QuizPredraftDtos() {
    }

    /**
     * UNAVAILABLE: 시작 전인 기관 회차 수업이 아님 · OFF: 꺼짐 · WAITING_MATERIAL: 인덱싱이 끝난 자료가 없음 ·
     * WAITING: 지금 자료로 아직 만들지 않음 (시작 window 전부터 만든다) · RUNNING · READY · FAILED (reason).
     */
    public enum PredraftState { UNAVAILABLE, OFF, WAITING_MATERIAL, WAITING, RUNNING, READY, FAILED }

    public record PredraftToggleRequest(@NotNull Boolean enabled) {
    }

    /** drafts: 내 아직 보내지 않은 사전 초안 (draftId 로 기존 approve · send API 를 쓴다). */
    public record PredraftStatus(boolean available, boolean enabled, PredraftState state, String reason,
                                 int draftCount, Instant updatedAt, List<QuizDraft> drafts) {
    }
}
