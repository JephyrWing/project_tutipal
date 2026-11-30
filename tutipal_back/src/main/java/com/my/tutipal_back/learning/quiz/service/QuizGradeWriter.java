package com.my.tutipal_back.learning.quiz.service;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.my.tutipal_back.learning.quiz.entity.GradedBy;
import com.my.tutipal_back.learning.quiz.entity.QuizAnswer;
import com.my.tutipal_back.learning.quiz.entity.QuizAnswerGrading;
import com.my.tutipal_back.learning.quiz.repository.QuizAnswerGradingRepository;
import com.my.tutipal_back.learning.quiz.repository.QuizAnswerRepository;

/** Writes verdicts on answers and, PT-142, appends every verdict to the grading history. */
@Service
public class QuizGradeWriter {
    private final QuizAnswerRepository answers;
    private final QuizAnswerGradingRepository history;
    private final Clock clock;

    @Autowired
    public QuizGradeWriter(QuizAnswerRepository answers, QuizAnswerGradingRepository history) {
        this(answers, history, Clock.systemUTC());
    }

    QuizGradeWriter(QuizAnswerRepository answers, QuizAnswerGradingRepository history, Clock clock) {
        this.answers = answers;
        this.history = history;
        this.clock = clock;
    }

    /** AI 응답을 기다리는 동안 DB 잠금을 잡지 않고, 반영할 때 교사 재판정과 같은 답안 행을 잠근다. */
    @Transactional
    public boolean saveAiResult(long answerId, QuizAi.Grade grade) {
        return answers.findForGrading(answerId).map(answer -> {
            if (grade == null) {
                return answer.gradingFailed(QuizService.AI_FAILED);   // a failure notice is not a verdict
            }
            boolean recorded = answer.recordAiGrade(grade.correct(), grade.feedback());
            if (recorded) {
                // the AI verdict itself, even when a teacher verdict stays final
                append(answer.getId(), grade.correct(), GradedBy.AI, answer.getAiOriginalFeedback(), null);
            }
            return recorded;
        }).orElse(false);
    }

    /** Choice answers are graded on submit (caller's transaction, after the answer row is saved). */
    public void recordAutoGrade(QuizAnswer answer) {
        append(answer.getId(), answer.getCorrect(), GradedBy.AUTO, answer.getFeedback(), null);
    }

    /** After QuizAnswer.regradeByTeacher, in the caller's transaction that holds the answer row lock. */
    public void recordTeacherGrade(QuizAnswer answer, long teacherId) {
        append(answer.getId(), answer.getCorrect(), GradedBy.TEACHER, answer.getFeedback(), teacherId);
    }

    @Transactional(readOnly = true)
    public List<QuizAnswerGrading> history(long answerId) {
        return history.findByAnswerIdOrderByIdAsc(answerId);
    }

    private void append(Long answerId, Boolean correct, GradedBy by, String feedback, Long actorId) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        history.save(new QuizAnswerGrading(answerId, correct, by, feedback, actorId, now));
    }
}
