import { useEffect, useState } from 'react'
import { downloadCsv } from '../../utils/csvExport'

export const ROLE_LABEL = { ORG_ADMIN: '기관 관리자', ORG_TEACHER: '선생님', ORG_STUDENT: '학생' }
export const MEMBER_STATUS_LABEL = { INVITED: '연결 전', ACTIVE: '연결됨', REMOVED: '제외됨' }
const STATUS = {
  SCHEDULED: ['예정', 'badge-gray'],
  OPEN: ['진행 중', 'badge-live'],
  ENDED: ['종료', 'badge-warn'],
  CANCELLED: ['취소', 'badge-bad'],
}

export const showTime = (iso) => (iso ? new Date(iso).toLocaleString('ko-KR') : '-')

/** 회차 수업 상태 배지 (SCHEDULED/OPEN/ENDED/CANCELLED) */
export function StatusBadge({ status }) {
  const [label, tone] = STATUS[status] ?? [status ?? '-', 'badge-gray']
  return <span className={`badge ${tone}`}>{label}</span>
}

/**
 * GET 하나를 불러와 { data } | { error, status } 로. deps 가 바뀌면 다시 부른다.
 * keep = true 면 다시 부르는 동안 이전 결과를 그대로 둔다 (열어 둔 상세 화면이 잠깐 사라지지 않게).
 */
export function useLoad(load, deps, { keep = false } = {}) {
  const [state, setState] = useState(null)
  useEffect(() => {
    const control = new AbortController()
    if (!keep) setState(null)
    load(control.signal).then(
      (data) => { if (!control.signal.aborted) setState({ data }) },
      (error) => {
        if (!control.signal.aborted) setState({ error: error.message, status: error.status ?? null })
      },
    )
    return () => control.abort()
  }, deps)
  return state
}

async function copyText(text) {
  try {
    await navigator.clipboard.writeText(text)
    return true
  } catch {
    return false
  }
}

const codeRows = (issued) => [
  ['기관', '이름', '역할', '기관 번호', '연결 코드', '만료 시각'],
  ...issued.map((row) => [row.orgName ?? '', row.displayName, ROLE_LABEL[row.orgRole] ?? row.orgRole ?? '',
    row.externalId ?? '', row.code, row.expiresAt ?? '']),
]

/**
 * 한 번만 보이는 연결 코드. 서버에는 해시만 남으므로 닫으면 다시 볼 수 없고, 재발급만 된다.
 * issued: [{ memberId?, orgName?, displayName, orgRole, externalId, code, expiresAt }]
 */
export function ClaimCodeReveal({ issued, onClose, filename = 'tutipal-claim-codes.csv' }) {
  const [copied, setCopied] = useState('')
  if (!issued?.length) return null
  const withOrg = issued.some((row) => row.orgName)
  async function copy(row) {
    setCopied((await copyText(row.code)) ? row.code : '')
  }
  return (
    <section className="card session-body org-codes" aria-label="연결 코드" role="region">
      <h3>연결 코드 (지금 한 번만 보여요)</h3>
      <p className="muted small">창을 닫으면 다시 볼 수 없어요. 복사하거나 CSV 로 내려받아 본인에게만 전달해 주세요.</p>
      <table className="table">
        <thead><tr>{withOrg && <th>기관</th>}<th>이름</th><th>역할</th><th>연결 코드</th><th>만료</th><th>복사</th></tr></thead>
        <tbody>
          {issued.map((row) => (
            <tr key={row.memberId ?? `${row.displayName}:${row.code}`}>
              {withOrg && <td>{row.orgName}</td>}
              <td>{row.displayName}</td>
              <td>{ROLE_LABEL[row.orgRole] ?? row.orgRole ?? '-'}</td>
              <td><code className="org-code" aria-label={`${row.displayName} 연결 코드`}>{row.code}</code></td>
              <td>{showTime(row.expiresAt)}</td>
              <td><button type="button" className="btn btn-sm" aria-label={`${row.displayName} 코드 복사`}
                onClick={() => void copy(row)}>{copied === row.code ? '복사됨' : '복사'}</button></td>
            </tr>
          ))}
        </tbody>
      </table>
      <div className="row-gap">
        <button type="button" className="btn" onClick={() => downloadCsv(filename, codeRows(issued))}>CSV 내려받기</button>
        <button type="button" className="btn" onClick={onClose}>확인했어요 (닫기)</button>
      </div>
    </section>
  )
}

/** 실패 메시지 (status 가 있으면 함께) */
export function ErrorText({ error }) {
  if (!error) return null
  return <p className="error-text" role="alert">{typeof error === 'string' ? error : error.message}</p>
}
