package com.my.tutipal_back.sessions.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import com.my.tutipal_back.common.realtime.Presence;
import com.my.tutipal_back.common.realtime.SessionEvents;
import com.my.tutipal_back.sessions.entity.SessionParticipant;
import com.my.tutipal_back.sessions.entity.SessionRole;
import com.my.tutipal_back.sessions.entity.SessionStatus;
import com.my.tutipal_back.sessions.entity.StudySession;
import com.my.tutipal_back.sessions.repository.SessionParticipantRepository;
import com.my.tutipal_back.sessions.repository.StudySessionRepository;
import com.my.tutipal_back.users.service.UserService;

/**
 * PT-59 rejection tests: a real {@link StudySessionService} over mocked repositories that keep rooms, participants and
 * rejoin blocks in memory, so a delete / save / owner transfer is seen by the next permission check.
 */
public final class InMemoryRooms {

    public final StudySessionRepository sessions = mock(StudySessionRepository.class);
    public final SessionParticipantRepository participants = mock(SessionParticipantRepository.class);
    public final UserService users = mock(UserService.class);
    public final SessionEvents events = mock(SessionEvents.class);
    public final ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
    public final StudySessionService service;

    private final Map<Long, StudySession> rooms = new HashMap<>();
    private final Map<List<Long>, SessionParticipant> members = new HashMap<>();
    private final Set<List<Long>> blocked = new HashSet<>();

    public InMemoryRooms() {
        when(sessions.findById(anyLong())).thenAnswer(i -> Optional.ofNullable(rooms.get(i.<Long>getArgument(0))));
        when(sessions.lockById(anyLong())).thenAnswer(i -> Optional.ofNullable(rooms.get(i.<Long>getArgument(0))));
        when(participants.findBySessionIdAndUserId(anyLong(), anyLong()))
                .thenAnswer(i -> Optional.ofNullable(members.get(List.of(i.<Long>getArgument(0), i.<Long>getArgument(1)))));
        when(participants.save(any(SessionParticipant.class))).thenAnswer(i -> {
            SessionParticipant p = i.getArgument(0);
            members.put(List.of(p.getSessionId(), p.getUserId()), p);
            return p;
        });
        doAnswer(i -> {
            SessionParticipant p = i.getArgument(0);
            members.remove(List.of(p.getSessionId(), p.getUserId()));
            return null;
        }).when(participants).delete(any(SessionParticipant.class));
        doAnswer(i -> blocked.add(List.of(i.<Long>getArgument(0), i.<Long>getArgument(1))))
                .when(participants).blockRejoin(anyLong(), anyLong());
        when(participants.isRejoinBlocked(anyLong(), anyLong()))
                .thenAnswer(i -> blocked.contains(List.of(i.<Long>getArgument(0), i.<Long>getArgument(1))));
        when(users.namesOf(any())).thenReturn(Map.of());
        service = new StudySessionService(sessions, participants, users, events, mock(Presence.class), publisher);
    }

    /** Personal room opened by {@code owner} (owner_id = owner, owner is TEACHER). */
    public StudySession personalRoom(long id, long owner) {
        StudySession room = new StudySession("room " + id, "자바", "CODE" + id, owner, 30);
        return put(id, room, owner);
    }

    /** PT-134 org course room of {@code orgId}, already opened (status OPEN). */
    public StudySession openOrgRoom(long id, long owner, long orgId) {
        StudySession room = StudySession.scheduled("org room " + id, "수학", "ORG" + id, owner, 30, orgId, 1L,
                Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2026-12-01T01:00:00Z"));
        ReflectionTestUtils.setField(room, "status", SessionStatus.OPEN);
        return put(id, room, owner);
    }

    public void student(long sessionId, long userId) {
        members.put(List.of(sessionId, userId), new SessionParticipant(sessionId, userId, SessionRole.STUDENT));
    }

    public boolean isMember(long sessionId, long userId) {
        return members.containsKey(List.of(sessionId, userId));
    }

    public boolean isBlocked(long sessionId, long userId) {
        return blocked.contains(List.of(sessionId, userId));
    }

    private StudySession put(long id, StudySession room, long owner) {
        ReflectionTestUtils.setField(room, "id", id);
        rooms.put(id, room);
        members.put(List.of(id, owner), new SessionParticipant(id, owner, SessionRole.TEACHER));
        return room;
    }
}
