package com.my.tutipal_back.org;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.users.entity.Role;
import com.my.tutipal_back.users.service.UserService;

/**
 * PT-134 기관 권한 확인을 한 곳에 모은다. 기관 API 는 이 검사를 먼저 하고, 그다음 모든 조회를 그 기관(org_id)으로 묶는다.
 * 없는 기관과 남의 기관은 구별하지 않고 403 (기관이 있는지도 알리지 않음).
 */
@Component
public class OrgAccess {

    private final OrgStore store;
    private final UserService users;

    OrgAccess(OrgStore store, UserService users) {
        this.store = store;
        this.users = users;
    }

    /** 이 계정이 그 기관에서 그 역할(ACTIVE)이 아니면 403. */
    public void requireOrgRole(long actorId, long orgId, OrgRole role) {
        if (!store.hasActiveRole(actorId, orgId, role)) {
            throw new ApiException(HttpStatus.FORBIDDEN, switch (role) {
                case ORG_ADMIN -> "이 기관의 관리자만 할 수 있어요";
                case ORG_TEACHER -> "이 기관의 선생님만 할 수 있어요";
                case ORG_STUDENT -> "이 기관의 학생만 할 수 있어요";
            });
        }
    }

    /** 시스템 관리자(users.role = ADMIN). /api/admin/** 필터 검사에 더해 서비스에서도 DB 의 현재 역할로 확인한다. */
    public void requireSystemAdmin(long actorId) {
        if (users.getUser(actorId).getRole() != Role.ADMIN) {
            throw new ApiException(HttpStatus.FORBIDDEN, "관리자만 기관을 관리할 수 있어요");
        }
    }
}
