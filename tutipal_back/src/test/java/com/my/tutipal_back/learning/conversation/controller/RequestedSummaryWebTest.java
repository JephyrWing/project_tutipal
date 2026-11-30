package com.my.tutipal_back.learning.conversation.controller;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.assertj.core.api.Assertions.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.learning.conversation.ConversationTestSupport;
import com.my.tutipal_back.learning.conversation.service.RequestedSummaryService;

class RequestedSummaryWebTest {
    final RequestedSummaryService service = mock(RequestedSummaryService.class);
    @AfterEach void clear() { ConversationTestSupport.logout(); }
    @Test void rejectionIsJsonBeforeStreamStarts() throws Exception {
        ConversationTestSupport.login(2);
        when(service.open(2, 17)).thenThrow(new ApiException(HttpStatus.NOT_FOUND, "대화를 찾을 수 없어요"));
        ConversationTestSupport.mvc(new RequestedSummaryController(service))
                .perform(post("/api/conversations/17/requested-summary").accept("text/event-stream"))
                .andExpect(status().isNotFound()).andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(jsonPath("$.message").value("대화를 찾을 수 없어요"));
    }
    @Test void completeResultHasDeltaDoneButNoSavedEvent() throws Exception {
        ConversationTestSupport.login(2);
        var opened = mock(RequestedSummaryService.Opened.class);
        when(service.open(2, 17)).thenReturn(opened);
        when(service.run(eq(opened), any())).thenReturn("임시 요약");
        var mvc = ConversationTestSupport.mvc(new RequestedSummaryController(service));
        var pending = mvc.perform(post("/api/conversations/17/requested-summary").accept("text/event-stream"))
                .andExpect(request().asyncStarted()).andReturn();
        pending.getAsyncResult(5000);
        String body = mvc.perform(asyncDispatch(pending)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(ConversationTestSupport.eventNames(body)).containsExactly("delta", "done");
        assertThat(ConversationTestSupport.event(body, "delta").json().get("t").asText()).isEqualTo("임시 요약");
        verify(opened).close();
    }
}
