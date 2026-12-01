package com.my.tutipal_back.common.realtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.security.Principal;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessagingException;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import com.my.tutipal_back.sessions.entity.SessionParticipant;
import com.my.tutipal_back.sessions.entity.SessionRole;
import com.my.tutipal_back.sessions.entity.StudySession;
import com.my.tutipal_back.sessions.repository.SessionParticipantRepository;
import com.my.tutipal_back.sessions.repository.StudySessionRepository;
import com.my.tutipal_back.sessions.service.StudySessionService;
import com.my.tutipal_back.users.service.UserService;

/**
 * PT-25 NFR-SEC-05: STOMP 는 화면에서 서버로 보내는 SEND 를 모두 막고, 세션 토픽 구독은 참가자만,
 * teacher 토픽은 그 세션 선생님만 허용한다.
 */
class StompAuthInterceptorTest {

    private static final Principal TEACHER = () -> "1";
    private static final Principal STUDENT = () -> "2";
    private static final Principal OUTSIDER = () -> "3";

    private StompAuthInterceptor interceptor;
    private final MessageChannel channel = mock(MessageChannel.class);

    @BeforeEach
    void setUp() {
        StudySessionService sessions = mock(StudySessionService.class);
        when(sessions.roleOf(1L, 10L)).thenReturn(Optional.of(SessionRole.TEACHER));
        when(sessions.roleOf(2L, 10L)).thenReturn(Optional.of(SessionRole.STUDENT));
        when(sessions.roleOf(3L, 10L)).thenReturn(Optional.empty());
        interceptor = new StompAuthInterceptor(sessions);
    }

    @Test
    void sendIsRejectedEvenForTeacherOnOwnSessionTopic() {
        Message<byte[]> send = frame(StompCommand.SEND, TEACHER, "/topic/sessions/10/events");

        assertThatThrownBy(() -> interceptor.preSend(send, channel)).isInstanceOf(MessagingException.class);
    }

    @Test
    void participantsCanSubscribeToSessionEvents() {
        assertAllowed(TEACHER, "/topic/sessions/10/events");
        assertAllowed(STUDENT, "/topic/sessions/10/events");
    }

    @Test
    void onlyTeacherCanSubscribeToTeacherTopic() {
        assertAllowed(TEACHER, "/topic/sessions/10/teacher");
        assertRejected(STUDENT, "/topic/sessions/10/teacher");
    }

    @Test
    void outsiderCannotSubscribeToAnySessionTopic() {
        assertRejected(OUTSIDER, "/topic/sessions/10/events");
        assertRejected(OUTSIDER, "/topic/sessions/10/teacher");
    }

    /**
     * PT-67: a global ADMIN (ROLE_ADMIN authority) with no participant row cannot subscribe to the lesson's events or
     * teacher topic (where help requests are announced), through the real StudySessionService. Its personal queues stay
     * open, but those only carry messages addressed to the admin itself; help drawings and help chat notices are sent
     * only to the help's student and teacher (HelpDrawingServiceTest, HelpChatServiceTest).
     */
    @Test
    void nonParticipantAdminCannotSubscribeToHelpTopics() {
        StudySessionRepository lessons = mock(StudySessionRepository.class);
        SessionParticipantRepository participants = mock(SessionParticipantRepository.class);
        when(lessons.findById(10L)).thenReturn(Optional.of(new StudySession("PT67 lesson", "수학", "PT67CODE", 1L, 30)));
        when(participants.findBySessionIdAndUserId(10L, 1L))
                .thenReturn(Optional.of(new SessionParticipant(10L, 1L, SessionRole.TEACHER)));
        when(participants.findBySessionIdAndUserId(10L, 99L)).thenReturn(Optional.empty());
        StompAuthInterceptor real = new StompAuthInterceptor(new StudySessionService(lessons, participants,
                mock(UserService.class), mock(SessionEvents.class), mock(Presence.class),
                mock(ApplicationEventPublisher.class)));
        Principal admin = UsernamePasswordAuthenticationToken.authenticated("99", null,
                List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));

        for (String topic : List.of("/topic/sessions/10/events", "/topic/sessions/10/teacher")) {
            Message<byte[]> subscribe = frame(StompCommand.SUBSCRIBE, admin, topic);
            assertThatThrownBy(() -> real.preSend(subscribe, channel))
                    .as(topic).isInstanceOf(MessagingException.class).hasMessage("세션 참가자 아님");
        }
        Message<byte[]> teacher = frame(StompCommand.SUBSCRIBE, TEACHER, "/topic/sessions/10/teacher");
        assertThatCode(() -> real.preSend(teacher, channel)).doesNotThrowAnyException();
    }

    @Test
    void subscriptionWithoutLoginIsRejected() {
        assertRejected(null, "/topic/sessions/10/events");
        assertRejected(null, "/user/queue/events");
    }

    @Test
    void personalQueuesAreAllowedForAnyLoggedInUser() {
        assertAllowed(OUTSIDER, "/user/queue/events");
        assertAllowed(OUTSIDER, "/user/queue/draw");
    }

    @Test
    void unknownOrMalformedDestinationsAreRejected() {
        assertRejected(TEACHER, "/topic/sessions/10/other");
        assertRejected(TEACHER, "/topic/sessions/abc/events");
        assertRejected(TEACHER, "/topic/sessions/10/events/extra");
        assertRejected(TEACHER, "/user/queue/other");
        assertRejected(TEACHER, "/topic/broadcast");
        assertRejected(TEACHER, null);
    }

    @Test
    void connectAndOtherFramesPassThrough() {
        Message<byte[]> connect = frame(StompCommand.CONNECT, TEACHER, null);

        assertThat(interceptor.preSend(connect, channel)).isSameAs(connect);
    }

    private void assertAllowed(Principal user, String destination) {
        Message<byte[]> subscribe = frame(StompCommand.SUBSCRIBE, user, destination);
        assertThatCode(() -> interceptor.preSend(subscribe, channel)).doesNotThrowAnyException();
    }

    private void assertRejected(Principal user, String destination) {
        Message<byte[]> subscribe = frame(StompCommand.SUBSCRIBE, user, destination);
        assertThatThrownBy(() -> interceptor.preSend(subscribe, channel)).isInstanceOf(MessagingException.class);
    }

    private static Message<byte[]> frame(StompCommand command, Principal user, String destination) {
        StompHeaderAccessor h = StompHeaderAccessor.create(command);
        h.setUser(user);
        if (destination != null) {
            h.setDestination(destination);
        }
        h.setLeaveMutable(true);
        return MessageBuilder.createMessage(new byte[0], h.getMessageHeaders());
    }
}
