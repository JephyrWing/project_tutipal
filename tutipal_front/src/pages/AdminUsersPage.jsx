import { useEffect, useState } from 'react'
import { Navigate } from 'react-router-dom'
import { adminUsers } from '../api/adminUsers'
import { useAuth } from '../auth'

const showTime = (iso) => new Date(iso).toLocaleString('ko-KR')
const providers = { google: '구글', naver: '네이버', kakao: '카카오', dev: '개발용' }
const actions = {
  SUSPEND: '이용 정지',
  UNSUSPEND: '정지 해제',
  GRANT_ADMIN: '관리자 지정',
  REVOKE_ADMIN: '관리자 회수',
  BOOTSTRAP_ADMIN: '운영 지정',
}

/** PT-104 · PT-121: 전역 ADMIN 의 사용자 목록 · 이용 정지/해제 · 관리자 지정/회수 · 최근 조치 기록. */
export default function AdminUsersPage() {
  const { me } = useAuth()
  if (me?.role !== 'ADMIN') return <Navigate to="/" replace />
  return <UsersPanel myId={me.id} />
}

function status(user) {
  if (!user.suspended) return '이용 중'
  return user.suspendedUntil ? `정지 중 · ${showTime(user.suspendedUntil)}까지` : '정지 중 · 해제할 때까지'
}

function UsersPanel({ myId }) {
  const [draft, setDraft] = useState('')
  const [query, setQuery] = useState('')
  const [cursors, setCursors] = useState([null])
  const [result, setResult] = useState(null)
  const [selected, setSelected] = useState(null)
  const [refresh, setRefresh] = useState(0)
  const [notice, setNotice] = useState('')
  const cursor = cursors.at(-1)
  const requestKey = `${query}:${cursor}:${refresh}`
  const page = result?.key === requestKey ? result : null

  useEffect(() => {
    const load = new AbortController()
    adminUsers.list(query, cursor, load.signal).then(
      (data) => { if (!load.signal.aborted) setResult({ key: requestKey, data }) },
      (error) => { if (!load.signal.aborted) setResult({ key: requestKey, error: error.message }) },
    )
    return () => load.abort()
  }, [query, cursor, requestKey])

  function move(nextCursors) {
    setCursors(nextCursors)
    setSelected(null)
    setNotice('')
  }

  function refreshList() {
    setSelected(null)
    setRefresh((value) => value + 1)
  }

  function search(event) {
    event.preventDefault()
    setQuery(draft.trim())
    move([null])
  }

  return (
    <section className="card session-body">
      <h1>사용자 관리</h1>
      <form className="row-gap" role="search" onSubmit={search}>
        <label>이름 검색
          <input className="input" value={draft} maxLength={50} onChange={(event) => setDraft(event.target.value)} />
        </label>
        <button type="submit" className="btn">검색</button>
        <button type="button" className="btn" onClick={refreshList}>새로고침</button>
      </form>
      {notice && <p role="status">{notice}</p>}
      {!page && <p role="status">사용자를 불러오는 중이에요.</p>}
      {page?.error && <p className="error-text" role="alert">{page.error}</p>}
      {page?.data && (page.data.items.length ? (
        <table className="table">
          <thead><tr><th>사용자</th><th>로그인</th><th>역할</th><th>상태</th><th>관리</th></tr></thead>
          <tbody>
            {page.data.items.map((user) => (
              <tr key={user.id}>
                <td>{user.name} <span className="muted small">#{user.id}</span></td>
                <td>{providers[user.provider] ?? user.provider}</td>
                <td>{user.role === 'ADMIN' ? '관리자' : '일반'}</td>
                <td>{status(user)}</td>
                <td><button type="button" className="btn btn-sm" aria-label={`${user.name} 관리`}
                  onClick={() => setSelected(user)}>조치 및 기록</button></td>
              </tr>
            ))}
          </tbody>
        </table>
      ) : <p className="muted">표시할 사용자가 없어요.</p>)}
      {page?.data && (cursors.length > 1 || page.data.nextBefore !== null) && (
        <div className="row-gap" aria-label="사용자 페이지">
          <button type="button" className="btn" disabled={cursors.length === 1}
            onClick={() => move(cursors.slice(0, -1))}>이전</button>
          <button type="button" className="btn" disabled={page.data.nextBefore === null}
            onClick={() => move([...cursors, page.data.nextBefore])}>다음</button>
        </div>
      )}
      {selected && <UserAction key={selected.id} user={selected} self={selected.id === myId}
        onClose={() => setSelected(null)} onDone={(message) => { setNotice(message); refreshList() }}
        onRefresh={refreshList} />}
    </section>
  )
}

function UserAction({ user, self, onClose, onDone, onRefresh }) {
  const [reason, setReason] = useState('')
  const [until, setUntil] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState(null)
  const [history, setHistory] = useState(null)
  const ready = !busy && reason.trim().length > 0

  useEffect(() => {
    const load = new AbortController()
    adminUsers.history(user.id, load.signal).then(
      (list) => { if (!load.signal.aborted) setHistory({ list }) },
      (failure) => { if (!load.signal.aborted) setHistory({ error: failure.message }) },
    )
    return () => load.abort()
  }, [user.id])

  async function run(call, message) {
    if (!ready) return
    setBusy(true)
    setError(null)
    try {
      await call(reason.trim())
      onDone(message)
    } catch (failure) {
      setError(failure)
    } finally {
      setBusy(false)
    }
  }

  const suspend = () => {
    const end = until ? new Date(until) : null
    if (end && Number.isNaN(end.getTime())) {
      setError(new Error('정지 종료 시각을 다시 확인해 주세요'))
      return
    }
    return run((text) => adminUsers.setSuspension(user.id, true, user.version, text, end ? end.toISOString() : null),
      '이용을 정지했어요. 열려 있던 로그인과 실시간 연결도 끊었어요.')
  }
  const unsuspend = () => run((text) => adminUsers.setSuspension(user.id, false, user.version, text),
    '정지를 해제했어요.')
  const setRole = (role) => run((text) => adminUsers.setRole(user.id, role, user.version, text),
    role === 'ADMIN' ? '관리자로 지정했어요. 대상자는 다시 로그인하면 관리자 메뉴를 써요.' : '관리자 권한을 회수했어요.')

  return (
    <section className="card session-body" aria-label="사용자 조치">
      <h2>{user.name} <span className="muted small">#{user.id}</span></h2>
      <p>{user.role === 'ADMIN' ? '관리자' : '일반 사용자'} · {status(user)}</p>
      {user.suspended && user.suspensionReason && <p className="muted">정지 사유: {user.suspensionReason}</p>}
      <form className="notice-form" onSubmit={(event) => event.preventDefault()}>
        <label>조치 사유
          <input className="input" value={reason} onChange={(event) => setReason(event.target.value)}
            maxLength={300} required disabled={busy} />
        </label>
        {!user.suspended && user.role !== 'ADMIN' && !self && (
          <label>정지 종료 시각 (비우면 해제할 때까지)
            <input className="input" type="datetime-local" value={until} disabled={busy}
              onChange={(event) => setUntil(event.target.value)} />
          </label>
        )}
        <div className="row-gap">
          {!user.suspended && user.role !== 'ADMIN' && !self && (
            <button type="button" className="btn btn-primary" disabled={!ready} onClick={() => void suspend()}>이용 정지</button>
          )}
          {user.suspended && (
            <button type="button" className="btn btn-primary" disabled={!ready} onClick={() => void unsuspend()}>정지 해제</button>
          )}
          {user.role !== 'ADMIN' && !user.suspended && (
            <button type="button" className="btn" disabled={!ready} onClick={() => void setRole('ADMIN')}>관리자로 지정</button>
          )}
          {user.role === 'ADMIN' && (
            <button type="button" className="btn" disabled={!ready} onClick={() => void setRole('USER')}>
              {self ? '내 관리자 권한 회수' : '관리자 권한 회수'}
            </button>
          )}
          <button type="button" className="btn" disabled={busy} onClick={onClose}>닫기</button>
        </div>
      </form>
      {self && user.role === 'ADMIN' && <p className="muted small">내 권한을 회수하면 바로 로그아웃돼요. 마지막 관리자는 회수할 수 없어요.</p>}
      {error && <div>
        <p role="alert" className="error-text">{error.message}</p>
        {error.status === 409 && <button type="button" className="btn" onClick={onRefresh}>최신 상태 보기</button>}
      </div>}
      <h3>최근 조치 기록</h3>
      {!history && <p role="status">기록을 불러오는 중이에요.</p>}
      {history?.error && <p role="alert" className="error-text">{history.error}</p>}
      {history?.list && (history.list.length ? (
        <ul>{history.list.map((action) => (
          <li key={action.version}>
            {actions[action.action] ?? action.action} · {showTime(action.createdAt)} ·{' '}
            {action.actorId === null ? '운영 환경 변수' : `관리자 #${action.actorId}`} · {action.reason}
            {action.suspendedUntil && ` · ${showTime(action.suspendedUntil)}까지`}
          </li>
        ))}</ul>
      ) : <p className="muted">조치 기록이 없어요.</p>)}
    </section>
  )
}
