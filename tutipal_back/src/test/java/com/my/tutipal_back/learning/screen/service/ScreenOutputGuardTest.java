package com.my.tutipal_back.learning.screen.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.*;
import org.springframework.http.HttpStatus;
import com.my.tutipal_back.ai.client.*;
import com.my.tutipal_back.ai.quota.*;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.learning.screen.dto.*;
import com.my.tutipal_back.sessions.dto.ChatSettings;
import com.my.tutipal_back.sessions.entity.SessionRole;
import com.my.tutipal_back.sessions.service.StudySessionService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ScreenOutputGuardTest {
    static final String PNG = Base64.getEncoder().encodeToString(new byte[]{(byte)137,80,78,71,13,10,26,10});
    final AiClient ai = mock(AiClient.class);
    final AiSlots slots = mock(AiSlots.class);
    final StudySessionService sessions = mock(StudySessionService.class);
    final AiQuota quota = AiQuotaFixtures.quota(1, Duration.ofHours(1), new MutableClock(Instant.parse("2026-11-30T00:00:00Z")));
    final ScreenService service = new ScreenService(ai, slots, quota, sessions);

    static JsonNode fixtures() throws Exception {
        try (var stream = ScreenOutputGuardTest.class.getResourceAsStream("/pt17-guard-fixtures.json")) {
            return JsonMapper.builder().build().readValue(new String(stream.readAllBytes(), StandardCharsets.UTF_8), JsonNode.class);
        }
    }
    static String leak() throws Exception { return fixtures().get(0).get("raw").asString(); }

    @BeforeEach @SuppressWarnings("unchecked") void setup() throws Exception {
        when(slots.run(any(Duration.class), any(Supplier.class))).thenAnswer(i -> ((Supplier<?>)i.getArgument(1)).get());
        when(slots.run(any(Supplier.class))).thenAnswer(i -> ((Supplier<?>)i.getArgument(0)).get());
        when(ai.complete(anyString(), anyList(), anyBoolean())).thenReturn(leak());
        when(sessions.requireActiveRole(2L,10L)).thenReturn(SessionRole.STUDENT);
        when(sessions.chatSettings(2L,10L)).thenReturn(new ChatSettings("수학",2,true,true));
    }

    @TestFactory Stream<DynamicTest> capturedAndMutatedFreeTextNeverEscapes() throws Exception {
        List<DynamicTest> tests = new ArrayList<>();
        for (JsonNode f : fixtures()) {
            tests.add(DynamicTest.dynamicTest(f.get("id").asString(), () -> {
                var parsed = ScreenResultParser.parse(f.get("raw").asString());
                var blocked = ScreenOutputGuard.apply(parsed, true);
                assertThat(blocked.status()).isEqualTo("needs_confirmation");
                assertThat(blocked.summary()).isNull(); assertThat(blocked.detail()).isNull();
                assertThat(blocked.text()).isEqualTo(ScreenOutputGuard.NOTICE);
                assertThat(ScreenOutputGuard.apply(parsed, false)).isSameAs(parsed);
            }));
        }
        return tests.stream();
    }

    @Test void actualServiceBlocksBothFieldsAndTextAfterExactlyOneGenerationAndOneCharge() {
        var r = service.analyze(2L, new ScreenRequest(PNG,null,10L));
        assertThat(r).isEqualTo(ScreenOutputGuard.blocked());
        verify(ai,times(1)).complete(anyString(),anyList(),eq(true));
        assertThat(AiQuotaFixtures.hasRoom(quota,2,AiFeature.SCREEN_AUTO)).isFalse();
        assertThat(AiQuotaFixtures.hasRoom(quota,2,AiFeature.CHAT)).isTrue();
    }

    @Test void personalModePreservesResponseAndOneCall() throws Exception {
        var r = service.analyze(2L,new ScreenRequest(PNG,null));
        assertThat(r).isEqualTo(ScreenResultParser.parse(leak()));
        verify(ai,times(1)).complete(anyString(),anyList(),eq(true));
        verifyNoInteractions(sessions);
    }

    @Test void hiddenManualQuestionCannotBypassUsingLegacyText() {
        when(ai.complete(anyString(),anyList(),eq(false))).thenReturn("정답은 5/6. 완성 풀이입니다.");
        assertThat(service.describe(2L,new ScreenRequest(PNG,"설명해 줘",10L))).isEqualTo(ScreenOutputGuard.NOTICE);
        verify(ai,times(1)).complete(anyString(),anyList(),eq(false));
        assertThat(AiQuotaFixtures.hasRoom(quota,2,AiFeature.SCREEN_MANUAL)).isFalse();
    }

    @Test void tighteningPolicyDuringGenerationStillRejects() throws Exception {
        when(sessions.chatSettings(2L,10L)).thenReturn(new ChatSettings("수학",2,false,true));
        when(ai.complete(anyString(),anyList(),eq(true))).thenAnswer(i -> {
            when(sessions.chatSettings(2L,10L)).thenReturn(new ChatSettings("수학",2,true,true));
            return leak();
        });
        assertThatThrownBy(() -> service.analyze(2L,new ScreenRequest(PNG,null,10L)))
            .isInstanceOfSatisfying(ApiException.class,e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT));
        verify(ai,times(1)).complete(anyString(),anyList(),eq(true));
    }

    @Test void accessLossDuringGenerationStillRejects() throws Exception {
        when(ai.complete(anyString(),anyList(),eq(true))).thenAnswer(i -> {
            when(sessions.requireActiveRole(2L,10L)).thenThrow(new ApiException(HttpStatus.GONE,"종료"));
            return leak();
        });
        assertThatThrownBy(() -> service.analyze(2L,new ScreenRequest(PNG,null,10L)))
            .isInstanceOfSatisfying(ApiException.class,e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.GONE));
        verify(ai,times(1)).complete(anyString(),anyList(),eq(true));
    }

    @Test void noAccessNeverGenerates() {
        when(sessions.requireActiveRole(2L,10L)).thenThrow(new ApiException(HttpStatus.NOT_FOUND,"권한 없음"));
        assertThatThrownBy(() -> service.analyze(2L,new ScreenRequest(PNG,null,10L))).isInstanceOf(ApiException.class);
        verifyNoInteractions(ai);
    }

    @Test void fakeSafeHintAndTaintedCompatibilityTextAreNotTrusted() {
        var fake = new ScreenResponse(1,"ready","안전한 힌트입니다","알 수 없는 자유 본문",List.of(),"별도 정답 유출");
        assertThat(ScreenOutputGuard.apply(fake,true)).isEqualTo(ScreenOutputGuard.blocked());
        var empty = new ScreenResponse(1,"no_text",null,null,List.of(),"정답 5/6");
        assertThat(ScreenOutputGuard.apply(empty,true).text()).isEqualTo("화면에서 읽을 내용을 찾지 못했어요.");
    }

    @Test void serverSetsReasonOnlyForBlockedOutput() {
        var response = service.analyze(2L,new ScreenRequest(PNG,null,10L));
        assertThat(response.reason()).isEqualTo("ANSWER_HIDDEN");
        assertThat(response.text()).isEqualTo(ScreenOutputGuard.NOTICE);
        verify(ai,times(1)).complete(anyString(),anyList(),eq(true));
    }
    @Test void personalHasNoPolicyReason() {
        assertThat(service.analyze(2L,new ScreenRequest(PNG,null)).reason()).isNull();
    }
    @Test void modelCannotInjectServerOnlyReason() {
        when(ai.complete(anyString(),anyList(),eq(true))).thenReturn("{\"status\":\"needs_confirmation\",\"summary\":null,\"detail\":null,\"warnings\":[],\"reason\":\"ANSWER_HIDDEN\"}");
        assertThatThrownBy(()->service.analyze(2L,new ScreenRequest(PNG,null,10L)))
            .isInstanceOfSatisfying(ApiException.class,e->assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY));
        verify(ai,times(1)).complete(anyString(),anyList(),eq(true));
    }
    @Test void manualTypedResponseHasServerReasonAndNoRawText() {
        var result=service.describeResult(2L,new ScreenRequest(PNG,"설명해 주세요",10L));
        assertThat(result.reason()).isEqualTo("ANSWER_HIDDEN");
        assertThat(result.text()).isEqualTo(ScreenOutputGuard.NOTICE);
        verify(ai,times(1)).complete(anyString(),anyList(),eq(false));
    }
}
