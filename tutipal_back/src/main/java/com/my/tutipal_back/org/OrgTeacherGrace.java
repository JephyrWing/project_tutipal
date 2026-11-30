package com.my.tutipal_back.org;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.my.tutipal_back.org.OrgStore.CourseRef;
import com.my.tutipal_back.org.OrgStore.RoomRef;
import com.my.tutipal_back.sessions.service.StudySessionService;

/**
 * PT-146 담당 선생님이 없어진 강좌의 유예 (PM 2026-11-30). 담당 선생님이 기관에서 빠지거나 · 담당이 비거나 · 연결하지 않은
 * 선생님으로 바뀌거나 · 선생님 계정이 탈퇴하면, 아직 열리지 않은(SCHEDULED) 회차를 바로 취소하지 않고
 * app.org.teacher-grace(기본 3일) 동안 남겨 둔다.
 * <ul>
 *   <li>유예 중: courses.teacher_missing_since 에 시작 시각. 회차는 SCHEDULED 그대로(owner_id 도 그대로 — NULL 이 될 수
 *       없다), 이전 방장의 TEACHER 참가만 뺀다. 스케줄러는 열지 않으므로 학생도 들어올 수 없다. 열린 수업은 건드리지 않는다.
 *       기관 관리자는 GET /api/orgs/{orgId}/admin/alerts 와 /api/orgs/me 의 alertCount 로 계속 경고를 본다.</li>
 *   <li>연결된 담당 선생님이 정해지면: 표시를 지우고, 호출하는 쪽이 끝나지 않은 회차를 그 선생님에게 넘긴다.</li>
 *   <li>유예가 끝나거나 그 전에 회차 끝 예정 시각이 지나면: 스케줄러가 {@link #expire} 로 CANCELLED (ENDED 가 아니므로 같은
 *       시각에 다시 만들 수 있다).</li>
 * </ul>
 * 잠금 순서는 다른 기관 쓰기와 같다: 명단 행 → 강좌 행 → 수업 행.
 */
@Component
class OrgTeacherGrace {

    static final String ENDED_REASON = "담당 선생님 미지정 상태로 수업 끝 시각이 지남";

    private final OrgStore store;
    private final StudySessionService sessions;
    private final OrgProperties properties;

    OrgTeacherGrace(OrgStore store, StudySessionService sessions, OrgProperties properties) {
        this.store = store;
        this.sessions = sessions;
        this.properties = properties;
    }

    /**
     * 유예 시작. 호출하는 쪽이 강좌 행을 잠그고 담당을 이미 정리했다. 연결된 담당 선생님이 있는 강좌는 건너뛰고, 이미 유예 중인
     * 강좌는 처음 시각을 그대로 둔다 (새로 시작한 강좌마다 COURSE_TEACHER_MISSING 감사). 유예 중인 강좌의 열리지 않은 회차에서
     * 이전 방장의 선생님 참가를 뺀다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    void start(List<Long> courseIds, Long actorId, String reason, Instant now) {
        for (CourseRef course : store.markTeacherMissing(courseIds, now)) {
            store.audit(course.orgId(), actorId, OrgAudit.COURSE_TEACHER_MISSING, OrgAudit.COURSE, course.id(),
                    reason, now);
        }
        for (Long sessionId : store.teacherlessScheduledSessions(courseIds)) {
            sessions.detachScheduledOwner(sessionId);
        }
    }

    /** 유예 끝 (연결된 담당 선생님이 정해짐). 방장 이전은 호출하는 쪽이 {@link OrgRooms#transferRooms} 로 한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    void end(List<Long> courseIds, Long actorId, String reason, Instant now) {
        for (CourseRef course : store.clearTeacherMissing(courseIds, now)) {
            store.audit(course.orgId(), actorId, OrgAudit.COURSE_TEACHER_ASSIGNED, OrgAudit.COURSE, course.id(),
                    reason, now);
        }
    }

    /** 스케줄러: 담당 선생님이 있는 강좌의 회차만 연다. 강좌 행 FOR SHARE → 수업 행 순서라 유예 시작과 직렬화된다. */
    @Transactional
    public boolean open(long sessionId) {
        RoomRef room = store.room(sessionId).orElse(null);
        if (room == null) {
            return false;
        }
        if (room.courseId() != null && store.lockTeacherMissingSince(room.courseId(), true) != null) {
            return false;
        }
        return sessions.openScheduled(sessionId);
    }

    /**
     * 스케줄러: 끝 예정 시각이 지난 기관 수업 닫기. 강좌 행을 FOR SHARE 로 잠근 뒤 다시 본다: 그사이 유예가 시작된 강좌의 아직
     * 열리지 않은 회차면 ENDED 가 아니라 CANCELLED (같은 시각에 다시 만들 수 있게), 아니면 선생님 "수업 종료"와 같은 처리.
     */
    @Transactional
    public boolean endDue(long sessionId, Instant now) {
        RoomRef room = store.room(sessionId).orElse(null);
        if (room == null) {
            return false;
        }
        if (room.courseId() != null && store.lockTeacherMissingSince(room.courseId(), true) != null
                && sessions.cancelIfScheduled(sessionId)) {
            store.audit(room.orgId(), null, OrgAudit.OCCURRENCE_CANCELLED, OrgAudit.SESSION, sessionId, ENDED_REASON,
                    now);
            return true;
        }
        return sessions.endScheduled(sessionId);
    }

    /**
     * 스케줄러: 강좌 행을 잠근 뒤 아직 유예 중이고 유예가 끝났거나 끝 예정 시각이 지났는지 다시 보고, 그래도 SCHEDULED 면
     * CANCELLED (OCCURRENCE_CANCELLED 감사, actor 없음). 그사이 담당이 정해졌거나 열린 · 취소된 회차는 그대로.
     */
    @Transactional
    public boolean expire(long sessionId, Instant now) {
        RoomRef room = store.room(sessionId).orElse(null);
        if (room == null || room.courseId() == null) {
            return false;
        }
        Instant since = store.lockTeacherMissingSince(room.courseId(), false);
        if (since == null) {
            return false;
        }
        boolean graceOver = !since.plus(properties.teacherGrace()).isAfter(now);
        boolean endPassed = room.scheduledEndAt() != null && !room.scheduledEndAt().isAfter(now);
        if (!graceOver && !endPassed) {
            return false;
        }
        if (!sessions.cancelIfScheduled(sessionId)) {
            return false;
        }
        store.audit(room.orgId(), null, OrgAudit.OCCURRENCE_CANCELLED, OrgAudit.SESSION, sessionId,
                graceOver ? expiredReason() : ENDED_REASON, now);
        return true;
    }

    /** 이 시각까지 유예를 시작한 강좌는 유예가 끝났다. */
    Instant graceStartedBy(Instant now) {
        return now.minus(properties.teacherGrace());
    }

    Instant deleteAt(Instant missingSince) {
        return missingSince.plus(properties.teacherGrace());
    }

    /** 예: "담당 선생님 미지정 3일 경과". */
    String expiredReason() {
        Duration grace = properties.teacherGrace();
        String length = grace.toHoursPart() == 0 && grace.toMinutesPart() == 0 && grace.toSecondsPart() == 0
                ? grace.toDays() + "일" : grace.toString();
        return "담당 선생님 미지정 " + length + " 경과";
    }
}
