package com.my.tutipal_back.learning.screen.controller;

import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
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
import com.my.tutipal_back.learning.screen.service.ScreenService;
import com.my.tutipal_back.sessions.dto.ChatSettings;
import com.my.tutipal_back.sessions.entity.SessionRole;
import com.my.tutipal_back.sessions.service.StudySessionService;

class ScreenDetailWebTest {
    private final AiClient ai=mock(AiClient.class);
    private final AiSlots slots=mock(AiSlots.class);
    private final StudySessionService sessions=mock(StudySessionService.class);
    private MockMvc mvc;
    private static final String PNG=Base64.getEncoder().encodeToString(new byte[]{(byte)137,80,78,71,13,10,26,10});
    @BeforeEach
    @SuppressWarnings("unchecked")
    void setup(){
        var me=new DefaultOAuth2User(List.of(new SimpleGrantedAuthority("ROLE_USER")),Map.of("id","2"),"id");
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(me,null,me.getAuthorities()));
        when(slots.run(any(Duration.class),any(Supplier.class))).thenAnswer(i->((Supplier<?>)i.getArgument(1)).get());
        when(slots.run(any(Supplier.class))).thenAnswer(i->((Supplier<?>)i.getArgument(0)).get());
        var quota=AiQuotaFixtures.quota(5,Duration.ofHours(1),new MutableClock(Instant.parse("2026-11-29T00:00:00Z")));
        mvc=MockMvcBuilders.standaloneSetup(new ScreenController(new ScreenService(ai,slots,quota,sessions)))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        when(sessions.requireActiveRole(2L,10L)).thenReturn(SessionRole.STUDENT);
        when(sessions.chatSettings(2L,10L)).thenReturn(new ChatSettings("수학",2,true,true));
    }
    @AfterEach void clear(){SecurityContextHolder.clearContext();}
    private String body(String extra){return "{\"image\":\""+PNG+"\""+extra+"}";}
    @Test
    void readyHasOneJsonEnvelopeAndLegacyText() throws Exception {
        when(sessions.chatSettings(2L,10L)).thenReturn(new ChatSettings("수학",2,false,true));
        when(ai.complete(anyString(),anyList(),eq(true))).thenReturn("{\"status\":\"ready\",\"summary\":\"요약\",\"detail\":\"상세\",\"warnings\":[]}");
        mvc.perform(post("/api/screen").contentType(MediaType.APPLICATION_JSON).content(body(",\"sessionId\":10")))
                .andExpect(status().isOk()).andExpect(request().asyncNotStarted())
                .andExpect(jsonPath("$.schemaVersion").value(1)).andExpect(jsonPath("$.status").value("ready"))
                .andExpect(jsonPath("$.summary").value("요약")).andExpect(jsonPath("$.detail").value("상세"))
                .andExpect(jsonPath("$.text").value("요약")).andExpect(jsonPath("$.warnings").isArray());
    }
    @ParameterizedTest @ValueSource(strings={"no_text","needs_confirmation"})
    void nonReadyContainsExplicitNulls(String state) throws Exception {
        when(ai.complete(anyString(),anyList(),eq(true))).thenReturn("{\"status\":\""+state+"\",\"summary\":null,\"detail\":null,\"warnings\":[]}");
        mvc.perform(post("/api/screen").contentType(MediaType.APPLICATION_JSON).content(body("")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value(state))
                .andExpect(jsonPath("$.summary").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.nullValue()));
    }
    @ParameterizedTest @ValueSource(ints={404,410})
    void sessionDenialDoesNotReturnAnalysis(int denial) throws Exception {
        when(sessions.requireActiveRole(2L,10L)).thenThrow(new ApiException(HttpStatus.valueOf(denial),"권한 없음"));
        mvc.perform(post("/api/screen").contentType(MediaType.APPLICATION_JSON).content(body(",\"sessionId\":10")))
                .andExpect(status().is(denial)).andExpect(jsonPath("$.summary").doesNotExist());
        verifyNoInteractions(ai,slots);
    }
    @Test
    void invalidSessionAndNoLoginAreRejected() throws Exception {
        mvc.perform(post("/api/screen").contentType(MediaType.APPLICATION_JSON).content(body(",\"sessionId\":-1"))).andExpect(status().isBadRequest());
        SecurityContextHolder.clearContext();
        mvc.perform(post("/api/screen").contentType(MediaType.APPLICATION_JSON).content(body(""))).andExpect(status().isUnauthorized());
        verifyNoInteractions(ai,slots,sessions);
    }
    @Test
    void hiddenQuestionReturnsFixedTextAndServerReason() throws Exception {
        when(ai.complete(anyString(),anyList(),eq(false))).thenReturn("힌트");
        mvc.perform(post("/api/screen").contentType(MediaType.APPLICATION_JSON).content(body(",\"question\":\"질문\",\"sessionId\":10")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.text").value("정답 숨김 설정으로 화면 설명을 표시할 수 없어요."))
                .andExpect(jsonPath("$.reason").value("ANSWER_HIDDEN"))
                .andExpect(jsonPath("$.schemaVersion").doesNotExist());
        verify(ai).complete(contains("정답 숨김 정책"),anyList(),eq(false));
    }

    @Test
    void hiddenAutomaticResponseNeverReturnsGeneratedBody() throws Exception {
        when(ai.complete(anyString(),anyList(),eq(true))).thenReturn("{\"status\":\"ready\",\"summary\":\"5/6\",\"detail\":\"완성 풀이\",\"warnings\":[]}");
        mvc.perform(post("/api/screen").contentType(MediaType.APPLICATION_JSON).content(body(",\"sessionId\":10")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("needs_confirmation"))
                .andExpect(jsonPath("$.reason").value("ANSWER_HIDDEN"))
                .andExpect(jsonPath("$.summary").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.text").value("정답 숨김 설정으로 화면 설명을 표시할 수 없어요."));
        verify(ai,times(1)).complete(anyString(),anyList(),eq(true));
    }

    @Test
    void realAiClientCollectsNdjsonOnceIntoSingleScreenResponse() throws Exception {
        var json=tools.jackson.databind.json.JsonMapper.builder().build();
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        var received=new java.util.concurrent.atomic.AtomicReference<String>();
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        String generated="{\"status\":\"ready\",\"summary\":\"HTTP 요약\",\"detail\":\"HTTP 상세\",\"warnings\":[]}";
        server.createContext("/v1/chat",exchange->{
            calls.incrementAndGet();
            received.set(new String(exchange.getRequestBody().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8));
            exchange.getResponseHeaders().set("Content-Type","application/x-ndjson");
            exchange.sendResponseHeaders(200,0);
            try(var out=exchange.getResponseBody()){
                for(String part:List.of(generated.substring(0,25),generated.substring(25))){
                    out.write((json.writeValueAsString(Map.of("delta",part))+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    out.flush();
                }
            }
        });
        server.start();
        try {
            var actual=new AiClient("http://127.0.0.1:"+server.getAddress().getPort(),"synthetic-test-key",AiAccessHeaders.none(),json);
            var quota=AiQuotaFixtures.quota(1,Duration.ofHours(1),new MutableClock(Instant.parse("2026-11-29T00:00:00Z")));
            var wireMvc=MockMvcBuilders.standaloneSetup(new ScreenController(new ScreenService(actual,
                    new AiSlots(1,Duration.ofSeconds(1)),quota,sessions)))
                    .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                    .setControllerAdvice(new GlobalExceptionHandler()).build();
            wireMvc.perform(post("/api/screen").contentType(MediaType.APPLICATION_JSON).content(body("")))
                    .andExpect(status().isOk()).andExpect(request().asyncNotStarted())
                    .andExpect(jsonPath("$.summary").value("HTTP 요약")).andExpect(jsonPath("$.detail").value("HTTP 상세"));
            org.assertj.core.api.Assertions.assertThat(calls.get()).isEqualTo(1);
            var sent=json.readTree(received.get());
            org.assertj.core.api.Assertions.assertThat(sent.get("json_mode").asBoolean()).isTrue();
            org.assertj.core.api.Assertions.assertThat(sent.get("messages").get(0).get("images").get(0).asString()).isEqualTo(PNG);
            org.assertj.core.api.Assertions.assertThat(AiQuotaFixtures.hasRoom(quota,2,AiFeature.SCREEN_AUTO)).isFalse();
        } finally { server.stop(0); }
    }
}
