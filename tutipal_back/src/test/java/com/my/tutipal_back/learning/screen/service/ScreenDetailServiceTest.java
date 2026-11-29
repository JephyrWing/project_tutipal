package com.my.tutipal_back.learning.screen.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import com.my.tutipal_back.ai.client.*;
import com.my.tutipal_back.ai.quota.*;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.learning.screen.dto.ScreenRequest;
import com.my.tutipal_back.sessions.dto.ChatSettings;
import com.my.tutipal_back.sessions.entity.SessionRole;
import com.my.tutipal_back.sessions.service.StudySessionService;

class ScreenDetailServiceTest {
    private static final String PNG = Base64.getEncoder().encodeToString(new byte[]{(byte)137,80,78,71,13,10,26,10});
    private static final String READY = "{\"status\":\"ready\",\"summary\":\"화면 요약\",\"detail\":\"개념의 상세 설명\",\"warnings\":[]}";
    private final AiClient ai = mock(AiClient.class);
    private final AiSlots slots = mock(AiSlots.class);
    private final StudySessionService sessions = mock(StudySessionService.class);
    private final AiQuota quota = AiQuotaFixtures.quota(1, Duration.ofHours(1),
            new MutableClock(Instant.parse("2026-11-29T00:00:00Z")));
    private final ScreenService service = new ScreenService(ai, slots, quota, sessions);

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setup() {
        when(slots.run(any(Duration.class), any(Supplier.class))).thenAnswer(i -> ((Supplier<?>)i.getArgument(1)).get());
        when(ai.complete(anyString(), anyList(), eq(true))).thenReturn(READY);
        when(sessions.requireActiveRole(2L,10L)).thenReturn(SessionRole.STUDENT);
        when(sessions.chatSettings(2L,10L)).thenReturn(new ChatSettings("수학",2,true,true));
    }

    @Test
    void oneFrameOneJsonCallAndOneAutoCharge() {
        var result = service.analyze(2L,new ScreenRequest(PNG,null));
        assertThat(result.schemaVersion()).isEqualTo(1);
        assertThat(result.status()).isEqualTo("ready");
        assertThat(result.text()).isEqualTo(result.summary());
        assertThat(result.detail()).isEqualTo("개념의 상세 설명");
        verify(ai,times(1)).complete(contains("JSON"),argThat(m -> m.size()==1 && m.getFirst().images().equals(List.of(PNG))),eq(true));
        verifyNoInteractions(sessions);
        assertThat(AiQuotaFixtures.hasRoom(quota,2,AiFeature.SCREEN_AUTO)).isFalse();
        assertThat(AiQuotaFixtures.hasRoom(quota,2,AiFeature.CHAT)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings={"STUDENT_HIDDEN","STUDENT_VISIBLE","TEACHER"})
    void permissionAndServerSettingsDeterminePolicy(String mode) {
        boolean hidden = mode.equals("STUDENT_HIDDEN");
        when(sessions.requireActiveRole(2L,10L)).thenReturn(mode.equals("TEACHER")?SessionRole.TEACHER:SessionRole.STUDENT);
        when(sessions.chatSettings(2L,10L)).thenReturn(new ChatSettings("수학",2,!mode.equals("STUDENT_VISIBLE"),true));
        service.analyze(2L,new ScreenRequest(PNG,null,10L));
        verify(ai).complete(argThat(s -> s.contains("수업 학생의 정답 숨김 정책이 켜져 있다") == hidden),anyList(),eq(true));
        verify(sessions,times(3)).requireActiveRole(2L,10L);
    }

    @ParameterizedTest
    @ValueSource(ints={404,410})
    void unauthorizedOrEndedSessionNeverCallsAiOrReserves(int status) {
        when(sessions.requireActiveRole(2L,10L)).thenThrow(new ApiException(HttpStatus.valueOf(status),"권한 없음"));
        assertThatThrownBy(()->service.analyze(2L,new ScreenRequest(PNG,null,10L)))
                .isInstanceOfSatisfying(ApiException.class,e->assertThat(e.getStatus().value()).isEqualTo(status));
        verifyNoInteractions(ai,slots);
        assertThat(AiQuotaFixtures.hasRoom(quota,2,AiFeature.SCREEN_AUTO)).isTrue();
    }

    @Test
    void completedResultIsNotPublishedAfterAccessLossOrPolicyTightening() {
        when(sessions.chatSettings(2L,10L)).thenReturn(new ChatSettings("수학",2,false,true));
        when(ai.complete(anyString(),anyList(),eq(true))).thenAnswer(i->{
            when(sessions.chatSettings(2L,10L)).thenReturn(new ChatSettings("수학",2,true,true));
            return READY;
        });
        assertThatThrownBy(()->service.analyze(2L,new ScreenRequest(PNG,null,10L)))
                .isInstanceOfSatisfying(ApiException.class,e->assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT));
        assertThat(AiQuotaFixtures.hasRoom(quota,2,AiFeature.SCREEN_AUTO)).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void lossWhileWaitingRejectsBeforeModelAndRefunds() {
        when(slots.run(any(Duration.class),any(Supplier.class))).thenAnswer(i->{
            when(sessions.requireActiveRole(2L,10L)).thenThrow(new ApiException(HttpStatus.NOT_FOUND,"퇴장"));
            return ((Supplier<?>)i.getArgument(1)).get();
        });
        assertThatThrownBy(()->service.analyze(2L,new ScreenRequest(PNG,null,10L))).isInstanceOf(ApiException.class);
        verifyNoInteractions(ai);
        assertThat(AiQuotaFixtures.hasRoom(quota,2,AiFeature.SCREEN_AUTO)).isTrue();
    }

    @Test
    void lossDuringGenerationRejectsResultWithoutUndoingModelUsage() {
        when(ai.complete(anyString(),anyList(),eq(true))).thenAnswer(i->{
            when(sessions.requireActiveRole(2L,10L)).thenThrow(new ApiException(HttpStatus.GONE,"종료"));
            return READY;
        });
        assertThatThrownBy(()->service.analyze(2L,new ScreenRequest(PNG,null,10L))).isInstanceOf(ApiException.class);
        assertThat(AiQuotaFixtures.hasRoom(quota,2,AiFeature.SCREEN_AUTO)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings={"no_text","needs_confirmation"})
    void nonReadyHasNoSummaryOrDetailAndFixedNotice(String status) {
        when(ai.complete(anyString(),anyList(),eq(true))).thenReturn(
                "{\"status\":\""+status+"\",\"summary\":null,\"detail\":null,\"warnings\":[\"insufficient_evidence\"]}");
        var result=service.analyze(2L,new ScreenRequest(PNG,null));
        assertThat(result.status()).isEqualTo(status);
        assertThat(result.summary()).isNull();assertThat(result.detail()).isNull();assertThat(result.text()).isNotBlank();
    }

    @ParameterizedTest
    @ValueSource(strings={"not json","{}","{\"status\":\"ready\",\"summary\":\"s\",\"detail\":null,\"warnings\":[]}",
        "{\"status\":\"no_text\",\"summary\":\"unsafe\",\"detail\":null,\"warnings\":[]}",
        "{\"status\":\"unknown\",\"summary\":null,\"detail\":null,\"warnings\":[]}",
        "{\"status\":\"ready\",\"summary\":\"s\",\"detail\":\"d\",\"warnings\":[\"SECRET\"]}"})
    void malformedGenerationIsChargedOnceNotRetriedOrReturned(String raw) {
        when(ai.complete(anyString(),anyList(),eq(true))).thenReturn(raw);
        assertThatThrownBy(()->service.analyze(2L,new ScreenRequest(PNG,null)))
                .isInstanceOfSatisfying(ApiException.class,e->assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY));
        verify(ai,times(1)).complete(anyString(),anyList(),eq(true));
        assertThat(AiQuotaFixtures.hasRoom(quota,2,AiFeature.SCREEN_AUTO)).isFalse();
    }

    @Test
    void lengthBoundsAreUtf16AndNeverTruncateToSuccess() {
        assertThat(ScreenResultParser.parse(READY.replace("화면 요약","가".repeat(400))).summary()).hasSize(400);
        assertThatThrownBy(()->ScreenResultParser.parse(READY.replace("화면 요약","가".repeat(401)))).isInstanceOf(ApiException.class);
        assertThat(ScreenResultParser.parse(READY.replace("개념의 상세 설명","나".repeat(6000))).detail()).hasSize(6000);
        assertThatThrownBy(()->ScreenResultParser.parse(READY.replace("개념의 상세 설명","나".repeat(6001)))).isInstanceOf(ApiException.class);
        assertThatThrownBy(()->ScreenResultParser.parse(READY+READY)).isInstanceOf(ApiException.class);
    }
}
