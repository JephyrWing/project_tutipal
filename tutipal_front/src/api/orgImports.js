import { request, toApiError } from './client'

/**
 * PT-136 CSV 가져오기 (OrgImportController, /api/orgs/{orgId}/admin/imports).
 * 오류는 400(파일 · 형식) / 413(너무 큼) / 404 / 409(만료 · 이미 반영 · 오류 줄 있음), 본문 {status, message}.
 *
 * @typedef {'MEMBERS' | 'COURSES'} ImportKind
 * @typedef {'CREATE' | 'UPDATE' | 'SKIP_UNCHANGED' | 'ERROR'} ImportAction
 * @typedef {{ create: number, update: number, skipUnchanged: number, error: number }} ImportCounts
 * @typedef {{ rowNumber: number, externalId: string | null, label: string | null, action: ImportAction, message: string | null }} ImportRow
 * @typedef {{
 *   id: number, kind: ImportKind, status: 'PREVIEW' | 'COMMITTED' | 'EXPIRED', fileName: string, createdAt: string,
 *   expiresAt: string, committedAt: string | null, totalRows: number, counts: ImportCounts
 * }} ImportBatchSummary
 * @typedef {ImportBatchSummary & { committable: boolean, rows: ImportRow[] }} ImportBatch
 * @typedef {{
 *   batch: ImportBatch,
 *   claimCodes: { memberId: number, externalId: string | null, displayName: string, orgRole: string, claimCode: string, expiresAt: string }[],
 *   claimCodesCsv: string | null,
 *   courses: { rowNumber: number, externalId: string | null, courseId: number, action: ImportAction, studentsAdded: number, occurrencesCreated: number, note: string | null }[]
 * }} CommitResult
 */
export function orgImports(orgId) {
  const base = `/api/orgs/${encodeURIComponent(String(orgId))}/admin/imports`
  return {
    /** 미리 보기만 만든다 (201) @returns {Promise<ImportBatch>} */
    preview(kind, file) {
      const form = new FormData()
      form.append('kind', kind)
      form.append('file', file)
      return request(base, { method: 'POST', body: form })
    },
    /** 최근 20개 @returns {Promise<ImportBatchSummary[]>} */
    recent: (signal) => request(base, { signal }),
    /** @returns {Promise<ImportBatch>} */
    get: (batchId, signal) => request(`${base}/${encodeURIComponent(String(batchId))}`, { signal }),
    /** 오류 줄이 없을 때 한 번만. 새 연결 코드는 이 응답에서만 보인다. @returns {Promise<CommitResult>} */
    commit: (batchId) => request(`${base}/${encodeURIComponent(String(batchId))}/commit`, { method: 'POST' }),
    /** 빈 양식 CSV (UTF-8 BOM + 머리글) 를 Blob 으로 */
    async template(kind) {
      const response = await fetch(`${base}/template?kind=${encodeURIComponent(kind)}`)
      if (!response.ok) throw await toApiError(response)
      return response.blob()
    },
  }
}
