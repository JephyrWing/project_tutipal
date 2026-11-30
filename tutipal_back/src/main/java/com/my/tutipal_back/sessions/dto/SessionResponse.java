package com.my.tutipal_back.sessions.dto;

import java.time.Instant;

import com.my.tutipal_back.sessions.entity.SessionRole;
import com.my.tutipal_back.sessions.entity.SessionStatus;
import com.my.tutipal_back.sessions.entity.StudySession;

/** 세션 정보 + 내 역할. topic 은 과목 이름. */
public record SessionResponse(
        Long id,
        String title,
        String topic,
        String inviteCode,
        SessionRole myRole,
        int difficulty,
        boolean hideAnswers,
        boolean preferMaterials,
        long participantCount,
        boolean ended,
        /** 내가 즐겨찾기한 방 (홈 목록에서 맨 위) */
        boolean pinned,
        /** 수업 AI 대화 보관 일수 (수업 종료 뒤 0..90일). 학생도 자기 대화가 언제 지워지는지 알 수 있게 모두에게 보낸다 */
        Integer aiRetentionDays,
        /** PT-134 SCHEDULED · OPEN · ENDED · CANCELLED */
        SessionStatus status,
        /** PT-134 기관 수업이면 기관 · 강좌 id 와 예정 시각 (개인 수업은 null) */
        Long orgId,
        Long courseId,
        Instant scheduledAt,
        Instant scheduledEndAt) {

    /** 기관 수업은 초대 코드로 참가할 수 없으므로 코드를 보내지 않는다 (null). */
    public static SessionResponse of(StudySession s, SessionRole myRole, long participantCount) {
        return new SessionResponse(s.getId(), s.getTitle(), s.getTopic(),
                s.isOrgSession() ? null : s.getInviteCode(), myRole, s.getDifficulty(), s.isHideAnswers(),
                s.isPreferMaterials(), participantCount, s.isEnded(), false, s.getAiRetentionDays(), s.getStatus(),
                s.getOrgId(), s.getCourseId(), s.getScheduledAt(), s.getScheduledEndAt());
    }

    public SessionResponse withPinned(boolean pinned) {
        return new SessionResponse(id, title, topic, inviteCode, myRole, difficulty, hideAnswers, preferMaterials,
                participantCount, ended, pinned, aiRetentionDays, status, orgId, courseId, scheduledAt,
                scheduledEndAt);
    }
}
