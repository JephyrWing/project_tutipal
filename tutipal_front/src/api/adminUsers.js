import { request } from './client'

const json = (body) => ({
  method: 'PUT',
  headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify(body),
})

/** PT-104 · PT-121 관리자 사용자 관리 (/api/admin/users). */
export const adminUsers = {
  list(query, before, signal) {
    const params = new URLSearchParams()
    if (query) params.set('q', query)
    if (before !== null) params.set('before', String(before))
    const search = params.toString()
    return request(`/api/admin/users${search ? `?${search}` : ''}`, { signal })
  },
  history: (id, signal) => request(`/api/admin/users/${id}/history`, { signal }),
  /** until: ISO-8601 시각 문자열 또는 null(해제할 때까지). */
  setSuspension: (id, suspended, version, reason, until = null) =>
    request(`/api/admin/users/${id}/suspension`, json({ suspended, version, reason, until })),
  setRole: (id, role, version, reason) => request(`/api/admin/users/${id}/role`, json({ role, version, reason })),
}
