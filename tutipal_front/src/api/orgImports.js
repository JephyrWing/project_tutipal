import { request } from './client'

/**
 * PT-136 CSV 가져오기 (/api/orgs/{orgId}/admin/imports). 이 브랜치에는 아직 서버가 없을 수 있다 (404 → 화면이 안내).
 * 가정한 계약:
 * - POST imports (multipart: file, kind = MEMBERS | COURSES) → 미리 보기 { batchId, kind, rows: [{ rowNumber, status, errors, ... }] }
 * - POST imports/{batchId}/commit → { issued: [{ displayName, externalId, orgRole, code, expiresAt }] } (코드는 이때 한 번만)
 */
export function orgImports(orgId) {
  const base = `/api/orgs/${encodeURIComponent(String(orgId))}/admin/imports`
  return {
    preview(kind, file) {
      const form = new FormData()
      form.append('kind', kind)
      form.append('file', file)
      return request(base, { method: 'POST', body: form })
    },
    commit: (batchId) => request(`${base}/${encodeURIComponent(String(batchId))}/commit`, { method: 'POST' }),
  }
}
