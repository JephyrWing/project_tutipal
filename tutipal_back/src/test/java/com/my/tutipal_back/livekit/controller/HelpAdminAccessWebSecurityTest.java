package com.my.tutipal_back.livekit.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import jakarta.servlet.Filter;
import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import com.my.tutipal_back.common.auth.service.AppLoginSuccessHandler;
import com.my.tutipal_back.common.config.SecurityConfig;
import com.my.tutipal_back.common.exception.GlobalExceptionHandler;
import com.my.tutipal_back.common.realtime.Presence;
import com.my.tutipal_back.common.realtime.SessionEvents;
import com.my.tutipal_back.livekit.entity.HelpRequest;
import com.my.tutipal_back.livekit.entity.HelpRequest.Status;
import com.my.tutipal_back.livekit.repository.HelpChatStore;
import com.my.tutipal_back.livekit.repository.HelpRequestRepository;
import com.my.tutipal_back.livekit.service.HelpChatService;
import com.my.tutipal_back.livekit.service.HelpDrawingService;
import com.my.tutipal_back.livekit.service.LiveKitAccess;
import com.my.tutipal_back.livekit.service.LiveKitAdmin;
import com.my.tutipal_back.livekit.service.LiveKitProxy;
import com.my.tutipal_back.livekit.service.LiveKitTokens;
import com.my.tutipal_back.livekit.service.ScreenShareService;
import com.my.tutipal_back.sessions.entity.SessionParticipant;
import com.my.tutipal_back.sessions.entity.SessionRole;
import com.my.tutipal_back.sessions.entity.StudySession;
import com.my.tutipal_back.sessions.repository.SessionParticipantRepository;
import com.my.tutipal_back.sessions.repository.StudySessionRepository;
import com.my.tutipal_back.sessions.service.StudySessionService;
import com.my.tutipal_back.users.entity.Role;
import com.my.tutipal_back.users.entity.User;
import com.my.tutipal_back.users.service.SocialOAuth2UserService;
import com.my.tutipal_back.users.service.UserService;

/**
 * PT-67: a global ADMIN who has no session_participants row for the lesson is denied every help entry point
 * (help request list/create/accept/later/end, help chat, help drawing, help and class LiveKit tickets, ticket reuse),
 * over the real SecurityConfig filter chain with the real help services and StudySessionService (repositories mocked,
 * no DB). The ADMIN authority itself is live in this chain (/api/admin/** answers 200 for the admin, 403 for a
 * teacher), so the denials come from the participant checks, not from a missing role. Mirrors
 * MaterialReconciliationPostgresTest.nonParticipantAdminIsDeniedOnLessonRoutesButCanModerateContent.
 */
@SpringJUnitWebConfig(HelpAdminAccessWebSecurityTest.Config.class)
class HelpAdminAccessWebSecurityTest {

    private static final long TEACHER = 1L;
    private static final long STUDENT = 2L;
    private static final long ADMIN = 99L;
    private static final long LESSON = 10L;
    private static final long ACCEPTED_HELP = 7L;
    private static final long PENDING_HELP = 8L;
    private static final String CSRF = "pt67-csrf-token";

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @Import({SecurityConfig.class, GlobalExceptionHandler.class, ScreenShareController.class,
            HelpChatController.class, DrawingController.class, LiveKitValidateController.class, AdminProbe.class})
    static class Config {
        @Bean SocialOAuth2UserService oauth() { return mock(SocialOAuth2UserService.class); }
        @Bean AppLoginSuccessHandler loginSuccess() { return mock(AppLoginSuccessHandler.class); }
        @Bean StudySessionRepository studySessionRepository() { return mock(StudySessionRepository.class); }
        @Bean SessionParticipantRepository sessionParticipantRepository() { return mock(SessionParticipantRepository.class); }
        @Bean HelpRequestRepository helpRequestRepository() { return mock(HelpRequestRepository.class); }
        @Bean HelpChatStore helpChatStore() { return mock(HelpChatStore.class); }
        @Bean UserService userService() { return mock(UserService.class); }
        @Bean SessionEvents sessionEvents() { return mock(SessionEvents.class); }
        @Bean LiveKitTokens liveKitTokens() { return mock(LiveKitTokens.class); }
        @Bean LiveKitAdmin liveKitAdmin() { return mock(LiveKitAdmin.class); }
        @Bean LiveKitProxy liveKitProxy() { return mock(LiveKitProxy.class); }
        @Bean SimpMessagingTemplate broker() { return mock(SimpMessagingTemplate.class); }

        @Bean
        StudySessionService studySessionService(StudySessionRepository sessions, SessionParticipantRepository participants,
                UserService users, SessionEvents events) {
            return new StudySessionService(sessions, participants, users, events, mock(Presence.class),
                    mock(ApplicationEventPublisher.class));
        }

        @Bean
        ScreenShareService screenShareService(HelpRequestRepository helps, StudySessionService sessions, UserService users,
                LiveKitTokens tokens, SessionEvents events) {
            return new ScreenShareService(helps, sessions, users, tokens, events, "wss://livekit.pt67.test");
        }

        @Bean
        HelpChatService helpChatService(HelpChatStore store, SessionEvents events) {
            return new HelpChatService(store, events);
        }

        @Bean
        HelpDrawingService helpDrawingService(HelpRequestRepository helps, ScreenShareService shares,
                StudySessionService sessions, SimpMessagingTemplate broker) {
            return new HelpDrawingService(helps, shares, sessions, broker);
        }

        @Bean
        LiveKitAccess liveKitAccess(ScreenShareService shares, LiveKitAdmin admin) {
            return new LiveKitAccess(shares, admin, Duration.ofHours(12));
        }
    }

    /** Stands in for an admin-only route so the test shows the ADMIN authority is effective in this filter chain. */
    @RestController
    static class AdminProbe {
        @GetMapping("/api/admin/pt67-probe")
        String probe() {
            return "admin";
        }
    }

    @Autowired WebApplicationContext context;
    @Autowired StudySessionRepository lessons;
    @Autowired SessionParticipantRepository participants;
    @Autowired HelpRequestRepository helps;
    @Autowired HelpChatStore chat;
    @Autowired UserService users;
    @Autowired SessionEvents events;
    @Autowired LiveKitTokens tokens;
    @Autowired LiveKitAdmin liveKit;
    @Autowired LiveKitProxy proxy;
    @Autowired SimpMessagingTemplate broker;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        reset(lessons, participants, helps, chat, users, events, tokens, liveKit, proxy, broker);
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();

        StudySession lesson = new StudySession("PT67 lesson", "수학", "PT67CODE", TEACHER, 30);
        ReflectionTestUtils.setField(lesson, "id", LESSON);
        when(lessons.findById(LESSON)).thenReturn(Optional.of(lesson));
        when(lessons.lockById(LESSON)).thenReturn(Optional.of(lesson));
        when(participants.findBySessionIdAndUserId(LESSON, TEACHER))
                .thenReturn(Optional.of(new SessionParticipant(LESSON, TEACHER, SessionRole.TEACHER)));
        when(participants.findBySessionIdAndUserId(LESSON, STUDENT))
                .thenReturn(Optional.of(new SessionParticipant(LESSON, STUDENT, SessionRole.STUDENT)));
        when(participants.findBySessionIdAndUserId(LESSON, ADMIN)).thenReturn(Optional.empty());

        HelpRequest accepted = help(ACCEPTED_HELP, true);
        accepted.acceptBy(TEACHER);
        HelpRequest pending = help(PENDING_HELP, false);
        for (HelpRequest help : List.of(accepted, pending)) {
            when(helps.findById(help.getId())).thenReturn(Optional.of(help));
            when(helps.lockById(help.getId())).thenReturn(Optional.of(help));
            when(helps.sessionIdOf(help.getId())).thenReturn(Optional.of(LESSON));
        }
        when(helps.findBySessionIdAndStatusInOrderByIdAsc(eq(LESSON), any())).thenReturn(List.of(accepted, pending));

        when(chat.lock(ACCEPTED_HELP)).thenReturn(new HelpChatStore.Context(LESSON, STUDENT, TEACHER, "ACCEPTED", false));
        when(chat.role(LESSON, TEACHER)).thenReturn(Optional.of("TEACHER"));
        when(chat.role(LESSON, STUDENT)).thenReturn(Optional.of("STUDENT"));
        when(chat.role(LESSON, ADMIN)).thenReturn(Optional.empty());
        when(chat.after(ACCEPTED_HELP, 0L, 101)).thenReturn(List.of());

        when(users.namesOf(any())).thenReturn(Map.of());
        when(liveKit.ready()).thenReturn(true);
        when(tokens.mint(anyString(), anyString(), any())).thenReturn("upstream-livekit-token");
    }

    @Test
    void nonParticipantAdminIsDeniedOnEveryHelpEntryPoint() throws Exception {
        MockHttpSession admin = login(ADMIN, Role.ADMIN);
        String help = "/api/help/" + ACCEPTED_HELP;
        String chatBody = "{\"clientMessageId\":\"6f0f7a8e-3c1d-4c55-9a7e-1b2c3d4e5f60\",\"text\":\"PT67 admin probe\"}";
        String drawBody = "{\"message\":{\"k\":\"clear\"}}";

        // The ADMIN authority is effective: admin-only routes answer, a teacher is refused.
        mvc.perform(get("/api/admin/pt67-probe").session(admin)).andExpect(status().isOk());
        mvc.perform(get("/api/admin/pt67-probe").session(login(TEACHER, Role.USER))).andExpect(status().isForbidden());

        // Help requests (request list, create, accept, later, end).
        assertDenied(get("/api/sessions/" + LESSON + "/help"), admin);
        assertDenied(post("/api/sessions/" + LESSON + "/help").contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"PT67 admin request\",\"shareScreen\":true}"), admin);
        assertDenied(post("/api/help/" + PENDING_HELP + "/accept"), admin);
        assertDenied(post("/api/help/" + PENDING_HELP + "/later"), admin);
        assertDenied(post(help + "/end"), admin);

        // Help chat (read and send).
        assertDenied(get(help + "/messages"), admin);
        assertDenied(post(help + "/messages").contentType(MediaType.APPLICATION_JSON).content(chatBody), admin);

        // Help drawing.
        assertDenied(post(help + "/draw").contentType(MediaType.APPLICATION_JSON).content(drawBody), admin);

        // Help screen share ticket, and the class screen share ticket of the same lesson.
        assertDenied(post(help + "/token"), admin);
        assertDenied(post("/api/sessions/" + LESSON + "/screenshare/token"), admin);

        verify(chat, never()).after(anyLong(), anyLong(), anyInt());
        verify(chat, never()).previous(anyLong(), anyLong(), any());
        verify(chat, never()).insert(anyLong(), anyLong(), any(), anyString());
        verify(helps, never()).save(any());
        verify(tokens, never()).mint(anyString(), anyString(), any());
        verifyNoInteractions(events, broker, proxy);
        assertThat(helps.findById(PENDING_HELP).orElseThrow().getStatus()).isEqualTo(Status.PENDING);
        assertThat(helps.findById(ACCEPTED_HELP).orElseThrow().getStatus()).isEqualTo(Status.ACCEPTED);
    }

    @Test
    void adminCannotReuseTheTeachersLiveKitHelpTicket() throws Exception {
        MockHttpSession teacher = login(TEACHER, Role.USER);
        MockHttpSession admin = login(ADMIN, Role.ADMIN);

        // Positive control: the real participant gets a session-bound help ticket from the same fixture.
        String url = mvc.perform(csrf(post("/api/help/" + ACCEPTED_HELP + "/token"), teacher))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").value("session-bound"))
                .andReturn().getResponse().getContentAsString();
        String key = url.replaceAll(".*\"/livekit/([^\"]+)\".*", "$1");
        assertThat(key).doesNotContain("\"");
        verify(tokens).mint(eq("u" + TEACHER), anyString(), any());
        clearInvocations(tokens);

        mvc.perform(get("/livekit/" + key + "/rtc/validate").session(admin))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));
        verifyNoInteractions(proxy);
        verify(tokens, never()).mint(anyString(), anyString(), any());
    }

    /**
     * An ADMIN who held a help ticket while it was the lesson's teacher loses it in its own login session once its
     * participant row is gone: the validate re-check runs the real participant check (404) before any upstream call.
     */
    @Test
    void adminTicketFromItsOwnSessionStopsWorkingOnceItIsNoLongerAParticipant() throws Exception {
        MockHttpSession admin = login(ADMIN, Role.ADMIN);
        when(participants.findBySessionIdAndUserId(LESSON, ADMIN))
                .thenReturn(Optional.of(new SessionParticipant(LESSON, ADMIN, SessionRole.TEACHER)));
        String url = mvc.perform(csrf(post("/api/help/" + ACCEPTED_HELP + "/token"), admin))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String key = url.replaceAll(".*\"/livekit/([^\"]+)\".*", "$1");
        assertThat(key).doesNotContain("\"");

        when(participants.findBySessionIdAndUserId(LESSON, ADMIN)).thenReturn(Optional.empty());
        clearInvocations(tokens);

        mvc.perform(get("/livekit/" + key + "/rtc/validate").session(admin))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404));
        verifyNoInteractions(proxy);
        verify(tokens, never()).mint(anyString(), anyString(), any());
    }

    @Test
    void participantsStillReachTheSameHelpFeatures() throws Exception {
        MockHttpSession teacher = login(TEACHER, Role.USER);
        String help = "/api/help/" + ACCEPTED_HELP;

        mvc.perform(get(help + "/messages").session(teacher)).andExpect(status().isOk());
        mvc.perform(csrf(post(help + "/draw").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":{\"k\":\"clear\"}}"), teacher))
                .andExpect(status().isNoContent());
        verify(broker).convertAndSendToUser(eq(String.valueOf(STUDENT)), eq("/queue/draw"), any(Object.class));
        mvc.perform(get("/api/sessions/" + LESSON + "/help").session(teacher))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));
    }

    private void assertDenied(MockHttpServletRequestBuilder request, MockHttpSession login) throws Exception {
        mvc.perform(csrf(request, login))
                .andExpect(result -> assertThat(result.getResponse().getStatus())
                        .as("%s %s", result.getRequest().getMethod(), result.getRequest().getRequestURI())
                        .isEqualTo(HttpStatus.NOT_FOUND.value()))
                .andExpect(jsonPath("$.status").value(404));
    }

    private static MockHttpServletRequestBuilder csrf(MockHttpServletRequestBuilder request, MockHttpSession login) {
        return request.session(login).cookie(new Cookie("XSRF-TOKEN", CSRF)).header("X-XSRF-TOKEN", CSRF);
    }

    private static HelpRequest help(long id, boolean shareScreen) {
        HelpRequest help = new HelpRequest(LESSON, STUDENT, "PT67 synthetic help", shareScreen);
        ReflectionTestUtils.setField(help, "id", id);
        return help;
    }

    private static MockHttpSession login(long id, Role role) {
        User user = new User("google", "pt67-" + id, "사용자");
        ReflectionTestUtils.setField(user, "id", id);
        ReflectionTestUtils.setField(user, "role", role);
        var principal = SocialOAuth2UserService.principalOf(user);
        var auth = UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities());
        var session = new MockHttpSession();
        // MockHttpSession defaults to a 0 s idle limit, so LiveKitAccess.sessionValid treated the session as expired
        // whenever 1 ms passed between two requests (401 instead of the expected 404). Use the 2 h idle timeout.
        session.setMaxInactiveInterval((int) Duration.ofHours(2).toSeconds());
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                new SecurityContextImpl(auth));
        return session;
    }
}
