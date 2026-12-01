package com.my.tutipal_back.learning.quiz.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.learning.quiz.repository.QuizRepository;
import com.my.tutipal_back.sessions.entity.StudySession;
import com.my.tutipal_back.sessions.repository.StudySessionRepository;
import com.my.tutipal_back.sessions.service.StudySessionService;

class QuizReuseServiceTest {

    private static final long TEACHER = 1L;
    private static final long TARGET = 10L;
    private static final long SOURCE = 11L;
    private static final Instant START = Instant.parse("2026-11-30T04:00:00Z");

    private final QuizRepository quizzes = mock(QuizRepository.class);
    private final StudySessionRepository rooms = mock(StudySessionRepository.class);
    private final QuizReuseService reuse = new QuizReuseService(quizzes, rooms, mock(StudySessionService.class));

    @Test
    void scheduledTargetCannotLoadPublishedQuizTemplates() {
        StudySession source = new StudySession("원본", "수학", "SRC000", TEACHER, 14);
        source.end(START);
        StudySession target = scheduled();
        when(rooms.findById(TARGET)).thenReturn(Optional.of(target));
        when(rooms.findById(SOURCE)).thenReturn(Optional.of(source));

        assertThatThrownBy(() -> reuse.templates(TEACHER, TARGET, SOURCE))
                .isInstanceOfSatisfying(ApiException.class, err -> assertThat(err.getStatus()).isEqualTo(HttpStatus.CONFLICT));
        verifyNoInteractions(quizzes);
    }

    @Test
    void cancelledOccurrenceIsNotAnEndedSource() {
        StudySession source = scheduled();
        source.cancel(START);
        StudySession target = new StudySession("대상", "수학", "DST000", TEACHER, 14);
        when(rooms.findById(TARGET)).thenReturn(Optional.of(target));
        when(rooms.findById(SOURCE)).thenReturn(Optional.of(source));

        assertThatThrownBy(() -> reuse.templates(TEACHER, TARGET, SOURCE))
                .isInstanceOfSatisfying(ApiException.class, err -> assertThat(err.getStatus()).isEqualTo(HttpStatus.CONFLICT));
        verifyNoInteractions(quizzes);
    }

    private static StudySession scheduled() {
        return StudySession.scheduled("회차", "수학", "ORG000", TEACHER, 14, 51L, 52L,
                START, START.plusSeconds(3600));
    }
}
