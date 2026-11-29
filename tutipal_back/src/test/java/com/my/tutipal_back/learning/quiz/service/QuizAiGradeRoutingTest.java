package com.my.tutipal_back.learning.quiz.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.my.tutipal_back.ai.client.AiClient;
import com.my.tutipal_back.ai.client.AiSlots;
import com.my.tutipal_back.learning.quiz.entity.QuizType;
import com.my.tutipal_back.sessions.dto.ChatSettings;

import tools.jackson.databind.json.JsonMapper;

/** PT-88: subjective-answer grading goes through the grading route (fine-tuned model); quiz generation does not. */
class QuizAiGradeRoutingTest {

    private final AiClient ai = mock(AiClient.class);
    private final QuizAi quizAi = new QuizAi(ai, new AiSlots(1, Duration.ofSeconds(1)), JsonMapper.builder().build());

    @Test
    @SuppressWarnings("unchecked")
    void gradeUsesGradeRouteWithTrainedMessageShape() {
        when(ai.completeGrade(anyString(), anyList()))
                .thenReturn("{\"reason\":\"r\",\"correct\":true,\"feedback\":\"잘했어요\"}");

        QuizAi.Grade grade = quizAi.grade("Q", "M", "S");

        assertThat(grade).isEqualTo(new QuizAi.Grade(true, "잘했어요"));
        ArgumentCaptor<String> system = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<List<AiClient.Message>> messages = ArgumentCaptor.forClass(List.class);
        verify(ai).completeGrade(system.capture(), messages.capture());
        assertThat(system.getValue()).startsWith("너는 학생 답안을 채점하는 조교다.");
        assertThat(messages.getValue()).containsExactly(new AiClient.Message("user",
                "<question>Q</question>\n<model_answer>M</model_answer>\n<student_answer>S</student_answer>"));
        verify(ai, never()).complete(anyString(), anyList(), anyBoolean());
    }

    @Test
    void generateStaysOnTheGeneralRoute() {
        when(ai.complete(anyString(), anyList(), eq(true)))
                .thenReturn("{\"question\":\"질문\",\"modelAnswer\":\"답\"}");

        quizAi.generate(new ChatSettings("수학", 3, false, false), QuizType.TEXT, null);

        verify(ai, never()).completeGrade(anyString(), anyList());
    }
}
