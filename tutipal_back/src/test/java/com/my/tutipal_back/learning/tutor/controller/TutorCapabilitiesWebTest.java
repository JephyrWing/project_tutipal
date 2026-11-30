package com.my.tutipal_back.learning.tutor.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import com.my.tutipal_back.ai.client.*;
import com.my.tutipal_back.ai.quota.*;
import com.my.tutipal_back.common.exception.*;
import com.my.tutipal_back.learning.quiz.service.QuizVariantAccess;
import com.my.tutipal_back.learning.tutor.service.*;
import com.my.tutipal_back.rag.service.RagSearchService;
import com.my.tutipal_back.sessions.entity.SessionRole;
import com.my.tutipal_back.sessions.service.StudySessionService;

/** MVC 계약 검사. 실제 보안 필터는 기존 SecurityConfigWebTest로 별도 검사한다. */
class TutorCapabilitiesWebTest {
    private final AiClient ai = mock(AiClient.class);
    private final StudySessionService sessions = mock(StudySessionService.class);
    private final QuizVariantAccess variants = mock(QuizVariantAccess.class);
    private final AiSlots slots = mock(AiSlots.class);
    private final RagSearchService rag = mock(RagSearchService.class);
    private final AiQuota quota = AiQuotaFixtures.quota(1, Duration.ofHours(1),
            new MutableClock(Instant.parse("2026-11-29T00:00:00Z")));
    private MockMvc mvc(boolean on) {
        var service = new TutorService(ai, sessions, rag, slots, quota, variants,
                new AgentContextAssembler(new NoStoredConversationMemory()), on);
        return MockMvcBuilders.standaloneSetup(new TutorController(service))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }
    @BeforeEach
    void login() {
        var me = new DefaultOAuth2User(List.of(new SimpleGrantedAuthority("ROLE_USER")), Map.of("id", "2"), "id");
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(me, null, me.getAuthorities()));
        when(sessions.requireActiveRole(2L, 10L)).thenReturn(SessionRole.STUDENT);
    }
    @AfterEach
    void clear() { SecurityContextHolder.clearContext(); }
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void flagsAreUncachedAndUseNoAiOrQuota(boolean on) throws Exception {
        MockMvc mvc = mvc(on);
        for (int i = 0; i < 2; i++) {
            mvc.perform(get("/api/tutor/capabilities"))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.agent").value(on)).andExpect(jsonPath("$.variant").value(on));
        }
        assertThat(AiQuotaFixtures.hasRoom(quota, 2L, AiFeature.CHAT)).isTrue();
        verifyNoInteractions(ai, variants, rag, slots, sessions);
    }
    @Test
    void rejectsMissingPrincipal() throws Exception {
        SecurityContextHolder.clearContext();
        mvc(false).perform(get("/api/tutor/capabilities"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").doesNotExist());
        verifyNoInteractions(ai, variants, slots);
    }
    @Test
    void offCodeIsJsonBeforeSseAndDoesNotMaskAuthorization() throws Exception {
        MockMvc mvc = mvc(false);
        String body = """
                {"topic":"수학","sessionId":10,"variantQuizId":77,"messages":[{"role":"user","content":"변형해 줘"}]}
                """;
        mvc.perform(post("/api/tutor/chat").accept(MediaType.TEXT_EVENT_STREAM)
                .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isServiceUnavailable()).andExpect(request().asyncNotStarted())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(503)).andExpect(jsonPath("$.message").isNotEmpty())
                .andExpect(jsonPath("$.code").value("VARIANT_DISABLED"))
                .andExpect(header().doesNotExist("Retry-After"));
        when(sessions.requireActiveRole(2L, 10L)).thenThrow(new ApiException(HttpStatus.GONE, "종료"));
        mvc.perform(post("/api/tutor/chat").accept(MediaType.TEXT_EVENT_STREAM)
                .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isGone()).andExpect(request().asyncNotStarted())
                .andExpect(jsonPath("$.code").doesNotExist());
        assertThat(AiQuotaFixtures.hasRoom(quota, 2L, AiFeature.CHAT)).isTrue();
        verifyNoInteractions(ai, variants, slots, rag);
    }
}
