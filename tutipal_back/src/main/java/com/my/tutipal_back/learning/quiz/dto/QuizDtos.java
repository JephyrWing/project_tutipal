package com.my.tutipal_back.learning.quiz.dto;

import java.time.Instant;
import java.util.List;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import com.my.tutipal_back.learning.quiz.entity.GradedBy;
import com.my.tutipal_back.learning.quiz.entity.QuizType;

/** 이해도 질문 요청/응답 모양 (화면 api/types.js 와 1:1). 작은 record 들이라 한 파일에 모음. */
public final class QuizDtos {

    private QuizDtos() {
    }

    /** 직접 출제와 AI 초안의 승인·전송에 공통으로 쓰는 질문 내용. */
    public record CreateQuizRequest(
            @NotNull QuizType type,
            @NotBlank @Size(max = 1000) String question,
            @Size(max = 5) List<@NotBlank @Size(max = 200) String> choices,
            Integer answerIndex,
            @Size(max = 2000) String modelAnswer,
            @Min(10) @Max(600) Integer timeLimitSec) {
    }

    public record GenerateQuizRequest(@NotNull QuizType type, @Size(max = 200) String hint) {
    }

    /** AI 초안과 생성 API가 발급한 승인 대상 ID. */
    public record QuizDraft(QuizType type, String question, List<String> choices, Integer answerIndex,
                            String modelAnswer, Long draftId) {
        public QuizDraft(QuizType type, String question, List<String> choices, Integer answerIndex, String modelAnswer) {
            this(type, question, choices, answerIndex, modelAnswer, null);
        }
    }

    public record AnswerRequest(Integer choiceIndex, @Size(max = 2000) String text) {
    }

    public record GradeRequest(@NotNull Boolean correct) {
    }

    /** 내 응답 결과 (목업 16). gradedBy == null 이면 채점 중. */
    public record MyAnswer(Integer choiceIndex, String text, Boolean correct, GradedBy gradedBy, String feedback) {
    }

    /** 학생이 보는 질문 (정답 · 모범 답안 없음, 목업 15). */
    public record StudentQuiz(Long id, Long sessionId, QuizType type, String question, List<String> choices,
                              Instant closesAt, boolean open, MyAnswer myAnswer) {
    }

    /** 선생님이 보는 질문 + 실시간 정답률 (목업 23). accuracy 분모 = 채점된 응답 수. */
    public record QuizSummary(Long id, int no, QuizType type, String question, List<String> choices,
                              Integer answerIndex, String modelAnswer, Instant closesAt, boolean open,
                              long answered, long correct, long pending, long studentCount) {
    }

    /**
     * PT-142: 채점 이력 한 줄 (선생님용, 오래된 것부터). actorId · actorName 은 선생님 재채점일 때만. migrated = true 는
     * 기능 도입 전 답안에서 옮긴 판정으로, 시각(gradedAt = null) · 채점자 · 순서를 알 수 없다.
     */
    public record GradingRow(Boolean correct, GradedBy gradedBy, String feedback, Long actorId, String actorName,
                             Instant gradedAt, boolean migrated) {
    }

    /** 목업 24: 응답 하나 (선생님용). */
    public record AnswerRow(Long answerId, Long userId, String name, Integer choiceIndex, String text,
                            Boolean correct, GradedBy gradedBy, String feedback,
                            Boolean aiOriginalCorrect, String aiOriginalFeedback, Boolean teacherCorrect) {
    }
}
