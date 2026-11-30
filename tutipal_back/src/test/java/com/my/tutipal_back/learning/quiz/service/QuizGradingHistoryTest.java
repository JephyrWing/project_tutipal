package com.my.tutipal_back.learning.quiz.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import com.my.tutipal_back.ai.quota.AiQuota;
import com.my.tutipal_back.ai.quota.MutableClock;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.common.realtime.SessionEvents;
import com.my.tutipal_back.learning.quiz.dto.QuizDtos.GradingRow;
import com.my.tutipal_back.learning.quiz.entity.GradedBy;
import com.my.tutipal_back.learning.quiz.entity.Quiz;
import com.my.tutipal_back.learning.quiz.entity.QuizAnswer;
import com.my.tutipal_back.learning.quiz.entity.QuizAnswerGrading;
import com.my.tutipal_back.learning.quiz.repository.QuizAnswerGradingRepository;
import com.my.tutipal_back.learning.quiz.repository.QuizAnswerRepository;
import com.my.tutipal_back.learning.quiz.repository.QuizRepository;
import com.my.tutipal_back.sessions.service.StudySessionService;
import com.my.tutipal_back.users.service.UserService;

/** PT-142 (PM 2026-11-30): every verdict is appended to the grading history; only teachers can read it. */
class QuizGradingHistoryTest {

    private static final Instant NOW = Instant.parse("2026-11-30T05:00:00Z");
    private static final long ANSWER = 5L;
    private static final long QUIZ = 7L;
    private static final long SESSION = 10L;
    private static final long TEACHER = 2L;
    private static final long STUDENT = 3L;

    private final QuizAnswerRepository answers = mock(QuizAnswerRepository.class);
    private final QuizAnswerGradingRepository history = mock(QuizAnswerGradingRepository.class);
    private final QuizGradeWriter writer = new QuizGradeWriter(answers, history, new MutableClock(NOW));

    private static QuizAnswer textAnswer() {
        QuizAnswer answer = new QuizAnswer(QUIZ, STUDENT, null, "답안");
        ReflectionTestUtils.setField(answer, "id", ANSWER);
        return answer;
    }

    private QuizAnswerGrading saved() {
        ArgumentCaptor<QuizAnswerGrading> row = ArgumentCaptor.forClass(QuizAnswerGrading.class);
        verify(history).save(row.capture());
        return row.getValue();
    }

    // ------------------------------------------------------------------ writer

    @Test
    void anAiVerdictIsAppended() {
        when(answers.findForGrading(ANSWER)).thenReturn(Optional.of(textAnswer()));

        assertThat(writer.saveAiResult(ANSWER, new QuizAi.Grade(true, "좋아요"))).isTrue();

        QuizAnswerGrading row = saved();
        assertThat(row.getAnswerId()).isEqualTo(ANSWER);
        assertThat(row.getCorrect()).isTrue();
        assertThat(row.getGradedBy()).isEqualTo(GradedBy.AI);
        assertThat(row.getFeedback()).isEqualTo("좋아요");
        assertThat(row.getActorId()).isNull();
        assertThat(row.getCreatedAt()).isEqualTo(NOW);
        assertThat(row.isMigrated()).isFalse();
    }

    @Test
    void anAiVerdictAfterATeacherVerdictIsStillAppendedAsTheAiVerdict() {
        QuizAnswer answer = textAnswer();
        answer.regradeByTeacher(false);
        when(answers.findForGrading(ANSWER)).thenReturn(Optional.of(answer));

        writer.saveAiResult(ANSWER, new QuizAi.Grade(true, "좋아요"));

        QuizAnswerGrading row = saved();
        assertThat(row.getGradedBy()).isEqualTo(GradedBy.AI);
        assertThat(row.getCorrect()).as("the AI verdict, not the final teacher verdict").isTrue();
        assertThat(answer.getCorrect()).as("teacher verdict stays final").isFalse();
    }

    @Test
    void aFailureNoticeOrARepeatedAiResultIsNotAVerdict() {
        when(answers.findForGrading(ANSWER)).thenReturn(Optional.of(textAnswer()));
        writer.saveAiResult(ANSWER, null);
        verify(history, never()).save(any());

        QuizAnswer graded = textAnswer();
        graded.recordAiGrade(true, "좋아요");
        when(answers.findForGrading(ANSWER)).thenReturn(Optional.of(graded));
        assertThat(writer.saveAiResult(ANSWER, new QuizAi.Grade(false, "다시"))).isFalse();
        verify(history, never()).save(any());
    }

    @Test
    void aTeacherRegradeKeepsWhoGraded() {
        QuizAnswer answer = textAnswer();
        answer.recordAiGrade(true, "좋아요");
        answer.regradeByTeacher(false);

        writer.recordTeacherGrade(answer, TEACHER);

        QuizAnswerGrading row = saved();
        assertThat(row.getGradedBy()).isEqualTo(GradedBy.TEACHER);
        assertThat(row.getCorrect()).isFalse();
        assertThat(row.getActorId()).isEqualTo(TEACHER);
    }

    @Test
    void anAutoGradeIsAppendedWithoutActor() {
        QuizAnswer answer = new QuizAnswer(QUIZ, STUDENT, 1, null);
        ReflectionTestUtils.setField(answer, "id", ANSWER);
        answer.grade(true, GradedBy.AUTO, null);

        writer.recordAutoGrade(answer);

        assertThat(saved().getGradedBy()).isEqualTo(GradedBy.AUTO);
    }

    @Test
    void onlyATeacherRowCarriesAnActor() {
        assertThatThrownBy(() -> new QuizAnswerGrading(ANSWER, true, GradedBy.AI, null, TEACHER, NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new QuizAnswerGrading(ANSWER, true, GradedBy.TEACHER, null, null, NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------ teacher-only read

    private final QuizRepository quizzes = mock(QuizRepository.class);
    private final StudySessionService sessions = mock(StudySessionService.class);
    private final UserService users = mock(UserService.class);
    private final QuizGradeWriter readWriter = mock(QuizGradeWriter.class);
    private final QuizService service = new QuizService(quizzes, answers, sessions, users, mock(QuizAi.class),
            mock(SessionEvents.class), mock(AiQuota.class), mock(QuizDrafts.class), readWriter);

    private void quizInSession() {
        Quiz quiz = mock(Quiz.class);
        when(quiz.getSessionId()).thenReturn(SESSION);
        when(answers.findQuizIdByAnswerId(ANSWER)).thenReturn(Optional.of(QUIZ));
        when(quizzes.findById(QUIZ)).thenReturn(Optional.of(quiz));
    }

    @Test
    void aTeacherReadsTheHistoryOldestFirstWithTheTeacherName() {
        quizInSession();
        when(readWriter.history(ANSWER)).thenReturn(List.of(
                new QuizAnswerGrading(ANSWER, true, GradedBy.AI, "좋아요", null, NOW),
                new QuizAnswerGrading(ANSWER, false, GradedBy.TEACHER, null, TEACHER, NOW.plusSeconds(60))));
        when(users.namesOf(List.of(TEACHER))).thenReturn(Map.of(TEACHER, "김선생"));

        List<GradingRow> rows = service.gradings(TEACHER, ANSWER);

        verify(sessions).requireTeacherOf(TEACHER, SESSION);
        assertThat(rows).containsExactly(
                new GradingRow(true, GradedBy.AI, "좋아요", null, null, NOW, false),
                new GradingRow(false, GradedBy.TEACHER, null, TEACHER, "김선생", NOW.plusSeconds(60), false));
    }

    @Test
    void aMigratedRowIsMarkedAndHasNoTime() {
        // Codex: verdicts moved by V36 have no known time or order, so they must not look like real events
        quizInSession();
        QuizAnswerGrading migrated = new QuizAnswerGrading(ANSWER, true, GradedBy.AI, "좋아요", null, NOW);
        ReflectionTestUtils.setField(migrated, "migrated", true);
        ReflectionTestUtils.setField(migrated, "createdAt", null);
        when(readWriter.history(ANSWER)).thenReturn(List.of(migrated));

        assertThat(service.gradings(TEACHER, ANSWER))
                .containsExactly(new GradingRow(true, GradedBy.AI, "좋아요", null, null, null, true));
    }

    @Test
    void aStudentCannotReadTheHistory() {
        quizInSession();
        doThrow(new ApiException(HttpStatus.FORBIDDEN, "선생님만")).when(sessions).requireTeacherOf(STUDENT, SESSION);

        assertThatThrownBy(() -> service.gradings(STUDENT, ANSWER))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
        verify(readWriter, never()).history(ANSWER);
    }

    @Test
    void anUnknownAnswerIs404() {
        when(answers.findQuizIdByAnswerId(ANSWER)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.gradings(TEACHER, ANSWER))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
    }
}
