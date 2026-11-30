package com.my.tutipal_back.org;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

import jakarta.persistence.EntityManager;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.my.tutipal_back.org.OrgStore.MemberRow;
import com.my.tutipal_back.org.OrgStore.OwnedRoom;
import com.my.tutipal_back.sessions.service.StudySessionService;

/**
 * PT-134 회원 탈퇴 때 기관 쪽 정리 (WithdrawalService 가 users 행 · 수업 행을 잠근 뒤, 내가 연 수업을 닫기 전에 부른다).
 * <ul>
 *   <li>탈퇴하는 사람이 방장인 시작 전 기관 수업(SCHEDULED, 또는 OPEN 이지만 시작 시각 전)은 그 기관의 ACTIVE ORG_ADMIN
 *       (가장 먼저 지정된 사람)에게 넘긴다 (SESSION_OWNER_TRANSFERRED 감사). 관리자가 없으면 CANCELLED 로 닫아 같은 시각에
 *       회차를 다시 만들 수 있게 한다. 이미 시작한 수업은 지금처럼 탈퇴 흐름이 종료한다.</li>
 *   <li>탈퇴자의 명단 행은 모두 REMOVED (선생님 행이면 강좌 담당도 비운다).</li>
 * </ul>
 * 끝에 영속성 컨텍스트를 flush 한다: 이어서 탈퇴 흐름이 JDBC 로 "내가 방장인 열린 수업"을 읽으므로, 넘긴 방장 · 취소가 그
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
        for (OwnedRoom room : store.unstartedOrgRoomsOwnedBy(userId, now)) {
            Optional<Long> admin = store.firstActiveAdmin(room.orgId(), userId);
            if (admin.isPresent()) {
                if (sessions.transferOrgOwner(room.sessionId(), admin.get())) {
                    store.audit(room.orgId(), null, OrgAudit.SESSION_OWNER_TRANSFERRED, OrgAudit.SESSION,
                            room.sessionId(), "newOwnerUserId=" + admin.get() + "; owner account withdrawn", now);
                }
            } else if (sessions.cancelScheduled(room.sessionId())) {
                store.audit(room.orgId(), null, OrgAudit.OCCURRENCE_CANCELLED, OrgAudit.SESSION, room.sessionId(),
                        "owner account withdrawn; no org admin", now);
            }
        }
        for (MemberRow member : store.liveMembershipsOf(userId)) {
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
