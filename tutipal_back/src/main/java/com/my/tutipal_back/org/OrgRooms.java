package com.my.tutipal_back.org;

import java.time.Instant;
import java.util.List;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.my.tutipal_back.sessions.service.StudySessionService;

/**
 * PT-134 명단 변경을 강좌의 끝나지 않은 회차 수업(SCHEDULED · OPEN)에 반영한다. 끝난 수업은 건드리지 않는다.
 * 호출하는 쪽이 해당 강좌 행을 먼저 잠근다 ({@link OrgStore#lockCourses}) — 회차 만들기와 직렬화해 빠지는 학생이 없게.
 */
@Component
class OrgRooms {

    private final OrgStore store;
    private final StudySessionService sessions;

    OrgRooms(OrgStore store, StudySessionService sessions) {
        this.store = store;
        this.sessions = sessions;
    }

    /**
     * 방장 이전 (sessionIds = 끝나지 않은 회차). 새 방장은 언제나 그 강좌의 담당 선생님 계정이다 (PM 2026-11-30:
     * ORG_ADMIN 은 방장이 되지 않는다). 실제로 바뀐 수업마다 감사 기록.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    int transferRooms(long orgId, List<Long> sessionIds, long newOwnerUserId, Long actorId, String reason,
                      Instant now) {
        int moved = 0;
        for (Long sessionId : sessionIds) {
            if (sessions.transferOrgOwner(sessionId, newOwnerUserId)) {
                moved++;
                store.audit(orgId, actorId, OrgAudit.SESSION_OWNER_TRANSFERRED, OrgAudit.SESSION, sessionId,
                        "newOwnerUserId=" + newOwnerUserId + "; " + reason, now);
            }
        }
        return moved;
    }

    /**
     * 담당 선생님이 없어질 때(기관에서 빠짐 · 담당 비움 · 미연결 선생님으로 바꿈 · 탈퇴): 아직 열리지 않은(SCHEDULED) 회차를
     * CANCELLED 로 닫는다 (ENDED 가 아니므로 새 담당이 정해지면 같은 시각에 다시 만들 수 있다). 열린 수업은 방장을 그대로 둔다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    int cancelScheduledRooms(long orgId, List<Long> courseIds, Long actorId, String reason, Instant now) {
        int cancelled = 0;
        for (Long courseId : courseIds) {
            for (Long sessionId : store.scheduledSessionsOfCourse(courseId)) {
                if (sessions.cancelIfScheduled(sessionId)) {
                    cancelled++;
                    store.audit(orgId, actorId, OrgAudit.OCCURRENCE_CANCELLED, OrgAudit.SESSION, sessionId, reason,
                            now);
                }
            }
        }
        return cancelled;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    int addStudentToLiveRooms(List<Long> courseIds, long userId) {
        int added = 0;
        for (Long sessionId : store.liveSessionsOfCourses(courseIds)) {
            if (sessions.addOrgStudent(sessionId, userId)) {
                added++;
            }
        }
        return added;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    int removeStudentFromScheduledRooms(List<Long> courseIds, long userId) {
        int removed = 0;
        for (Long sessionId : store.liveSessionsOfCourses(courseIds)) {
            if (sessions.removeScheduledStudent(sessionId, userId)) {
                removed++;
            }
        }
        return removed;
    }
}
