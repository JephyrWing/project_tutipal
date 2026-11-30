package com.my.tutipal_back.sessions.entity;

/**
 * PT-134 수업 상태. 개인 수업은 OPEN 으로 시작한다. 기관 회차는 SCHEDULED 로 미리 만들어져 시작 N분 전에 OPEN 이 된다.
 * 종료 여부의 기준은 study_sessions.ended_at 이다 (ENDED · CANCELLED 는 둘 다 ended_at 이 있다).
 */
public enum SessionStatus {
    SCHEDULED, OPEN, ENDED, CANCELLED
}
