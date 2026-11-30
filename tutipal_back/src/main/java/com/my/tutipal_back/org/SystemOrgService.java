package com.my.tutipal_back.org;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.org.OrgDtos.AppointAdminRequest;
import com.my.tutipal_back.org.OrgDtos.ClaimCode;
import com.my.tutipal_back.org.OrgDtos.CreateOrgRequest;
import com.my.tutipal_back.org.OrgDtos.IssuedMember;
import com.my.tutipal_back.org.OrgDtos.Member;
import com.my.tutipal_back.org.OrgDtos.OrgSummary;
import com.my.tutipal_back.org.OrgStore.MemberRow;
import com.my.tutipal_back.users.entity.User;
import com.my.tutipal_back.users.service.UserService;

/**
 * PT-134 시스템 관리자(users.role = ADMIN) 기능: 기관 만들기 · 목록(운영 정보만) · 기관 관리자 지정 · 해제.
 * 학생 학습 데이터는 보여 주지 않는다. /api/admin/** 필터 검사에 더해 여기서도 DB 의 현재 역할을 확인한다.
 */
@Service
@Transactional(readOnly = true)
public class SystemOrgService {

    static final String DEFAULT_TIME_ZONE = "Asia/Seoul";

    private final OrgStore store;
    private final OrgAccess access;
    private final UserService users;
    private final OrgProperties properties;
    private final Clock clock;

    @Autowired
    public SystemOrgService(OrgStore store, OrgAccess access, UserService users, OrgProperties properties) {
        this(store, access, users, properties, Clock.systemUTC());
    }

    SystemOrgService(OrgStore store, OrgAccess access, UserService users, OrgProperties properties, Clock clock) {
        this.store = store;
        this.access = access;
        this.users = users;
        this.properties = properties;
        this.clock = clock;
    }

    public List<OrgSummary> orgs(long actorId) {
        access.requireSystemAdmin(actorId);
        return store.orgs();
    }

    @Transactional
    public OrgSummary createOrg(long actorId, CreateOrgRequest request) {
        users.lockActiveAccount(actorId);
        access.requireSystemAdmin(actorId);
        String name = OrgText.orgName(request.name());
        String timeZone = timeZone(request.timeZone());
        if (store.orgNameTaken(name)) {
            throw new ApiException(HttpStatus.CONFLICT, "같은 이름의 기관이 이미 있어요");
        }
        Instant now = clock.instant();
        long orgId = store.insertOrg(name, timeZone, actorId, now);
        store.audit(orgId, actorId, OrgAudit.ORG_CREATED, OrgAudit.ORG, orgId, null, now);
        return store.orgs().stream().filter(o -> o.id() == orgId).findFirst()
                .orElseThrow(() -> new IllegalStateException("created org not found"));
    }

    public List<Member> admins(long actorId, long orgId) {
        access.requireSystemAdmin(actorId);
        requireOrg(orgId);
        return store.members(orgId, OrgRole.ORG_ADMIN, null).stream().map(MemberRow::view).toList();
    }

    /**
     * 기관 관리자 지정. userId 가 있으면 그 계정을 바로 ACTIVE 로(연결 코드 없음), 없으면 displayName 으로 INVITED 행과
     * 한 번만 보이는 연결 코드를 만든다.
     */
    @Transactional
    public IssuedMember appointAdmin(long actorId, long orgId, AppointAdminRequest request) {
        users.lockActiveAccount(actorId);
        access.requireSystemAdmin(actorId);
        requireOrg(orgId);
        Instant now = clock.instant();
        long memberId;
        ClaimCode claimCode = null;
        if (request.userId() != null) {
            User user = users.getUser(request.userId());
            if (store.holdsRole(orgId, user.getId(), OrgRole.ORG_ADMIN)) {
                throw new ApiException(HttpStatus.CONFLICT, "이미 이 기관의 관리자예요");
            }
            String displayName = request.displayName() == null || request.displayName().isBlank()
                    ? user.getName() : OrgText.displayName(request.displayName());
            memberId = store.insertMember(orgId, user.getId(), OrgRole.ORG_ADMIN, null, displayName,
                    OrgMemberStatus.ACTIVE, null, null, now);
        } else {
            String displayName = OrgText.displayName(request.displayName());
            String code = ClaimCodes.generate();
            Instant expiresAt = now.plus(properties.claimCodeTtl());
            memberId = store.insertMember(orgId, null, OrgRole.ORG_ADMIN, null, displayName,
                    OrgMemberStatus.INVITED, ClaimCodes.hash(ClaimCodes.normalize(code)), expiresAt, now);
            claimCode = new ClaimCode(code, expiresAt);
        }
        store.audit(orgId, actorId, OrgAudit.ADMIN_APPOINTED, OrgAudit.MEMBER, memberId,
                request.userId() != null ? "linked" : "invited", now);
        return new IssuedMember(store.member(orgId, memberId).orElseThrow().view(), claimCode);
    }

    /** 기관 관리자 해제 (REMOVED). 이미 해제됐으면 아무것도 하지 않는다. */
    @Transactional
    public void revokeAdmin(long actorId, long orgId, long memberId) {
        users.lockActiveAccount(actorId);
        access.requireSystemAdmin(actorId);
        requireOrg(orgId);
        MemberRow member = store.lockMember(orgId, memberId)
                .filter(m -> m.orgRole() == OrgRole.ORG_ADMIN)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "기관 관리자 명단에서 찾을 수 없어요"));
        if (member.status() == OrgMemberStatus.REMOVED) {
            return;
        }
        Instant now = clock.instant();
        store.remove(memberId, now);
        store.audit(orgId, actorId, OrgAudit.ADMIN_REVOKED, OrgAudit.MEMBER, memberId, null, now);
    }

    private void requireOrg(long orgId) {
        if (store.org(orgId).isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "기관을 찾을 수 없어요");
        }
    }

    private static String timeZone(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_TIME_ZONE;
        }
        try {
            return ZoneId.of(raw.strip()).getId();
        } catch (DateTimeException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "시간대를 알 수 없어요 (예: Asia/Seoul)");
        }
    }
}
