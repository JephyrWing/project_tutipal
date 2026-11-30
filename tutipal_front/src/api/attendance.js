import { request } from './client'

/**
 * PT-135 출석 (AttendanceController). 접속 = 세션 알림 구독(라이브 접속 표시와 같은 신호).
 *
 * @typedef {'PRESENT' | 'LATE' | 'ABSENT'} AttendanceStatus
 * @typedef {{
 *   userId: number, name: string, status: AttendanceStatus, firstJoinedAt: string | null,
 *   lastLeftAt: string | null, dwellMinutes: number, inClass: boolean, participant: boolean
 * }} Attendee
 * @typedef {{ sessionId: number, startedAt: string, endedAt: string | null, lateAfterMinutes: number, students: Attendee[] }} SessionAttendance
 * @typedef {{
 *   sessionId: number, title: string, startedAt: string, endedAt: string | null, status: AttendanceStatus,
 *   firstJoinedAt: string | null, dwellMinutes: number
 * }} MyAttendance
 */

export const ATTENDANCE_LABELS = { PRESENT: '출석', LATE: '지각', ABSENT: '결석' }

export const attendance = {
  /** 선생님만 (학생 403, 참가자 아님 404, 보관 기간 지난 수업 410) @returns {Promise<SessionAttendance>} */
  session: (sessionId) => request(`/api/sessions/${sessionId}/attendance`),
  /** 내 출석 기록, 최근 수업부터 최대 100개 @returns {Promise<MyAttendance[]>} */
  mine: () => request('/api/users/me/attendance'),
}
