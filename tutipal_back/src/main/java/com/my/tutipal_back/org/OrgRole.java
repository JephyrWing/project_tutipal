package com.my.tutipal_back.org;

/**
 * PT-134 기관 안의 역할 (org_members.org_role). 계정 역할(users.role)과도, 수업 안 역할(SessionRole)과도 별개다.
 * 한 사람이 여러 기관에, 한 기관에서 여러 역할로 속할 수 있다.
 */
public enum OrgRole {
    ORG_ADMIN, ORG_TEACHER, ORG_STUDENT
}
