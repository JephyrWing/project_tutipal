package com.my.tutipal_back.org;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.org.OrgDtos.ClaimResult;
import com.my.tutipal_back.org.OrgDtos.MyOrg;
import com.my.tutipal_back.org.OrgDtos.MyOrgs;
import com.my.tutipal_back.org.OrgStore.MemberRow;
import com.my.tutipal_back.org.OrgStore.Membership;
import com.my.tutipal_back.org.OrgStore.OrgRow;
import com.my.tutipal_back.users.service.UserService;

/**
 * PT-134 사용자 쪽: 명단 연결 코드로 내 계정을 명단 행에 연결하기 · 내 기관 목록. 계정마다 실패 횟수 제한은
 * {@link OrgClaimService} 가 감싼다 (이 클래스를 직접 부르지 않는다).
 */
@Service
@Transactional(readOnly = true)
public class OrgMembershipService {

    private static final int UPCOMING_LIMIT = 50;

    private final OrgStore store;
    private final OrgRooms rooms;
    private final UserService users;
    private final Clock clock;

    @Autowired
    public OrgMembershipService(OrgStore store, OrgRooms rooms, UserService users) {
        this(store, rooms, users, Clock.systemUTC());
    }

    OrgMembershipService(OrgStore store, OrgRooms rooms, UserService users,
                         Clock clock) {
        this.store = store;
        this.rooms = rooms;
        this.users = users;
        this.clock = clock;
    }

    /**
     * 맞지 않는 코드 · 만료된 코드 · 이미 쓴 코드는 모두 같은 404 (어느 경우인지 알리지 않음). 연결되면 코드는 지워진다(일회용).
     * 학생이면 속한 강좌의 끝나지 않은 회차에 STUDENT 로 들어가고, 선생님이면 담당 강좌의 끝나지 않은 회차 방장이 된다.
     */
    @Transactional
    public ClaimResult claim(long userId, String code) {
        users.lockActiveAccount(userId);
        String normalized = ClaimCodes.normalize(code);
        if (normalized == null) {
            throw invalidCode();
        }
        Instant now = clock.instant();
        MemberRow member = store.lockMemberByClaimHash(ClaimCodes.hash(normalized))
                .filter(m -> m.status() == OrgMemberStatus.INVITED)
                .filter(m -> m.claimExpiresAt() != null && now.isBefore(m.claimExpiresAt()))
                .orElseThrow(OrgMembershipService::invalidCode);
        long orgId = member.orgId();
        if (store.holdsRole(orgId, userId, member.orgRole())) {
            throw new ApiException(HttpStatus.CONFLICT, "이미 이 기관에 같은 역할로 연결돼 있어요");
        }
        store.activate(member.id(), userId, now);
        if (member.orgRole() == OrgRole.ORG_STUDENT) {
            List<Long> courseIds = store.coursesOfMember(member.id());
            store.lockCourses(courseIds);
            rooms.addStudentToLiveRooms(courseIds, userId);
        } else if (member.orgRole() == OrgRole.ORG_TEACHER) {
            List<Long> courseIds = store.coursesTaughtBy(member.id());
            store.lockCourses(courseIds);
            rooms.transferRooms(orgId, store.liveSessionsOfCourses(courseIds), userId, userId,
                    "course teacher memberId=" + member.id() + " claimed", now);
        }
        store.audit(orgId, userId, OrgAudit.MEMBER_CLAIMED, OrgAudit.MEMBER, member.id(),
                "role=" + member.orgRole(), now);
        String orgName = store.org(orgId).map(OrgRow::name).orElse("");
        return new ClaimResult(orgId, orgName, member.orgRole(), member.displayName());
    }

    /** 내 기관 · 역할과, 내가 참가자인 끝나지 않은 기관 수업 (예정 시각 순, 최대 50개). */
    public MyOrgs me(long userId) {
        Map<Long, MyOrg> orgs = new LinkedHashMap<>();
        for (Membership m : store.activeMemberships(userId)) {
            orgs.computeIfAbsent(m.orgId(), id -> new MyOrg(id, m.orgName(), new ArrayList<>())).roles()
                    .add(m.orgRole());
        }
        List<MyOrg> list = orgs.values().stream().map(o -> new MyOrg(o.orgId(), o.name(), List.copyOf(o.roles())))
                .toList();
        return new MyOrgs(list, store.upcoming(userId, UPCOMING_LIMIT));
    }

    private static ApiException invalidCode() {
        return new ApiException(HttpStatus.NOT_FOUND, "연결 코드가 맞지 않거나 만료됐어요");
    }
}
