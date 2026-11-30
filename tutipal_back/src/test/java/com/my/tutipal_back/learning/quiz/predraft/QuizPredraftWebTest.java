package com.my.tutipal_back.learning.quiz.predraft;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.my.tutipal_back.ai.quota.AiQuotaFixtures;
import com.my.tutipal_back.ai.quota.MutableClock;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.common.exception.GlobalExceptionHandler;
import com.my.tutipal_back.common.realtime.SessionEvents;
import com.my.tutipal_back.learning.quiz.dto.QuizDtos.QuizDraft;
import com.my.tutipal_back.learning.quiz.entity.QuizDraftApproval;
import com.my.tutipal_back.learning.quiz.entity.QuizType;
import com.my.tutipal_back.learning.quiz.predraft.QuizPredraftStore.SessionRow;
import com.my.tutipal_back.learning.quiz.repository.QuizDraftApprovalRepository;
import com.my.tutipal_back.learning.quiz.service.QuizAi;
import com.my.tutipal_back.sessions.entity.SessionStatus;
import com.my.tutipal_back.sessions.service.StudySessionService;

/** PT-138: GET/PUT /api/sessions/{id}/quizzes/predraft — teacher only, drafts never reach students. */
class QuizPredraftWebTest {

    private static final Instant NOW = Instant.parse("2026-11-30T00:00:00Z");

    private final StudySessionService sessions = mock(StudySessionService.class);
    private final QuizPredraftStore store = mock(QuizPredraftStore.class);
    private final QuizDraftApprovalRepository drafts = mock(QuizDraftApprovalRepository.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        var principal = new DefaultOAuth2User(List.of(new SimpleGrantedAuthority("ROLE_USER")), Map.of("id", "3"), "id");
        var login = UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities());
        SecurityContextHolder.getContext().setAuthentication(login);
        var clock = new MutableClock(NOW);
        var service = new QuizPredraftService(store, drafts, sessions, mock(QuizAi.class),
                AiQuotaFixtures.quota(20, Duration.ofHours(1), clock), mock(SessionEvents.class),
                QuizPredraftProperties.defaults(), new TransactionTemplate(mock(PlatformTransactionManager.class)),
                clock, Runnable::run);
        mvc = MockMvcBuilders.standaloneSetup(new QuizPredraftController(service))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @AfterEach
    void clearLogin() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void studentGets403AndNoDrafts() throws Exception {
        doThrow(new ApiException(HttpStatus.FORBIDDEN, "이 방의 선생님만 할 수 있어요"))
                .when(sessions).requireTeacherOf(3L, 10L);

        mvc.perform(get("/api/sessions/10/quizzes/predraft"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.drafts").doesNotExist());
        mvc.perform(put("/api/sessions/10/quizzes/predraft").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true}"))
                .andExpect(status().isForbidden());

        verify(drafts, never()).unsentPredrafts(anyLong(), anyLong());
        verify(store, never()).setEnabled(anyLong(), anyBoolean(), anyLong(), any());
    }

    @Test
    void teacherSeesStatusAndDrafts() throws Exception {
        when(store.session(10L)).thenReturn(Optional.of(
                new SessionRow(10L, 5L, 3L, NOW.plus(Duration.ofHours(2)), SessionStatus.SCHEDULED, false)));
        when(drafts.unsentPredrafts(10L, 3L)).thenReturn(List.of(QuizDraftApproval.predraft(10L, 3L, 7L,
                new QuizDraft(QuizType.CHOICE, "for 문은?", List.of("a", "b"), 0, null))));

        mvc.perform(get("/api/sessions/10/quizzes/predraft"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.state").value("OFF"))
                .andExpect(jsonPath("$.drafts[0].question").value("for 문은?"));
    }

    @Test
    void toggleNeedsEnabled() throws Exception {
        mvc.perform(put("/api/sessions/10/quizzes/predraft").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
    }
}
