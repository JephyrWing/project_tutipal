import { useState } from 'react'
import { Navigate } from 'react-router-dom'
import { systemOrgs } from '../api/orgs'
import { useAuth } from '../auth'
import { ClaimCodeReveal, ErrorText, MEMBER_STATUS_LABEL, showTime, useLoad } from './org/orgShared'

/** PT-137 시스템 관리자: 기관 목록 · 만들기, 기관 관리자 임명 · 해제 */
export default function OrgSystemAdminPage() {
  const { me } = useAuth()
  if (me?.role !== 'ADMIN') return <Navigate to="/" replace />
  return <SystemOrgsPanel />
}

function SystemOrgsPanel() {
  const [refresh, setRefresh] = useState(0)
  const [selected, setSelected] = useState(null)
  // 한 번만 보이는 관리자 코드는 패널을 닫거나 다른 기관을 열어도 남도록 여기서 모아 둔다.
  const [issued, setIssued] = useState([])
  const orgs = useLoad((signal) => systemOrgs.list(signal), [refresh])

  return (
    <div className="page org-page">
      <section className="card session-body">
        <h1>기관 관리</h1>
        <CreateOrgForm onCreated={(org) => { setSelected(org); setRefresh((n) => n + 1) }} />
        {!orgs && <p role="status">기관을 불러오는 중이에요.</p>}
        <ErrorText error={orgs?.error} />
        {orgs?.data && (orgs.data.length ? (
          <table className="table">
            <thead><tr><th>기관</th><th>시간대</th><th>관리자</th><th>선생님</th><th>학생</th><th>연결 전</th><th>강좌</th><th>관리</th></tr></thead>
            <tbody>
              {orgs.data.map((org) => (
                <tr key={org.id}>
                  <td>{org.name} <span className="muted small">#{org.id}</span></td>
                  <td>{org.timeZone}</td>
                  <td>{org.admins}</td>
                  <td>{org.teachers}</td>
                  <td>{org.students}</td>
                  <td>{org.invited}</td>
                  <td>{org.courses}</td>
                  <td><button type="button" className="btn btn-sm" aria-label={`${org.name} 관리자 관리`}
                    onClick={() => setSelected(org)}>관리자</button></td>
                </tr>
              ))}
            </tbody>
          </table>
        ) : <p className="muted">아직 만든 기관이 없어요.</p>)}
      </section>
      <ClaimCodeReveal issued={issued} onClose={() => setIssued([])} filename="org-admin-codes.csv" />
      {selected && <OrgAdminsPanel key={selected.id} org={selected} onClose={() => setSelected(null)}
        onChanged={() => setRefresh((n) => n + 1)}
        onIssued={(row) => setIssued((list) => [...list.filter((item) => item.memberId !== row.memberId), row])}
        onRevoked={(memberId) => setIssued((list) => list.filter((item) => item.memberId !== memberId))} />}
    </div>
  )
}

function CreateOrgForm({ onCreated }) {
  const [name, setName] = useState('')
  const [timeZone, setTimeZone] = useState('Asia/Seoul')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState(null)

  async function submit(event) {
    event.preventDefault()
    if (busy || !name.trim()) return
    setBusy(true)
    setError(null)
    try {
      const org = await systemOrgs.create(name.trim(), timeZone.trim())
      setName('')
      onCreated(org)
    } catch (failure) {
      setError(failure)
    } finally {
      setBusy(false)
    }
  }

  return (
    <form className="org-form" onSubmit={(event) => void submit(event)} aria-label="기관 만들기">
      <label>기관 이름
        <input className="input" value={name} maxLength={100} required disabled={busy}
          onChange={(event) => setName(event.target.value)} />
      </label>
      <label>시간대
        <input className="input" value={timeZone} maxLength={40} disabled={busy}
          onChange={(event) => setTimeZone(event.target.value)} />
      </label>
      <button type="submit" className="btn btn-primary" disabled={busy || !name.trim()}>기관 만들기</button>
      <ErrorText error={error} />
    </form>
  )
}

function OrgAdminsPanel({ org, onClose, onChanged, onIssued, onRevoked }) {
  const [refresh, setRefresh] = useState(0)
  const [mode, setMode] = useState('invite')
  const [value, setValue] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState(null)
  const [notice, setNotice] = useState('')
  const admins = useLoad((signal) => systemOrgs.admins(org.id, signal), [org.id, refresh])
  const valid = mode === 'invite' ? value.trim().length > 0 : /^[1-9]\d{0,15}$/.test(value.trim())

  async function appoint(event) {
    event.preventDefault()
    if (busy || !valid) return
    setBusy(true)
    setError(null)
    setNotice('')
    try {
      const target = mode === 'invite' ? { displayName: value.trim() } : { userId: Number(value.trim()) }
      const result = await systemOrgs.appoint(org.id, target)
      setValue('')
      if (result.claimCode) {
        onIssued({ ...result.claimCode, memberId: result.member.id, orgName: org.name,
          displayName: result.member.displayName, orgRole: result.member.orgRole })
        setNotice(`${result.member.displayName} 님을 초대했어요. 아래 연결 코드를 전달해 주세요.`)
      } else {
        setNotice(`${result.member.displayName} 님을 기관 관리자로 임명했어요.`)
      }
      setRefresh((n) => n + 1)
      onChanged()
    } catch (failure) {
      setError(failure)
    } finally {
      setBusy(false)
    }
  }

  async function revoke(member) {
    if (busy || !window.confirm(`${member.displayName} 님의 기관 관리자 권한을 해제할까요?`)) return
    setBusy(true)
    setError(null)
    try {
      await systemOrgs.revoke(org.id, member.id)
      onRevoked(member.id)
      setNotice(`${member.displayName} 님의 권한을 해제했어요.`)
      setRefresh((n) => n + 1)
      onChanged()
    } catch (failure) {
      setError(failure)
    } finally {
      setBusy(false)
    }
  }

  return (
    <section className="card session-body" aria-label={`${org.name} 기관 관리자`}>
      <div className="row-between">
        <h2>{org.name} · 기관 관리자</h2>
        <button type="button" className="btn btn-sm" onClick={onClose}>닫기</button>
      </div>
      <form className="org-form" onSubmit={(event) => void appoint(event)} aria-label="기관 관리자 임명">
        <div className="seg" role="tablist" aria-label="임명 방식">
          <button type="button" role="tab" aria-selected={mode === 'invite'}
            onClick={() => { setMode('invite'); setValue('') }}>이름으로 초대 (연결 코드)</button>
          <button type="button" role="tab" aria-selected={mode === 'user'}
            onClick={() => { setMode('user'); setValue('') }}>기존 계정 번호</button>
        </div>
        <label>{mode === 'invite' ? '관리자 이름' : '계정 번호'}
          <input className="input" value={value} disabled={busy} maxLength={mode === 'invite' ? 50 : 16}
            inputMode={mode === 'user' ? 'numeric' : undefined} onChange={(event) => setValue(event.target.value)} />
        </label>
        <button type="submit" className="btn btn-primary" disabled={busy || !valid}>관리자 임명</button>
      </form>
      {notice && <p role="status">{notice}</p>}
      <ErrorText error={error} />
      {!admins && <p role="status">관리자 목록을 불러오는 중이에요.</p>}
      <ErrorText error={admins?.error} />
      {admins?.data && (admins.data.length ? (
        <table className="table">
          <thead><tr><th>이름</th><th>상태</th><th>코드 만료</th><th>관리</th></tr></thead>
          <tbody>
            {admins.data.map((member) => (
              <tr key={member.id}>
                <td>{member.displayName}</td>
                <td>{MEMBER_STATUS_LABEL[member.status] ?? member.status}</td>
                <td>{member.status === 'INVITED' ? showTime(member.claimExpiresAt) : '-'}</td>
                <td>{member.status !== 'REMOVED' && (
                  <button type="button" className="btn btn-sm btn-outline-danger" disabled={busy}
                    aria-label={`${member.displayName} 권한 해제`} onClick={() => void revoke(member)}>권한 해제</button>
                )}</td>
              </tr>
            ))}
          </tbody>
        </table>
      ) : <p className="muted">아직 관리자가 없어요.</p>)}
    </section>
  )
}
