package com.my.tutipal_back.attendance;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.my.tutipal_back.attendance.AttendanceDtos.AttendeeResponse;
import com.my.tutipal_back.attendance.AttendanceDtos.MyAttendanceResponse;
import com.my.tutipal_back.attendance.AttendanceDtos.SessionAttendanceResponse;
import com.my.tutipal_back.attendance.AttendanceStore.HistoryRow;
import com.my.tutipal_back.attendance.AttendanceStore.Row;
import com.my.tutipal_back.attendance.AttendanceStore.SessionTimes;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.common.realtime.Presence;
import com.my.tutipal_back.sessions.service.StudySessionService;
import com.my.tutipal_back.users.service.UserService;

/**
 * PT-135 attendance reads. The roster is for the teacher of that class only (same rule as the participant list:
 * non-participant 404, student 403). A student reads only their own history. Classes past retention are not shown.
 * "In class now" is the live presence map (same as the participant list's online dot), not the stored open interval,
 * so it is right even in the short window before the tracker/sweep updates the row (e.g. a re-join on a tab that
 * stayed subscribed).
 */
@Service
@Transactional(readOnly = true)
class AttendanceService {

    static final int HISTORY_LIMIT = 100;
    private static final String UNKNOWN_NAME = "(알 수 없음)";

    private final AttendanceStore store;
    private final AttendancePolicy policy;
    private final AttendanceProperties properties;
    private final StudySessionService sessions;
    private final UserService users;
    private final Presence presence;

    AttendanceService(AttendanceStore store, AttendancePolicy policy, AttendanceProperties properties,
                      StudySessionService sessions, UserService users, Presence presence) {
        this.store = store;
        this.policy = policy;
        this.properties = properties;
        this.sessions = sessions;
        this.users = users;
        this.presence = presence;
    }

    SessionAttendanceResponse roster(long teacherId, long sessionId) {
        sessions.requireTeacherOf(teacherId, sessionId);
        SessionTimes times = store.sessionTimes(sessionId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "방을 찾을 수 없어요"));
        if (times.endedAt() != null && times.endedAt().isBefore(retainedSince())) {
            throw new ApiException(HttpStatus.GONE, "출석 기록 보관 기간이 지났어요");
        }
        List<Row> rows = store.roster(sessionId);
        Map<Long, String> names = users.namesOf(rows.stream().map(Row::userId).toList());
        List<AttendeeResponse> students = rows.stream()
                .map(r -> new AttendeeResponse(r.userId(), names.getOrDefault(r.userId(), UNKNOWN_NAME),
                        policy.status(times.startedAt(), r.firstJoinedAt()), r.firstJoinedAt(), r.lastLeftAt(),
                        AttendancePolicy.minutes(policy.dwellSeconds(r.dwellSeconds(), r.openSince(),
                                times.endedAt())),
                        times.endedAt() == null && r.participant() && presence.isOnline(sessionId, r.userId()),
                        r.participant()))
                .toList();
        return new SessionAttendanceResponse(sessionId, times.startedAt(), times.endedAt(),
                policy.lateAfter().toMinutes(), students);
    }

    List<MyAttendanceResponse> history(long userId) {
        return store.history(userId, retainedSince(), HISTORY_LIMIT).stream()
                .map(this::mine)
                .toList();
    }

    private MyAttendanceResponse mine(HistoryRow r) {
        return new MyAttendanceResponse(r.sessionId(), r.title(), r.startedAt(), r.endedAt(),
                policy.status(r.startedAt(), r.firstJoinedAt()), r.firstJoinedAt(),
                AttendancePolicy.minutes(policy.dwellSeconds(r.dwellSeconds(), r.openSince(), r.endedAt())));
    }

    private Instant retainedSince() {
        return policy.now().minus(Duration.ofDays(properties.retentionDays()));
    }
}
