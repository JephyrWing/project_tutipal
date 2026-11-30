import { useState } from 'react'
import { Link } from 'react-router-dom'
import { formatRetryTime } from '../api/client'
import { myOrgs } from '../api/orgs'
import { formatClaimCode, isCompleteClaimCode } from '../utils/claimCode'
import { useRetryLock } from '../utils/useRetryLock'
import { ErrorText, ROLE_LABEL, showTime, StatusBadge, useLoad } from './org/orgShared'

/** PT-137 사용자: 기관 연결 코드 입력, 내 기관 · 다가오는 기관 수업 (OPEN 이면 입장) */
export default function MyOrgsPage() {
  const [refresh, setRefresh] = useState(0)
  const mine = useLoad((signal) => myOrgs.me(signal), [refresh])

  return (
    <div className="page org-page">
      <ClaimForm onClaimed={() => setRefresh((n) => n + 1)} />
      {!mine && <p role="status">내 기관을 불러오는 중이에요.</p>}
      <ErrorText error={mine?.error} />
      {mine?.data && <>
        <section className="card session-body" aria-label="내 기관">
          <h2>내 기관</h2>
          {mine.data.orgs.length ? (
            <ul className="org-list">
              {mine.data.orgs.map((org) => (
                <li key={org.orgId}>
                  <span><strong>{org.name}</strong> <span className="muted small">{org.roles.map((role) => ROLE_LABEL[role] ?? role).join(' · ')}</span></span>
                  {org.roles.includes('ORG_ADMIN') && (
                    <span className="row-gap">
                      {org.alertCount > 0 && <span className="badge badge-bad">경고 {org.alertCount}</span>}
                      <Link className="btn btn-sm" to={`/orgs/${org.orgId}/admin`} aria-label={`${org.name} 기관 관리`}>기관 관리</Link>
                    </span>
                  )}
                </li>
              ))}
            </ul>
          ) : <p className="muted">아직 연결된 기관이 없어요. 기관에서 받은 연결 코드를 위에 입력해 주세요.</p>}
        </section>
        <section className="card session-body" aria-label="내 기관 수업">
          <h2>내 기관 수업</h2>
          {mine.data.upcoming.length ? (
            <table className="table">
              <thead><tr><th>수업</th><th>시작</th><th>상태</th><th>역할</th><th></th></tr></thead>
              <tbody>
                {mine.data.upcoming.map((room) => (
                  <tr key={room.sessionId}>
                    <td>{room.title}</td>
                    <td>{showTime(room.scheduledAt)}</td>
                    <td><StatusBadge status={room.status} /></td>
                    <td>{room.myRole === 'TEACHER' ? '선생님' : '학생'}</td>
                    <td>{room.status === 'OPEN' ? (
                      <Link className="btn btn-sm btn-primary" to={`/sessions/${room.sessionId}`}
                        aria-label={`${room.title} 입장`}>입장</Link>
                    ) : <span className="muted small">{showTime(room.scheduledAt)}에 열려요</span>}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          ) : <p className="muted">다가오는 기관 수업이 없어요.</p>}
          <button type="button" className="btn btn-sm" onClick={() => setRefresh((n) => n + 1)}>새로고침</button>
        </section>
      </>}
    </div>
  )
}

function ClaimForm({ onClaimed }) {
  const [code, setCode] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [done, setDone] = useState(null)
  const [lock, lockFor] = useRetryLock()
  const complete = isCompleteClaimCode(code)

  async function submit(event) {
    event.preventDefault()
    if (!complete || busy || lock) return
    setBusy(true)
    setError('')
    setDone(null)
    try {
      const result = await myOrgs.claim(code)
      setCode('')
      setDone(result)
      onClaimed()
    } catch (failure) {
      if (failure.status === 429 && failure.retryAt) lockFor(failure)
      else if (failure.status === 404) setError('코드를 확인해 주세요. 잘못되었거나 기간이 지난 코드예요.')
      else setError(failure instanceof Error ? failure.message : '연결하지 못했어요')
    } finally {
      setBusy(false)
    }
  }

  return (
    <form className="card session-body org-claim" aria-label="기관 코드 입력" onSubmit={(event) => void submit(event)}>
      <h1>기관 코드 입력</h1>
      <p className="muted">학교 · 학원에서 받은 연결 코드를 입력하면 기관 명단과 내 계정이 연결돼요.</p>
      <input className="code-input org-code-input" value={code} placeholder="XXXX-XXXX-XXXX" aria-label="기관 연결 코드"
        autoComplete="off" disabled={busy} onChange={(event) => setCode(formatClaimCode(event.target.value))} />
      <button type="submit" className="btn btn-primary btn-lg" disabled={!complete || busy || Boolean(lock)}>
        {busy ? '연결하는 중…' : '연결하기'}
      </button>
      {lock && (
        <p className="error-text" role="alert">
          시도 횟수를 초과했어요. {formatRetryTime(lock.retryAt)}부터 다시 시도할 수 있어요.
        </p>
      )}
      {!lock && error && <p className="error-text" role="alert">{error}</p>}
      {done && (
        <p role="status">
          {done.orgName}에 {ROLE_LABEL[done.orgRole] ?? done.orgRole}({done.displayName})(으)로 연결했어요.
        </p>
      )}
    </form>
  )
}
