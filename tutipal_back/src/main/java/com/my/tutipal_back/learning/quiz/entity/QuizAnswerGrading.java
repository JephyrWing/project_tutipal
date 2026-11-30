package com.my.tutipal_back.learning.quiz.entity;

import java.time.Instant;
import java.util.Objects;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * PT-142: one grading event of an answer (append only). actorId is the teacher for TEACHER, null otherwise. Rows
 * migrated by V36 have migrated = true and no time (the real time and order are unknown); the app never creates them.
 */
@Entity
@Table(name = "quiz_answer_gradings")
public class QuizAnswerGrading {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long answerId;

    @Column(nullable = false)
    private Boolean correct;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private GradedBy gradedBy;

    @Column(length = 500)
    private String feedback;

    private Long actorId;

    @Column(nullable = false)
    private Boolean migrated;

    private Instant createdAt;

    protected QuizAnswerGrading() {
    }

    public QuizAnswerGrading(Long answerId, boolean correct, GradedBy gradedBy, String feedback, Long actorId,
                             Instant createdAt) {
        if ((gradedBy == GradedBy.TEACHER) != (actorId != null)) {
            throw new IllegalArgumentException("actorId is required for TEACHER and only for TEACHER");
        }
        this.answerId = answerId;
        this.correct = correct;
        this.gradedBy = gradedBy;
        this.feedback = feedback;
        this.actorId = actorId;
        this.migrated = false;
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt");
    }

    public Long getId() { return id; }
    public Long getAnswerId() { return answerId; }
    public Boolean getCorrect() { return correct; }
    public GradedBy getGradedBy() { return gradedBy; }
    public String getFeedback() { return feedback; }
    public Long getActorId() { return actorId; }
    public boolean isMigrated() { return Boolean.TRUE.equals(migrated); }
    /** null for migrated rows. */
    public Instant getCreatedAt() { return createdAt; }
}
