import { request } from './client'

const send = (method, body) => ({
  method,
  headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify(body ?? {}),
})
const id = (value) => encodeURIComponent(String(value))

/** PT-134 시스템 관리자 (/api/admin/orgs, ADMIN 만) */
export const systemOrgs = {
  list: (signal) => request('/api/admin/orgs', { signal }),
  create: (name, timeZone) => request('/api/admin/orgs', send('POST', { name, timeZone: timeZone || null })),
  admins: (orgId, signal) => request(`/api/admin/orgs/${id(orgId)}/admins`, { signal }),
  /** target: { userId } 또는 { displayName } (INVITED + 연결 코드) */
  appoint: (orgId, target) => request(`/api/admin/orgs/${id(orgId)}/admins`, send('POST', target)),
  revoke: (orgId, memberId) => request(`/api/admin/orgs/${id(orgId)}/admins/${id(memberId)}`, { method: 'DELETE' }),
}

/** PT-134 기관 관리자 (/api/orgs/{orgId}/admin, ORG_ADMIN 만) */
export function orgAdmin(orgId) {
  const base = `/api/orgs/${id(orgId)}/admin`
  const course = (courseId) => `${base}/courses/${id(courseId)}`
  return {
    members({ role, status } = {}, signal) {
      const params = new URLSearchParams()
      if (role) params.set('role', role)
      if (status) params.set('status', status)
      const query = params.toString()
      return request(`${base}/members${query ? `?${query}` : ''}`, { signal })
    },
    invite: (member) => request(`${base}/members`, send('POST', member)),
    remove: (memberId) => request(`${base}/members/${id(memberId)}`, { method: 'DELETE' }),
    reissue: (memberId) => request(`${base}/members/${id(memberId)}/claim-code`, { method: 'POST' }),
    courses: (signal) => request(`${base}/courses`, { signal }),
    createCourse: (body) => request(`${base}/courses`, send('POST', body)),
    updateCourse: (courseId, body) => request(course(courseId), send('PUT', body)),
    archiveCourse: (courseId) => request(course(courseId), { method: 'DELETE' }),
    courseMembers: (courseId, signal) => request(`${course(courseId)}/members`, { signal }),
    addCourseMember: (courseId, memberId) => request(`${course(courseId)}/members`, send('POST', { memberId })),
    removeCourseMember: (courseId, memberId) =>
      request(`${course(courseId)}/members/${id(memberId)}`, { method: 'DELETE' }),
    occurrences: (courseId, signal) => request(`${course(courseId)}/occurrences`, { signal }),
    createOccurrence: (courseId, startsAt, endsAt) =>
      request(`${course(courseId)}/occurrences`, send('POST', { startsAt, endsAt: endsAt || null })),
    generate: (courseId, from, to) =>
      request(`${course(courseId)}/occurrences/generate`, send('POST', { from: from || null, to: to || null })),
    cancelOccurrence: (courseId, sessionId) =>
      request(`${course(courseId)}/occurrences/${id(sessionId)}`, { method: 'DELETE' }),
    /** PT-147 회차 하나의 출석 (학습 데이터 없음). 보관 기간 지남 410, held=false 면 진행되지 않은 회차 */
    occurrenceAttendance: (courseId, sessionId, signal) =>
      request(`${course(courseId)}/occurrences/${id(sessionId)}/attendance`, { signal }),
    /** PT-147 강좌 출석 개요 (from · to = 기관 시간대 날짜, 생략 가능) */
    courseAttendance(courseId, { from, to } = {}, signal) {
      const params = new URLSearchParams()
      if (from) params.set('from', from)
      if (to) params.set('to', to)
      const query = params.toString()
      return request(`${course(courseId)}/attendance${query ? `?${query}` : ''}`, { signal })
    },
    /** PT-146 담당 선생님이 없는 강좌 경고 ([] = 없음) */
    alerts: (signal) => request(`${base}/alerts`, { signal }),
    audit(before, signal) {
      const query = before === null || before === undefined ? '' : `?before=${id(before)}`
      return request(`${base}/audit${query}`, { signal })
    },
  }
}

/** PT-134 사용자: 연결 코드 쓰기 · 내 기관 */
export const myOrgs = {
  /** 틀린 · 만료 코드 404, 5번 틀리면 429 (Retry-After) */
  claim: (code) => request('/api/orgs/claim', send('POST', { code })),
  me: (signal) => request('/api/orgs/me', { signal }),
}
