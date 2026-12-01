package com.my.tutipal_back.learning.screen.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.my.tutipal_back.ai.client.AiClient;
import com.my.tutipal_back.ai.client.AiSlots;
import com.my.tutipal_back.ai.quota.*;
import com.my.tutipal_back.common.exception.GlobalExceptionHandler;
import com.my.tutipal_back.learning.screen.service.ScreenService;
import com.my.tutipal_back.sessions.service.StudySessionService;

class ScreenParserPolicyWebTest {
    private static final String READY = "{\"status\":\"ready\",\"summary\":\"PRIVATE_MODEL_TEXT\",\"detail\":\"설명\",\"warnings\":[]}";
    private static final String PNG = Base64.getEncoder().encodeToString(new byte[]{(byte)137,80,78,71,13,10,26,10});
    private final AiClient ai = mock(AiClient.class);
    private final AiSlots slots = mock(AiSlots.class);
    private final AiQuota quota = AiQuotaFixtures.quota(1, Duration.ofHours(1), new MutableClock(Instant.parse("2026-12-01T00:00:00Z")));
    private MockMvc mvc;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setup() {
        var user = new DefaultOAuth2User(List.of(new SimpleGrantedAuthority("ROLE_USER")), Map.of("id", "2"), "id");
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(user, null, user.getAuthorities()));
        when(slots.run(any(Duration.class), any(Supplier.class))).thenAnswer(i -> ((Supplier<?>)i.getArgument(1)).get());
        mvc = MockMvcBuilders.standaloneSetup(new ScreenController(new ScreenService(ai, slots, quota, mock(StudySessionService.class))))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @AfterEach
    void clear() { SecurityContextHolder.clearContext(); }

    static Stream<String> invalidResults() {
        return Stream.of("{\"summary\":\"old\"," + READY.substring(1),
                READY.replace("\"status\":\"ready\"", "\"status\":\"needs_confirmation\",\"status\":\"ready\""),
                READY.replace("PRIVATE_MODEL_TEXT", "\u00a0"),
                READY.replace("설명", "\u0085"),
                READY.replace("\"summary\":", "\"\\u0073ummary\":\"old\",\"summary\":"));
    }

    @ParameterizedTest
    @MethodSource("invalidResults")
    void malformedResultIs502WithoutPartialBodyOrAnotherGeneration(String raw) throws Exception {
        when(ai.complete(anyString(), anyList(), eq(true))).thenReturn(raw);
        var result = mvc.perform(post("/api/screen").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"image\":\"" + PNG + "\"}"))
                .andExpect(status().isBadGateway()).andExpect(jsonPath("$.status").value(502))
                .andExpect(jsonPath("$.summary").doesNotExist()).andExpect(jsonPath("$.detail").doesNotExist()).andReturn();
        assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).doesNotContain("PRIVATE_MODEL_TEXT");
        assertThat(AiQuotaFixtures.hasRoom(quota, 2, AiFeature.SCREEN_AUTO)).isFalse();
        mvc.perform(post("/api/screen").contentType(MediaType.APPLICATION_JSON).content("{\"image\":\"" + PNG + "\"}"))
                .andExpect(status().isTooManyRequests());
        verify(ai, times(1)).complete(anyString(), anyList(), eq(true));
    }

    @Test
    void meaningfulNbspRemainsInSuccessfulResponse() throws Exception {
        when(ai.complete(anyString(), anyList(), eq(true))).thenReturn(READY.replace("PRIVATE_MODEL_TEXT", "앞\u00a0뒤"));
        mvc.perform(post("/api/screen").contentType(MediaType.APPLICATION_JSON).content("{\"image\":\"" + PNG + "\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.schemaVersion").value(1))
                .andExpect(jsonPath("$.summary").value("앞\u00a0뒤")).andExpect(jsonPath("$.text").value("앞\u00a0뒤"));
        verify(ai, times(1)).complete(anyString(), anyList(), eq(true));
    }
}
