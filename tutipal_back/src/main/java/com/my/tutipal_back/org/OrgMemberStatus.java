package com.my.tutipal_back.org;

/** PT-134 명단 상태: INVITED(계정 연결 전, 연결 코드 있음) → ACTIVE(연결됨) → REMOVED(기관에서 뺌). */
public enum OrgMemberStatus {
    INVITED, ACTIVE, REMOVED
}
