package com.my.tutipal_back.learning.quiz.entity;

import java.util.List;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import com.my.tutipal_back.learning.quiz.dto.QuizDtos.QuizDraft;

@Entity
@Table(name = "quiz_draft_approvals")
public class QuizDraftApproval {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long sessionId;

    @Column(nullable = false)
    private Long teacherId;

    @Enumerated(EnumType.STRING)
    @Column(length = 20)
    private QuizType approvedType;

    @Column(length = 1000)
    private String approvedQuestion;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(columnDefinition = "text[]")
    private List<String> approvedChoices;

    private Integer approvedAnswerIndex;

    @Column(length = 2000)
    private String approvedModelAnswer;

    private Long sentQuizId;

    /** PT-138 사전 초안이면 생성 실행 id (선생님이 직접 만든 AI 초안은 null: 내용은 화면에만 돌려준다). */
    private Long predraftRunId;

    @Enumerated(EnumType.STRING)
    @Column(length = 20)
    private QuizType draftType;

    @Column(length = 1000)
    private String draftQuestion;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(columnDefinition = "text[]")
    private List<String> draftChoices;

    private Integer draftAnswerIndex;

    @Column(length = 2000)
    private String draftModelAnswer;

    protected QuizDraftApproval() {
    }

    /** PT-138: 수업 전에 서버가 만든 초안. 승인 · 보내기는 직접 만든 초안과 같은 규칙을 따른다. */
    public static QuizDraftApproval predraft(long sessionId, long teacherId, long runId, QuizDraft generated) {
        QuizDraftApproval draft = new QuizDraftApproval(sessionId, teacherId);
        draft.predraftRunId = runId;
        draft.draftType = generated.type();
        draft.draftQuestion = generated.question();
        draft.draftChoices = generated.choices();
        draft.draftAnswerIndex = generated.answerIndex();
        draft.draftModelAnswer = generated.modelAnswer();
        return draft;
    }

    public QuizDraftApproval(long sessionId, long teacherId) {
        this.sessionId = sessionId;
        this.teacherId = teacherId;
    }

    public void approve(QuizDraft content) {
        approvedType = content.type();
        approvedQuestion = content.question();
        approvedChoices = content.choices();
        approvedAnswerIndex = content.answerIndex();
        approvedModelAnswer = content.modelAnswer();
    }

    public QuizDraft approvedContent() {
        return approvedType == null ? null : new QuizDraft(approvedType, approvedQuestion, approvedChoices,
                approvedAnswerIndex, approvedModelAnswer);
    }

    /** 사전 초안의 AI 생성 내용 (draftId 포함). 직접 만든 AI 초안이면 null. */
    public QuizDraft generatedContent() {
        return draftType == null ? null : new QuizDraft(draftType, draftQuestion, draftChoices, draftAnswerIndex,
                draftModelAnswer, id);
    }

    public void markSent(long quizId) { this.sentQuizId = quizId; }
    public Long getId() { return id; }
    public Long getSentQuizId() { return sentQuizId; }
    public Long getPredraftRunId() { return predraftRunId; }
}
