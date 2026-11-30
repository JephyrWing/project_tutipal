package com.my.tutipal_back.learning.quiz.service;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.learning.quiz.entity.QuizType;
import com.my.tutipal_back.learning.quiz.repository.QuizRepository;
import com.my.tutipal_back.sessions.entity.SessionStatus;
import com.my.tutipal_back.sessions.entity.StudySession;
import com.my.tutipal_back.sessions.repository.StudySessionRepository;
import com.my.tutipal_back.sessions.service.StudySessionService;

@Service
public class QuizReuseService {

    public record Template(long id, QuizType type, String question, List<String> choices,
                           Integer answerIndex, String modelAnswer) {
    }

    private final QuizRepository quizzes;
    private final StudySessionRepository rooms;
    private final StudySessionService sessions;

    public QuizReuseService(QuizRepository quizzes, StudySessionRepository rooms, StudySessionService sessions) {
        this.quizzes = quizzes;
        this.rooms = rooms;
        this.sessions = sessions;
    }

    @Transactional(readOnly = true)
    public List<Template> templates(long teacherId, long sessionId, long sourceSessionId) {
        StudySession target = ownedSession(teacherId, sessionId);
        StudySession source = ownedSession(teacherId, sourceSessionId);
        if (target.isEnded()) {
            throw new ApiException(HttpStatus.GONE, "이미 닫힌 방이에요");
        }
        if (target.getStatus() != SessionStatus.OPEN) {
            throw new ApiException(HttpStatus.CONFLICT, "진행 중인 수업에만 문제를 복사할 수 있어요");
        }
        if (source.getStatus() != SessionStatus.ENDED) {
            throw new ApiException(HttpStatus.CONFLICT, "종료된 수업의 문제만 복사할 수 있어요");
        }
        // Quiz rows are created on publication. Approval records and results are separate.
        return quizzes.findBySessionIdOrderByIdAsc(sourceSessionId).stream()
                .map(q -> new Template(q.getId(), q.getType(), q.getQuestion(), q.getChoices(),
                        q.getAnswerIndex(), q.getModelAnswer()))
                .toList();
    }

    private StudySession ownedSession(long teacherId, long sessionId) {
        StudySession session = rooms.findById(sessionId)
                .filter(room -> Long.valueOf(teacherId).equals(room.getOwnerId()))
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "방을 찾을 수 없어요"));
        sessions.requireTeacherOf(teacherId, sessionId);
        return session;
    }
}
