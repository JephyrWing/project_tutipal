package com.my.tutipal_back.common.realtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;
import org.springframework.web.socket.messaging.SessionSubscribeEvent;
import org.springframework.web.socket.messaging.SessionUnsubscribeEvent;

/**
 * 접속 중 표시(목업 20 초록 점): 세션 events 토픽을 구독 중인 사람 = 접속 중.
 * PT-135: 구독 표가 바뀐 뒤 {@link PresenceChanged} 를 발행한다 (출석 기록이 같은 스레드에서 받는다). 교사 화면의 presence
 * 알림은 그다음에 보내, 알림을 받고 출석을 다시 읽을 때 갱신된 기록이 보이게 한다.
 * ponytail: 서버 1대 메모리 기준, 세션 · 사람 수가 적어 전체 훑기. 서버 여러 대 지원은 별도 설계
 */
@Component
public class Presence {

    /** 한 사람의 이 세션 구독이 생기거나 없어진 뒤 (표를 바꾼 다음) 발행된다. 지금 상태는 {@link #isOnline}로 다시 읽는다. */
    public record PresenceChanged(Long sessionId, Long userId) {
    }

    /** 접속 중인 (세션, 사람) 한 쌍. */
    public record Online(Long sessionId, Long userId) {
    }

    private record Entry(Long sessionId, Long userId) {
    }

    /** key = WebSocket 연결 id + "/" + 구독 id */
    private final Map<String, Entry> subscriptions = new ConcurrentHashMap<>();
    private final SessionEvents events;
    private final ApplicationEventPublisher publisher;

    public Presence(SessionEvents events, ApplicationEventPublisher publisher) {
        this.events = events;
        this.publisher = publisher;
    }

    public Set<Long> onlineUsers(Long sessionId) {
        return subscriptions.values().stream()
                .filter(e -> e.sessionId().equals(sessionId))
                .map(Entry::userId)
                .collect(Collectors.toSet());
    }

    /** 이 사람이 이 세션 events 토픽을 하나라도(탭 · 재연결 포함) 구독 중인가. */
    public boolean isOnline(Long sessionId, Long userId) {
        return subscriptions.values().stream()
                .anyMatch(e -> e.sessionId().equals(sessionId) && e.userId().equals(userId));
    }

    /** 지금 접속 중인 (세션, 사람) 전부 (중복 구독은 하나로). */
    public Set<Online> onlinePairs() {
        return subscriptions.values().stream()
                .map(e -> new Online(e.sessionId(), e.userId()))
                .collect(Collectors.toSet());
    }

    @EventListener
    void onSubscribe(SessionSubscribeEvent event) {
        StompHeaderAccessor h = StompHeaderAccessor.wrap(event.getMessage());
        Long sessionId = StompAuthInterceptor.eventsTopicSession(h.getDestination());
        if (sessionId == null || event.getUser() == null) {
            return;
        }
        Long userId = Long.valueOf(event.getUser().getName());
        subscriptions.put(h.getSessionId() + "/" + h.getSubscriptionId(), new Entry(sessionId, userId));
        publisher.publishEvent(new PresenceChanged(sessionId, userId));
        events.toTeacher(sessionId, "presence", userId);
    }

    @EventListener
    void onUnsubscribe(SessionUnsubscribeEvent event) {
        StompHeaderAccessor h = StompHeaderAccessor.wrap(event.getMessage());
        Entry gone = subscriptions.remove(h.getSessionId() + "/" + h.getSubscriptionId());
        if (gone != null) {
            publisher.publishEvent(new PresenceChanged(gone.sessionId(), gone.userId()));
            events.toTeacher(gone.sessionId(), "presence", gone.userId());
        }
    }

    @EventListener
    void onDisconnect(SessionDisconnectEvent event) {
        String prefix = event.getSessionId() + "/";
        List<Entry> gone = new ArrayList<>();
        subscriptions.entrySet().removeIf(e -> {
            if (e.getKey().startsWith(prefix)) {
                gone.add(e.getValue());
                return true;
            }
            return false;
        });
        // 표에서 지운 다음에 알린다 (받는 쪽이 isOnline 으로 다시 읽을 때 지운 구독이 보이지 않게)
        for (Entry e : gone) {
            publisher.publishEvent(new PresenceChanged(e.sessionId(), e.userId()));
            events.toTeacher(e.sessionId(), "presence", e.userId());
        }
    }
}
