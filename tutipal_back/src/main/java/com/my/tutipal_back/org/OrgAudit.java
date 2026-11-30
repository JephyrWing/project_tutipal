package com.my.tutipal_back.org;

/** PT-134 org_audit_actions.action 값. */
final class OrgAudit {

    static final String ORG_CREATED = "ORG_CREATED";
    static final String ADMIN_APPOINTED = "ADMIN_APPOINTED";
    static final String ADMIN_REVOKED = "ADMIN_REVOKED";
    static final String MEMBER_INVITED = "MEMBER_INVITED";
    static final String MEMBER_REMOVED = "MEMBER_REMOVED";
    static final String MEMBER_CLAIMED = "MEMBER_CLAIMED";
    static final String CLAIM_CODE_REISSUED = "CLAIM_CODE_REISSUED";
    static final String COURSE_CREATED = "COURSE_CREATED";
    static final String COURSE_UPDATED = "COURSE_UPDATED";
    static final String COURSE_ARCHIVED = "COURSE_ARCHIVED";
    static final String COURSE_MEMBER_ADDED = "COURSE_MEMBER_ADDED";
    static final String COURSE_MEMBER_REMOVED = "COURSE_MEMBER_REMOVED";
    static final String OCCURRENCE_CREATED = "OCCURRENCE_CREATED";
    static final String OCCURRENCE_CANCELLED = "OCCURRENCE_CANCELLED";
    static final String SESSION_OWNER_TRANSFERRED = "SESSION_OWNER_TRANSFERRED";
    /** PT-146 담당 선생님이 없어져 유예 시작 / 연결된 담당 선생님이 정해져 유예 끝. */
    static final String COURSE_TEACHER_MISSING = "COURSE_TEACHER_MISSING";
    static final String COURSE_TEACHER_ASSIGNED = "COURSE_TEACHER_ASSIGNED";
    /** PT-136: 파일 가져오기로 이름을 바꾼 명단 행 · 반영한 가져오기 (target ORG). */
    static final String MEMBER_UPDATED = "MEMBER_UPDATED";
    static final String IMPORT_COMMITTED = "IMPORT_COMMITTED";

    static final String ORG = "ORG";
    static final String MEMBER = "MEMBER";
    static final String COURSE = "COURSE";
    static final String SESSION = "SESSION";

    private OrgAudit() {
    }
}
