package com.my.tutipal_back.org;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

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
 *   <li>탈퇴하는 사람이 방장인 아직 열리지 않은(SCHEDULED) 기관 수업은 CANCELLED 로 닫는다 (OCCURRENCE_CANCELLED 감사).
 *       ENDED 가 아니므로 새 담당 선생님이 정해지면 같은 시각에 회차를 다시 만들 수 있다. 기관 관리자에게 넘기지 않는다
 *       (PM 2026-11-30: ORG_ADMIN 은 방장이 되지 않는다). 이미 열린 수업은 지금처럼 탈퇴 흐름이 종료한다.</li>
 *   <li>탈퇴자의 명단 행은 모두 REMOVED (선생님 행이면 강좌 담당도 비운다).</li>
 * </ul>
 * 끝에 영속성 컨텍스트를 flush 한다: 이어서 탈퇴 흐름이 JDBC 로 "내가 방장인 열린 수업"을 읽으므로, 취소가 그
 * 조회에 보여야 한다.
 */
@Component
public class OrgWithdrawal {

    private final OrgStore store;
    private final StudySessionService sessions;
    private final EntityManager entityManager;
    private final Clock clock;

    @Autowired
    public OrgWithdrawal(OrgStore store, StudySessionService sessions, EntityManager entityManager) {
        this(store, sessions, entityManager, Clock.systemUTC());
    }

    OrgWithdrawal(OrgStore store, StudySessionService sessions, EntityManager entityManager, Clock clock) {
        this.store = store;
        this.sessions = sessions;
        this.entityManager = entityManager;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void releaseOf(long userId) {
        Instant now = clock.instant();
        // 잠금 순서: 명단 행 → 담당 강좌 행 → 수업 행 (removeMember · 강좌 수정과 같은 순서)
        List<MemberRow> memberships = store.liveMembershipsOf(userId);
        List<Long> taught = new ArrayList<>();
        for (MemberRow member : memberships) {
            if (member.orgRole() == OrgRole.ORG_TEACHER) {
                taught.addAll(store.coursesTaughtBy(member.id()));
            }
        }
        store.lockCourses(taught.stream().distinct().sorted().toList());
        for (OwnedRoom room : store.scheduledOrgRoomsOwnedBy(userId)) {
            if (sessions.cancelIfScheduled(room.sessionId())) {
                store.audit(room.orgId(), null, OrgAudit.OCCURRENCE_CANCELLED, OrgAudit.SESSION, room.sessionId(),
                        "owner account withdrawn", now);
            }
        }
        for (MemberRow member : memberships) {
            if (member.orgRole() == OrgRole.ORG_TEACHER) {
                store.clearTeacher(member.id(), now);
            }
            store.remove(member.id(), now);
            store.audit(member.orgId(), null, OrgAudit.MEMBER_REMOVED, OrgAudit.MEMBER, member.id(),
                    "role=" + member.orgRole() + "; account withdrawn", now);
        }
        entityManager.flush();
    }
}
