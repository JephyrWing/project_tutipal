package com.my.tutipal_back.learning.quiz.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.my.tutipal_back.learning.quiz.dto.QuizDtos.AnswerRequest;
import com.my.tutipal_back.learning.quiz.dto.QuizDtos.AnswerRow;
import com.my.tutipal_back.learning.quiz.dto.QuizDtos.CreateQuizRequest;
import com.my.tutipal_back.learning.quiz.dto.QuizDtos.GenerateQuizRequest;
import com.my.tutipal_back.learning.quiz.dto.QuizDtos.GradingRow;
import com.my.tutipal_back.learning.quiz.dto.QuizDtos.MyAnswer;
import com.my.tutipal_back.learning.quiz.dto.QuizDtos.QuizDraft;
import com.my.tutipal_back.learning.quiz.dto.QuizDtos.QuizSummary;
import com.my.tutipal_back.learning.quiz.dto.QuizDtos.StudentQuiz;
import com.my.tutipal_back.learning.quiz.entity.GradedBy;
import com.my.tutipal_back.learning.quiz.entity.Quiz;
import com.my.tutipal_back.learning.quiz.entity.QuizAnswer;
import com.my.tutipal_back.learning.quiz.entity.QuizAnswerGrading;
import com.my.tutipal_back.learning.quiz.entity.QuizDraftApproval;
import com.my.tutipal_back.learning.quiz.entity.QuizType;
import com.my.tutipal_back.learning.quiz.repository.QuizAnswerRepository;
import com.my.tutipal_back.learning.quiz.repository.QuizRepository;
import com.my.tutipal_back.ai.quota.AiFeature;
import com.my.tutipal_back.ai.quota.AiQuota;
import com.my.tutipal_back.sessions.dto.ChatSettings;
import com.my.tutipal_back.sessions.entity.SessionRole;
import com.my.tutipal_back.sessions.service.StudySessionService;
import com.my.tutipal_back.users.service.UserService;
import com.my.tutipal_back.common.support.AfterCommit;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.common.realtime.SessionEvents;

/**
 * 이해도 확인 질문. 권한: 만들기 · 닫기 · 결과 보기 · 채점 수정은 그 세션 선생님, 응답은 그 세션 학생만.
 * 객관식은 응답 즉시 채점, 주관식은 커밋 뒤 가상 스레드에서 AI 채점 → 학생에게 결과 알림.
 */
@Service
@Transactional(readOnly = true)
public class QuizService {

    private static final Logger log = LoggerFactory.getLogger(QuizService.class);
    /** 마감 직전에 누른 제출이 네트워크 지연으로 늦게 와도 받아 준다. */
    private static final Duration GRACE = Duration.ofSeconds(3);
    private static final int DEFAULT_TIME_LIMIT = 60;
    static final String AI_FAILED = "AI 채점을 하지 못했어요. 선생님이 확인해 줄 거예요";

    private final QuizRepository quizzes;
    private final QuizAnswerRepository answers;
    private final StudySessionService sessions;
    private final UserService users;
    private final QuizAi quizAi;
    private final SessionEvents events;
    private final AiQuota quota;
    private final QuizDrafts drafts;
    private final QuizGradeWriter gradeWriter;
    private final Clock clock;

    @Autowired
    public QuizService(QuizRepository quizzes, QuizAnswerRepository answers, StudySessionService sessions,
                       UserService users, QuizAi quizAi, SessionEvents events, AiQuota quota,
                       QuizDrafts drafts, QuizGradeWriter gradeWriter) {
        this(quizzes, answers, sessions, users, quizAi, events, quota, drafts, gradeWriter, Clock.systemUTC());
    }

    QuizService(QuizRepository quizzes, QuizAnswerRepository answers, StudySessionService sessions,
                UserService users, QuizAi quizAi, SessionEvents events, AiQuota quota,
                QuizDrafts drafts, QuizGradeWriter gradeWriter, Clock clock) {
        this.quizzes = quizzes;
        this.answers = answers;
        this.sessions = sessions;
        this.users = users;
        this.quizAi = quizAi;
        this.events = events;
        this.quota = quota;
        this.drafts = drafts;
        this.gradeWriter = gradeWriter;
        this.clock = clock;
    }

    /** 목업 22: 질문을 만들어 바로 학생 전체에게 보낸다. */
    @Transactional
    public QuizSummary create(Long userId, Long sessionId, CreateQuizRequest req) {
        sessions.requireActiveTeacherForQuizWrite(userId, sessionId);
        return publish(sessionId, content(req), req.timeLimitSec());
    }

    @Transactional
    public void approveDraft(Long userId, Long sessionId, Long draftId, CreateQuizRequest request) {
        sessions.requireActiveTeacherForQuizWrite(userId, sessionId);
        QuizDraftApproval draft = drafts.requireOwned(userId, sessionId, draftId);
        if (draft.getSentQuizId() != null) {
            throw new ApiException(HttpStatus.CONFLICT, "이미 보낸 초안이에요");
        }
        draft.approve(content(request));
    }

    @Transactional
    public QuizSummary sendDraft(Long userId, Long sessionId, Long draftId, CreateQuizRequest request) {
        sessions.requireActiveTeacherForQuizWrite(userId, sessionId);
        QuizDraftApproval draft = drafts.requireOwned(userId, sessionId, draftId);
        QuizDraft approved = draft.approvedContent();
        if (approved == null || !approved.equals(content(request))) {
            throw new ApiException(HttpStatus.CONFLICT, "문제 내용과 정답을 다시 승인해 주세요");
        }
        if (draft.getSentQuizId() != null) {
            return summary(sessionId, draft.getSentQuizId());
        }
        QuizSummary published = publish(sessionId, approved, request.timeLimitSec());
        draft.markSent(published.id());
        return published;
    }

    private static QuizDraft content(CreateQuizRequest req) {
        List<String> choices = null;
        Integer answerIndex = null;
        String modelAnswer = null;
        if (req.type() == QuizType.CHOICE) {
            choices = req.choices() == null ? List.of() : req.choices().stream().map(String::strip).toList();
            if (choices.size() < 2) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "보기는 2개 이상 필요해요");
            }
            if (req.answerIndex() == null || req.answerIndex() < 0 || req.answerIndex() >= choices.size()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "정답 보기를 골라 주세요");
            }
            answerIndex = req.answerIndex();
        } else {
            if (req.modelAnswer() == null || req.modelAnswer().isBlank()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "AI 채점 기준이 되는 모범 답안이 필요해요");
            }
            modelAnswer = req.modelAnswer().strip();
        }
        return new QuizDraft(req.type(), req.question().strip(), choices, answerIndex, modelAnswer);
    }

    private QuizSummary publish(Long sessionId, QuizDraft content, Integer timeLimitSec) {
        // Both publication paths hold the session lock until commit. PostgreSQL stores closesAt to microseconds.
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        if (quizzes.existsBySessionIdAndClosesAtAfter(sessionId, now.minus(GRACE))) {
            // An active quiz temporarily locks publication. A 409 on draft send still means reapproval.
            throw new ApiException(HttpStatus.LOCKED, "이전 문항 마감 후 3초가 지나면 새 문항을 보낼 수 있어요");
        }
        int limit = timeLimitSec == null ? DEFAULT_TIME_LIMIT : timeLimitSec;
        Quiz quiz = quizzes.save(new Quiz(sessionId, content.type(), content.question(), content.choices(),
                content.answerIndex(), content.modelAnswer(), now.plusSeconds(limit)));
        events.toSession(sessionId, "quiz", quiz.getId());
        return summary(sessionId, quiz.getId());
    }

    private QuizSummary summary(Long sessionId, Long quizId) {
        return summaries(sessionId).stream().filter(s -> s.id().equals(quizId)).findFirst().orElseThrow();
    }

    /**
     * 목업 22 "AI로 문제 만들기": AI 응답을 받은 뒤 승인 대상 식별자를 등록한다.
     * 선생님 확인 → 설정 조회 → QUIZ_GENERATE 한도 예약 순서라 권한 · 세션 오류는 한도를 쓰지 않는다 (PT-97).
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public QuizDraft generate(Long userId, Long sessionId, GenerateQuizRequest req) {
        sessions.requireTeacherOf(userId, sessionId);
        ChatSettings settings = sessions.chatSettings(userId, sessionId);
        QuizDraft generated = quota.run(userId, AiFeature.QUIZ_GENERATE,
                () -> quizAi.generate(settings, req.type(), req.hint()));
        return drafts.register(userId, sessionId, generated);
    }

    /** 목업 23: 질문별 정답률 (선생님). */
    public List<QuizSummary> list(Long userId, Long sessionId) {
        sessions.requireTeacherOf(userId, sessionId);
        return summaries(sessionId);
    }

    /** 학생이 세션 화면을 열 때: 아직 열려 있는 질문 (보통 0~1개). */
    public List<StudentQuiz> openForStudent(Long userId, Long sessionId) {
        sessions.requireActiveRole(userId, sessionId);
        return quizzes.findBySessionIdAndClosesAtAfterOrderByIdAsc(sessionId, clock.instant()).stream()
                .map(q -> studentView(q, userId))
                .toList();
    }

    public StudentQuiz getForStudent(Long userId, Long quizId) {
        Quiz quiz = findQuiz(quizId);
        sessions.requireActiveRole(userId, quiz.getSessionId());
        return studentView(quiz, userId);
    }

    /** 목업 15 → 16: 학생 응답. 한 질문에 한 번만. */
    @Transactional
    public MyAnswer answer(Long userId, Long quizId, AnswerRequest req) {
        Quiz quiz = findQuiz(quizId);
        if (sessions.requireActiveRole(userId, quiz.getSessionId()) != SessionRole.STUDENT) {
            throw new ApiException(HttpStatus.FORBIDDEN, "학생만 응답할 수 있어요");
        }
        if (!quiz.isOpen(clock.instant().minus(GRACE))) {
            throw new ApiException(HttpStatus.GONE, "응답 시간이 끝났어요");
        }
        if (answers.findByQuizIdAndUserId(quizId, userId).isPresent()) {
            throw new ApiException(HttpStatus.CONFLICT, "이미 응답했어요");
        }
        QuizAnswer answer;
        if (quiz.getType() == QuizType.CHOICE) {
            Integer idx = req.choiceIndex();
            if (idx == null || idx < 0 || idx >= quiz.getChoices().size()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "보기를 골라 주세요");
            }
            answer = new QuizAnswer(quizId, userId, idx, null);
            answer.grade(idx.equals(quiz.getAnswerIndex()), GradedBy.AUTO, null);
            answers.save(answer);
            gradeWriter.recordAutoGrade(answer);
        } else {
            if (req.text() == null || req.text().isBlank()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "답을 입력해 주세요");
            }
            answer = answers.save(new QuizAnswer(quizId, userId, null, req.text().strip()));
            Long answerId = answer.getId();
            AfterCommit.run(() -> Thread.ofVirtual().name("quiz-grade").start(() -> gradeWithAi(answerId)));
        }
        events.toTeacher(quiz.getSessionId(), "quizStats", quizId);
        return mine(answer);
    }

    /** 일찍 닫기 (선생님). */
    @Transactional
    public QuizSummary close(Long userId, Long quizId) {
        // Load the quiz after the lock so a retry cannot overwrite an earlier close time.
        Long sessionId = quizzes.findSessionIdByQuizId(quizId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "질문을 찾을 수 없어요"));
        sessions.requireActiveTeacherForQuizWrite(userId, sessionId);
        Quiz quiz = findQuiz(quizId);
        quiz.close(clock.instant().truncatedTo(ChronoUnit.MICROS));
        events.toSession(sessionId, "quizClosed", quizId);
        return summary(sessionId, quizId);
    }

    /** 목업 24: 응답 목록 (선생님). */
    public List<AnswerRow> answers(Long userId, Long quizId) {
        Quiz quiz = findQuiz(quizId);
        sessions.requireTeacherOf(userId, quiz.getSessionId());
        List<QuizAnswer> list = answers.findByQuizIdOrderByIdAsc(quizId);
        Map<Long, String> names = users.namesOf(list.stream().map(QuizAnswer::getUserId).toList());
        return list.stream()
                .map(a -> new AnswerRow(a.getId(), a.getUserId(), names.getOrDefault(a.getUserId(), "(알 수 없음)"),
                        a.getChoiceIndex(), a.getText(), a.getCorrect(), a.getGradedBy(), a.getFeedback(),
                        a.getAiOriginalCorrect(), a.getAiOriginalFeedback(), a.getTeacherCorrect()))
                .toList();
    }

    /** 목업 24 "맞음/틀림으로 변경": 선생님 판정이 최종. */
    @Transactional
    public AnswerRow regrade(Long userId, Long answerId, boolean correct) {
        Long quizId = answers.findQuizIdByAnswerId(answerId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "응답을 찾을 수 없어요"));
        Quiz quiz = findQuiz(quizId);
        sessions.requireActiveTeacherForQuizWrite(userId, quiz.getSessionId());
        QuizAnswer answer = answers.findForGrading(answerId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "응답을 찾을 수 없어요"));
        answer.regradeByTeacher(correct);
        gradeWriter.recordTeacherGrade(answer, userId);
        events.toUser(answer.getUserId(), "quizResult", quiz.getId());
        events.toTeacher(quiz.getSessionId(), "quizStats", quiz.getId());
        return answers(userId, quiz.getId()).stream().filter(r -> r.answerId().equals(answerId)).findFirst().orElseThrow();
    }

    /**
     * PT-142: 채점 이력 (선생님만, 답안 목록과 같은 권한). 학생은 최종 판정(MyAnswer)만 본다.
     * 다른 수업 답안 · 없는 답안은 404 로 구분하지 않는다.
     */
    @Transactional(readOnly = true)
    public List<GradingRow> gradings(Long userId, Long answerId) {
        Long quizId = answers.findQuizIdByAnswerId(answerId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "응답을 찾을 수 없어요"));
        sessions.requireTeacherOf(userId, findQuiz(quizId).getSessionId());
        List<QuizAnswerGrading> rows = gradeWriter.history(answerId);
        Map<Long, String> names = users.namesOf(rows.stream().map(QuizAnswerGrading::getActorId)
                .filter(Objects::nonNull).distinct().toList());
        return rows.stream()
                .map(g -> new GradingRow(g.getCorrect(), g.getGradedBy(), g.getFeedback(), g.getActorId(),
                        g.getActorId() == null ? null : names.getOrDefault(g.getActorId(), "(알 수 없음)"),
                        g.getCreatedAt(), g.isMigrated()))
                .toList();
    }

    /** 커밋 뒤 가상 스레드에서 호출하며 결과가 도착한 뒤에만 DB를 잠근다. */
    void gradeWithAi(Long answerId) {
        QuizAnswer answer = answers.findById(answerId).orElse(null);
        if (answer == null || answer.getAiOriginalCorrect() != null) {
            return;
        }
        Quiz quiz = findQuiz(answer.getQuizId());
        QuizAi.Grade grade = null;
        try {
            grade = quizAi.grade(quiz.getQuestion(), quiz.getModelAnswer(), answer.getText());
        } catch (RuntimeException e) {
            log.warn("quiz AI grading failed: answer={} {}", answerId, e.getClass().getSimpleName());
        }
        if (!gradeWriter.saveAiResult(answerId, grade)) {
            return;
        }
        events.toUser(answer.getUserId(), "quizResult", quiz.getId());
        events.toTeacher(quiz.getSessionId(), "quizStats", quiz.getId());
    }

    private List<QuizSummary> summaries(Long sessionId) {
        List<Quiz> list = quizzes.findBySessionIdOrderByIdAsc(sessionId);
        Map<Long, List<QuizAnswer>> byQuiz = answers.findByQuizIdIn(list.stream().map(Quiz::getId).toList())
                .stream().collect(Collectors.groupingBy(QuizAnswer::getQuizId));
        long students = sessions.studentCount(sessionId);
        Instant now = clock.instant();
        List<QuizSummary> out = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            Quiz q = list.get(i);
            List<QuizAnswer> as = byQuiz.getOrDefault(q.getId(), List.of());
            out.add(new QuizSummary(q.getId(), i + 1, q.getType(), q.getQuestion(), q.getChoices(),
                    q.getAnswerIndex(), q.getModelAnswer(), q.getClosesAt(), q.isOpen(now),
                    as.size(),
                    as.stream().filter(a -> Boolean.TRUE.equals(a.getCorrect())).count(),
                    as.stream().filter(QuizAnswer::isPending).count(),
                    students));
        }
        return out;
    }

    private StudentQuiz studentView(Quiz q, Long userId) {
        MyAnswer my = answers.findByQuizIdAndUserId(q.getId(), userId).map(QuizService::mine).orElse(null);
        return new StudentQuiz(q.getId(), q.getSessionId(), q.getType(), q.getQuestion(), q.getChoices(),
                q.getClosesAt(), q.isOpen(clock.instant()), my);
    }

    private static MyAnswer mine(QuizAnswer a) {
        return new MyAnswer(a.getChoiceIndex(), a.getText(), a.getCorrect(), a.getGradedBy(), a.getFeedback());
    }

    private Quiz findQuiz(Long quizId) {
        return quizzes.findById(quizId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "질문을 찾을 수 없어요"));
    }
}
