import { request } from './client'

/**
 * PT-135 출석 (GET /api/sessions/{id}/attendance). 그 수업의 선생님만 볼 수 있다 (학생 403, 참가자 아님 404).
 * 응답: { sessionId, startedAt, endedAt, lateAfterMinutes, students: [{ userId, name, status, dwellMinutes, ... }] }
 */
export const attendance = {
  roster: (sessionId, signal) => request(`/api/sessions/${encodeURIComponent(String(sessionId))}/attendance`, { signal }),
}
