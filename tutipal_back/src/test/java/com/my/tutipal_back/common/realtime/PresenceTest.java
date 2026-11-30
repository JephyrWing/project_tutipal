package com.my.tutipal_back.common.realtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import java.security.Principal;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.messaging.Message;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;
import org.springframework.web.socket.messaging.SessionSubscribeEvent;
import org.springframework.web.socket.messaging.SessionUnsubscribeEvent;

import com.my.tutipal_back.common.realtime.Presence.Online;
import com.my.tutipal_back.common.realtime.Presence.PresenceChanged;

/** PT-135: Presence publishes PresenceChanged after its map changed, so a listener re-reading isOnline sees it. */
class PresenceTest {

    private record Seen(PresenceChanged event, boolean online) {
    }

    private final List<Seen> seen = new ArrayList<>();
    /** "attendance" when PresenceChanged is published, "teacher" when the teacher presence alert goes out. */
    private final List<String> order = new ArrayList<>();
    private Presence presence;
    private final Principal student = () -> "42";

    {
        ApplicationEventPublisher publisher = event -> {
            PresenceChanged changed = (PresenceChanged) event;
            seen.add(new Seen(changed, presence.isOnline(changed.sessionId(), changed.userId())));
            order.add("attendance");
        };
        SessionEvents events = mock(SessionEvents.class);
        doAnswer(inv -> order.add("teacher")).when(events).toTeacher(anyLong(), eq("presence"), anyLong());
        presence = new Presence(events, publisher);
    }

    private static Message<byte[]> frame(StompCommand command, String socket, String subscription, String dest) {
        StompHeaderAccessor h = StompHeaderAccessor.create(command);
        h.setSessionId(socket);
        h.setSubscriptionId(subscription);
        if (dest != null) {
            h.setDestination(dest);
        }
        return MessageBuilder.createMessage(new byte[0], h.getMessageHeaders());
    }

    private void subscribe(String socket, String subscription) {
        presence.onSubscribe(new SessionSubscribeEvent(this,
                frame(StompCommand.SUBSCRIBE, socket, subscription, "/topic/sessions/7/events"), student));
    }

    @Test
    void subscribeThenDisconnectPublishesAfterTheMapChanged() {
        subscribe("ws1", "s1");
        assertThat(presence.onlinePairs()).containsExactly(new Online(7L, 42L));

        presence.onDisconnect(new SessionDisconnectEvent(this,
                frame(StompCommand.DISCONNECT, "ws1", null, null), "ws1", CloseStatus.NORMAL, student));

        assertThat(seen).containsExactly(new Seen(new PresenceChanged(7L, 42L), true),
                new Seen(new PresenceChanged(7L, 42L), false));
        assertThat(presence.isOnline(7L, 42L)).isFalse();
        // attendance is updated (synchronously) before the teacher screen is told to re-read it
        assertThat(order).containsExactly("attendance", "teacher", "attendance", "teacher");
    }

    @Test
    void secondTabKeepsTheStudentOnlineWhenTheFirstUnsubscribes() {
        subscribe("ws1", "s1");
        subscribe("ws2", "s1");

        presence.onUnsubscribe(new SessionUnsubscribeEvent(this,
                frame(StompCommand.UNSUBSCRIBE, "ws1", "s1", null), student));

        assertThat(seen.get(seen.size() - 1)).isEqualTo(new Seen(new PresenceChanged(7L, 42L), true));
        assertThat(presence.onlinePairs()).containsExactly(new Online(7L, 42L));
    }

    @Test
    void teacherTopicIsNotPresence() {
        presence.onSubscribe(new SessionSubscribeEvent(this,
                frame(StompCommand.SUBSCRIBE, "ws1", "s1", "/topic/sessions/7/teacher"), student));

        assertThat(seen).isEmpty();
        assertThat(presence.isOnline(7L, 42L)).isFalse();
    }
}
