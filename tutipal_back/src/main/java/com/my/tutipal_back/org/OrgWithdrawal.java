package com.my.tutipal_back.org;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import jakarta.persistence.EntityManager;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.my.tutipal_back.org.OrgStore.MemberRow;
import com.my.tutipal_back.org.OrgStore.OwnedRoom;
import com.my.tutipal_back.sessions.service.StudySessionService;

/**
 * PT-134 회원 탈퇴 때 기관 쪽 정리 (WithdrawalService 가 users 행을 잠근 직후, 수업 행을 잠그고 닫기 전에 부른다).
 * <ul>
 *   <li>탈퇴자의 명단 행은 모두 REMOVED (선생님 행이면 강좌 담당도 비운다).</li>
 *   <li>PT-146 (PM 2026-11-30): 탈퇴자가 담당이던 강좌, 그리고 탈퇴자가 방장인 아직 열리지 않은(SCHEDULED) 기관 회차의
 *       강좌는 바로 취소하지 않고 담당 선생님 미지정 유예를 시작한다 ({@link OrgTeacherGrace}). 회차는 SCHEDULED 그대로
 *       남고(열리지 않음), 기간 안에 담당이 정해지면 새 담당에게 넘어가고 아니면 스케줄러가 취소한다. 그래서 이 회차들은
 *       탈퇴 흐름의 "내가 방장인 열린 수업 닫기"에서 빠진다 (AccountCleanup#openOwnedSessionIds). 기관 관리자에게 넘기지
 *       않는다 (ORG_ADMIN 은 방장이 되지 않는다). 이미 열린 수업은 지금처럼 탈퇴 흐름이 종료한다.</li>
 *   <li>강좌가 없는 기관 회차(앱으로는 생기지 않음)는 예전처럼 CANCELLED.</li>
 * </ul>
 * 끝에 영속성 컨텍스트를 flush 한다: 이어서 탈퇴 흐름이 JDBC 로 "내가 방장인 열린 수업"을 읽으므로, 변경이 그
 * 조회에 보여야 한다.
 */
@Component
public class OrgWithdrawal {

    private final OrgStore store;
    private final OrgTeacherGrace grace;
    private final StudySessionService sessions;
    private final EntityManager entityManager;
    private final Clock clock;

    @Autowired
    public OrgWithdrawal(OrgStore store, OrgTeacherGrace grace, StudySessionService sessions,
                         EntityManager entityManager) {
        this(store, grace, sessions, entityManager, Clock.systemUTC());
    }

    OrgWithdrawal(OrgStore store, OrgTeacherGrace grace, StudySessionService sessions, EntityManager entityManager,
                  Clock clock) {
        this.store = store;
        this.grace = grace;
        this.sessions = sessions;
        this.entityManager = entityManager;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void releaseOf(long userId) {
        Instant now = clock.instant();
        // 잠금 순서: 명단 행 → 강좌 행 → 수업 행 (removeMember · 강좌 수정과 같은 순서)
        List<MemberRow> memberships = store.liveMembershipsOf(userId);
        Set<Long> courses = new TreeSet<>();
        for (MemberRow member : memberships) {
            if (member.orgRole() == OrgRole.ORG_TEACHER) {
                courses.addAll(store.coursesTaughtBy(member.id()));
            }
        }
        List<OwnedRoom> owned = store.scheduledOrgRoomsOwnedBy(userId);
        for (OwnedRoom room : owned) {
            if (room.courseId() != null) {
                courses.add(room.courseId());
            }
        }
        List<Long> courseIds = List.copyOf(courses);
        store.lockCourses(courseIds);
        for (MemberRow member : memberships) {
            if (member.orgRole() == OrgRole.ORG_TEACHER) {
                store.clearTeacher(member.id(), now);
            }
        }
        grace.start(courseIds, null, "owner account withdrawn", now);
        for (OwnedRoom room : owned) {
            if (room.courseId() == null && sessions.cancelIfScheduled(room.sessionId())) {
                store.audit(room.orgId(), null, OrgAudit.OCCURRENCE_CANCELLED, OrgAudit.SESSION, room.sessionId(),
                        "owner account withdrawn", now);
            }
        }
        for (MemberRow member : memberships) {
            store.remove(member.id(), now);
            store.audit(member.orgId(), null, OrgAudit.MEMBER_REMOVED, OrgAudit.MEMBER, member.id(),
                    "role=" + member.orgRole() + "; account withdrawn", now);
        }
        entityManager.flush();
    }
}
