import { useMemo, useState } from 'react'
import { orgImports } from '../../api/orgImports'
import { ClaimCodeReveal, ErrorText } from './orgShared'

const KINDS = { MEMBERS: '명단 (선생님 · 학생)', COURSES: '강좌' }
const MAX_BYTES = 2 * 1024 * 1024
const ROW_STATUS = { OK: '정상', VALID: '정상', NEW: '새로 추가', CREATE: '새로 추가', UPDATE: '갱신', SKIP: '건너뜀', DUPLICATE: '중복', ERROR: '오류', INVALID: '오류' }
const HIDDEN_KEYS = new Set(['rowNumber', 'row', 'line', 'status', 'errors', 'error', 'message'])

const isErrorRow = (row) => ['ERROR', 'INVALID'].includes(String(row.status ?? '').toUpperCase()) || errorsOf(row).length > 0
function errorsOf(row) {
  const raw = row.errors ?? row.error ?? []
  const list = Array.isArray(raw) ? raw : [raw]
  return list.filter(Boolean).map((item) => (typeof item === 'string' ? item : item.message ?? JSON.stringify(item)))
}
/** 미리 보기 행의 나머지 칸 (이름 · 역할 · 강좌 등). 서버가 values/data 로 감싸 보내도 읽는다. */
function fieldsOf(row) {
  const source = row.values ?? row.data ?? row.fields ?? row
  return Object.entries(source).filter(([key, value]) => !HIDDEN_KEYS.has(key) && value !== null
    && typeof value !== 'object')
}
const rowsOf = (preview) => preview?.rows ?? preview?.items ?? []
const issuedOf = (result) => result?.issued ?? result?.claimCodes ?? result?.codes ?? []

/** PT-136 CSV 가져오기: 올리기 → 미리 보기(행별 오류) → 확정 → 새로 만든 연결 코드 (한 번만) */
export default function OrgImportPanel({ orgId }) {
  const api = useMemo(() => orgImports(orgId), [orgId])
  const [kind, setKind] = useState('MEMBERS')
  const [file, setFile] = useState(null)
  const [preview, setPreview] = useState(null)
  // 확정으로 받은 연결 코드는 사용자가 닫을 때까지 쌓아 둔다 (다음 가져오기 · 실패가 지우지 않게).
  const [issued, setIssued] = useState([])
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState(null)
  const [notice, setNotice] = useState('')
  const [unavailable, setUnavailable] = useState(false)
  const rows = rowsOf(preview)
  const errorCount = rows.filter(isErrorRow).length

  async function run(action) {
    if (busy) return
    setBusy(true)
    setError(null)
    setNotice('')
    try {
      await action()
    } catch (failure) {
      if (failure.status === 404 && !preview) setUnavailable(true)
      else setError(failure)
    } finally {
      setBusy(false)
    }
  }

  function upload(event) {
    event.preventDefault()
    if (!file) return
    if (file.size > MAX_BYTES) {
      setError('파일이 너무 커요 (2MB 까지).')
      return
    }
    void run(async () => setPreview(await api.preview(kind, file)))
  }

  function commit() {
    const batchId = preview?.batchId ?? preview?.id
    if (batchId === undefined || batchId === null) return
    void run(async () => {
      const result = await api.commit(batchId)
      const codes = issuedOf(result)
      setPreview(null)
      setFile(null)
      setIssued((list) => [...list, ...codes])
      setNotice(codes.length ? `가져오기를 마쳤어요. 새 연결 코드 ${codes.length}개를 지금 저장해 주세요.` : '가져오기를 마쳤어요.')
    })
  }

  if (unavailable) {
    return (
      <div className="org-panel">
        <p className="muted" role="status">CSV 가져오기는 아직 이 서버에서 쓸 수 없어요. 명단 탭에서 한 명씩 추가해 주세요.</p>
        <button type="button" className="btn btn-sm" onClick={() => setUnavailable(false)}>다시 시도</button>
      </div>
    )
  }

  return (
    <div className="org-panel">
      <form className="org-form" aria-label="CSV 올리기" onSubmit={upload}>
        <label>가져올 내용
          <select className="input" value={kind} disabled={busy}
            onChange={(event) => { setKind(event.target.value); setPreview(null) }}>
            {Object.entries(KINDS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
          </select>
        </label>
        <label>CSV 파일
          <input className="input" type="file" accept=".csv,text/csv" disabled={busy}
            onChange={(event) => { setFile(event.target.files?.[0] ?? null); setPreview(null) }} />
        </label>
        <button type="submit" className="btn btn-primary" disabled={busy || !file}>미리 보기</button>
      </form>
      {notice && <p role="status">{notice}</p>}
      <ErrorText error={error} />
      {preview && (
        <div className="org-subsection" aria-label="가져오기 미리 보기">
          <h3>미리 보기 · {rows.length}행{errorCount > 0 && <span className="badge badge-bad">오류 {errorCount}행</span>}</h3>
          {rows.length ? (
            <table className="table">
              <thead><tr><th>행</th><th>상태</th><th>내용</th><th>오류</th></tr></thead>
              <tbody>
                {rows.map((row, index) => (
                  <tr key={row.rowNumber ?? row.row ?? row.line ?? index} className={isErrorRow(row) ? 'org-row-error' : undefined}>
                    <td>{row.rowNumber ?? row.row ?? row.line ?? index + 1}</td>
                    <td>{ROW_STATUS[String(row.status ?? '').toUpperCase()] ?? row.status ?? '-'}</td>
                    <td>{fieldsOf(row).map(([key, value]) => `${key}: ${value}`).join(' · ') || '-'}</td>
                    <td>{errorsOf(row).join(', ') || '-'}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          ) : <p className="muted">파일에 가져올 행이 없어요.</p>}
          {errorCount > 0 && <p className="muted small">오류가 있는 행은 고친 뒤 다시 올려 주세요.</p>}
          <div className="row-gap">
            <button type="button" className="btn btn-primary" disabled={busy || !rows.length || errorCount > 0}
              onClick={commit}>가져오기 확정</button>
            <button type="button" className="btn" disabled={busy} onClick={() => setPreview(null)}>취소</button>
          </div>
        </div>
      )}
      <ClaimCodeReveal issued={issued} onClose={() => setIssued([])} filename={`org-${orgId}-import-codes.csv`} />
    </div>
  )
}
