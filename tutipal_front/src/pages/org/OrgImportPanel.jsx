import { useMemo, useState } from 'react'
import { orgImports } from '../../api/orgImports'
import { downloadBlob } from '../../utils/csvExport'
import { ClaimCodeReveal, ErrorText, showTime, useLoad } from './orgShared'

const KINDS = { MEMBERS: '명단 (선생님 · 학생)', COURSES: '강좌' }
const MAX_BYTES = 2 * 1024 * 1024
const ACTION = {
  CREATE: ['새로 추가', 'badge-ok'],
  UPDATE: ['갱신', 'badge-warn'],
  SKIP_UNCHANGED: ['변경 없음', 'badge-gray'],
  ERROR: ['오류', 'badge-bad'],
}
const BATCH_STATUS = { PREVIEW: '미리 보기', COMMITTED: '반영됨', EXPIRED: '만료됨' }

function ActionBadge({ action }) {
  const [label, tone] = ACTION[action] ?? [action, 'badge-gray']
  return <span className={`badge ${tone}`}>{label}</span>
}

const countsText = (counts) =>
  `추가 ${counts.create} · 갱신 ${counts.update} · 변경 없음 ${counts.skipUnchanged} · 오류 ${counts.error}`

/** PT-136 CSV 가져오기: 양식 → 올리기 → 미리 보기(줄별 오류) → 확정 → 새 연결 코드 (한 번만) · 강좌 결과 */
export default function OrgImportPanel({ orgId, onImported }) {
  const api = useMemo(() => orgImports(orgId), [orgId])
  const [kind, setKind] = useState('MEMBERS')
  const [file, setFile] = useState(null)
  const [fileKey, setFileKey] = useState(0)
  const [batch, setBatch] = useState(null)
  // 확정으로 받은 연결 코드는 사용자가 닫을 때까지 쌓아 둔다 (다음 가져오기 · 실패가 지우지 않게).
  const [issued, setIssued] = useState([])
  const [codeFiles, setCodeFiles] = useState([])
  const [courseResults, setCourseResults] = useState(null)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState(null)
  const [notice, setNotice] = useState('')
  const [refresh, setRefresh] = useState(0)
  const recent = useLoad((signal) => api.recent(signal), [api, refresh])

  async function run(action) {
    if (busy) return
    setBusy(true)
    setError(null)
    setNotice('')
    try {
      await action()
    } catch (failure) {
      setError(failure)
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
    void run(async () => {
      setBatch(await api.preview(kind, file))
      setCourseResults(null)
      setRefresh((n) => n + 1)
    })
  }

  function commit() {
    if (!batch?.committable) return
    void run(async () => {
      const result = await api.commit(batch.id)
      const codes = (result.claimCodes ?? []).map((row) => ({
        memberId: row.memberId, externalId: row.externalId, displayName: row.displayName, orgRole: row.orgRole,
        code: row.claimCode, expiresAt: row.expiresAt,
      }))
      setBatch(result.batch)
      setFile(null)
      setFileKey((n) => n + 1)
      setIssued((list) => [...list.filter((row) => !codes.some((code) => code.memberId === row.memberId)), ...codes])
      if (result.claimCodesCsv) {
        setCodeFiles((list) => [...list, { batchId: result.batch.id, csv: result.claimCodesCsv }])
      }
      setCourseResults(result.courses?.length ? result.courses : null)
      setNotice(codes.length ? `가져오기를 마쳤어요. 새 연결 코드 ${codes.length}개를 지금 저장해 주세요.` : '가져오기를 마쳤어요.')
      setRefresh((n) => n + 1)
      onImported?.()
    })
  }

  function openBatch(id) {
    void run(async () => {
      setBatch(await api.get(id))
      setCourseResults(null)
    })
  }

  function template() {
    void run(async () => downloadBlob(`tutipal-${kind.toLowerCase()}-template.csv`, await api.template(kind)))
  }

  return (
    <div className="org-panel">
      <form className="org-form" aria-label="CSV 올리기" onSubmit={upload}>
        <label>가져올 내용
          <select className="input" value={kind} disabled={busy}
            onChange={(event) => { setKind(event.target.value); setBatch(null) }}>
            {Object.entries(KINDS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
          </select>
        </label>
        <label>CSV 파일
          <input key={fileKey} className="input" type="file" accept=".csv,text/csv" disabled={busy}
            onChange={(event) => { setFile(event.target.files?.[0] ?? null); setBatch(null) }} />
        </label>
        <div className="row-gap">
          <button type="submit" className="btn btn-primary" disabled={busy || !file}>미리 보기</button>
          <button type="button" className="btn" disabled={busy} onClick={template}>빈 양식 내려받기</button>
        </div>
      </form>
      {notice && <p role="status">{notice}</p>}
      <ErrorText error={error} />
      <ClaimCodeReveal issued={issued} filename={`org-${orgId}-import-codes.csv`}
        onClose={() => { setIssued([]); setCodeFiles([]) }} />
      {codeFiles.length > 0 && (
        <div className="row-gap">
          {codeFiles.map((item) => (
            <button key={item.batchId} type="button" className="btn btn-sm"
              onClick={() => downloadBlob(`org-${orgId}-import-${item.batchId}-codes.csv`, item.csv)}>
              가져오기 #{item.batchId} 코드 CSV (서버 양식)
            </button>
          ))}
        </div>
      )}
      {batch && <BatchView batch={batch} busy={busy} onCommit={commit} onClose={() => setBatch(null)} />}
      {courseResults && (
        <div className="org-subsection" aria-label="강좌 반영 결과">
          <h3>강좌 반영 결과</h3>
          <table className="table">
            <thead><tr><th>줄</th><th>강좌 번호</th><th>결과</th><th>추가된 학생</th><th>만든 회차</th><th>메모</th></tr></thead>
            <tbody>
              {courseResults.map((row) => (
                <tr key={row.rowNumber}>
                  <td>{row.rowNumber}</td>
                  <td>{row.externalId ?? `#${row.courseId}`}</td>
                  <td><ActionBadge action={row.action} /></td>
                  <td>{row.studentsAdded}</td>
                  <td>{row.occurrencesCreated}</td>
                  <td>{row.note ?? '-'}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      <div className="org-subsection" aria-label="최근 가져오기">
        <h3>최근 가져오기</h3>
        <ErrorText error={recent?.error} />
        {recent?.data && (recent.data.length ? (
          <table className="table">
            <thead><tr><th>파일</th><th>종류</th><th>상태</th><th>줄</th><th>만든 시각</th><th></th></tr></thead>
            <tbody>
              {recent.data.map((row) => (
                <tr key={row.id}>
                  <td>{row.fileName}</td>
                  <td>{KINDS[row.kind] ?? row.kind}</td>
                  <td>{BATCH_STATUS[row.status] ?? row.status}</td>
                  <td>{row.totalRows} <span className="muted small">({countsText(row.counts)})</span></td>
                  <td>{showTime(row.createdAt)}</td>
                  <td><button type="button" className="btn btn-sm" disabled={busy} onClick={() => openBatch(row.id)}
                    aria-label={`가져오기 #${row.id} 열기`}>열기</button></td>
                </tr>
              ))}
            </tbody>
          </table>
        ) : <p className="muted">아직 가져온 파일이 없어요.</p>)}
      </div>
    </div>
  )
}

function BatchView({ batch, busy, onCommit, onClose }) {
  return (
    <div className="org-subsection" aria-label="가져오기 미리 보기">
      <h3>
        {batch.fileName} · {BATCH_STATUS[batch.status] ?? batch.status}
        {batch.counts.error > 0 && <span className="badge badge-bad">오류 {batch.counts.error}줄</span>}
      </h3>
      <p className="muted small">
        {KINDS[batch.kind] ?? batch.kind} · {batch.totalRows}줄 · {countsText(batch.counts)}
        {batch.status === 'PREVIEW' && ` · ${showTime(batch.expiresAt)}까지 확정할 수 있어요`}
        {batch.committedAt && ` · ${showTime(batch.committedAt)} 반영`}
      </p>
      {batch.rows.length ? (
        <table className="table">
          <thead><tr><th>줄</th><th>기관 번호</th><th>이름 · 강좌</th><th>처리</th><th>내용 · 오류</th></tr></thead>
          <tbody>
            {batch.rows.map((row) => (
              <tr key={row.rowNumber} className={row.action === 'ERROR' ? 'org-row-error' : undefined}>
                <td>{row.rowNumber}</td>
                <td>{row.externalId ?? '-'}</td>
                <td>{row.label ?? '-'}</td>
                <td><ActionBadge action={row.action} /></td>
                <td>{row.message ?? '-'}</td>
              </tr>
            ))}
          </tbody>
        </table>
      ) : <p className="muted">파일에 가져올 줄이 없어요.</p>}
      {batch.status === 'PREVIEW' && batch.counts.error > 0 && (
        <p className="muted small">오류가 있는 줄을 고친 뒤 파일을 다시 올려 주세요.</p>
      )}
      {batch.status === 'EXPIRED' && <p className="muted small">미리 보기 기간이 지났어요. 파일을 다시 올려 주세요.</p>}
      <div className="row-gap">
        {batch.status === 'PREVIEW' && (
          <button type="button" className="btn btn-primary" disabled={busy || !batch.committable}
            onClick={onCommit}>가져오기 확정</button>
        )}
        <button type="button" className="btn" disabled={busy} onClick={onClose}>닫기</button>
      </div>
    </div>
  )
}
