import { useMemo, useState } from 'react'
import { orgAdmin } from '../../api/orgs'
import { ClaimCodeReveal, ErrorText, MEMBER_STATUS_LABEL, ROLE_LABEL, showTime, useLoad } from './orgShared'

/** 명단: 역할 · 상태로 거르기, 선생님 · 학생 초대, 빼기, 연결 코드 재발급 (코드는 한 번만 보임) */
export default function OrgMembersPanel({ orgId, active = true, onChanged }) {
  const api = useMemo(() => orgAdmin(orgId), [orgId])
  const [role, setRole] = useState('')
  const [status, setStatus] = useState('')
  const [refresh, setRefresh] = useState(0)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState(null)
  const [notice, setNotice] = useState('')
  const [issued, setIssued] = useState([])
  // 다른 탭에서 돌아오면 (연결 상태가 바뀌었을 수 있으니) 다시 불러온다. 숨겨진 동안은 부르지 않는다.
  const members = useLoad((signal) => (active ? api.members({ role, status }, signal) : new Promise(() => {})),
    [api, role, status, refresh, active])

  async function run(action, done) {
    if (busy) return false
    setBusy(true)
    setError(null)
    setNotice('')
    try {
      done(await action())
      setRefresh((n) => n + 1)
      onChanged?.()
      return true
    } catch (failure) {
      setError(failure)
      return false
    } finally {
      setBusy(false)
    }
  }

  // 재발급하면 이전 코드는 서버에서 무효가 되므로 같은 사람의 코드는 새 코드로 바꿔 둔다 (지난 코드를 전달하지 않게).
  const addCode = (member, claimCode) => setIssued((list) => [
    ...list.filter((row) => row.memberId !== member.id),
    { ...claimCode, memberId: member.id, displayName: member.displayName, orgRole: member.orgRole, externalId: member.externalId },
  ])

  function reissue(member) {
    if (!window.confirm(`${member.displayName} 님의 연결 코드를 새로 만들까요? 이전 코드는 더 쓸 수 없어요.`)) return
    void run(() => api.reissue(member.id), (code) => addCode(member, code))
  }

  function remove(member) {
    if (!window.confirm(`${member.displayName} 님을 명단에서 뺄까요? 강좌 명단에서도 빠져요.`)) return
    void run(() => api.remove(member.id), () => {
      setIssued((list) => list.filter((row) => row.memberId !== member.id))
      setNotice(`${member.displayName} 님을 명단에서 뺐어요.`)
    })
  }

  return (
    <div className="org-panel">
      <InviteForm busy={busy} onInvite={(member) => run(() => api.invite(member), (result) => {
        if (result.claimCode) addCode(result.member, result.claimCode)
        else setNotice(`${result.member.displayName} 님을 추가했어요.`)
      })} />
      {notice && <p role="status">{notice}</p>}
      <ErrorText error={error} />
      <ClaimCodeReveal issued={issued} onClose={() => setIssued([])} filename={`org-${orgId}-claim-codes.csv`} />
      <div className="row-gap org-filters" aria-label="명단 거르기">
        <label>역할
          <select className="input" value={role} onChange={(event) => setRole(event.target.value)}>
            <option value="">전체</option>
            {Object.entries(ROLE_LABEL).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
          </select>
        </label>
        <label>상태
          <select className="input" value={status} onChange={(event) => setStatus(event.target.value)}>
            <option value="">전체</option>
            {Object.entries(MEMBER_STATUS_LABEL).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
          </select>
        </label>
      </div>
      {!members && <p role="status">명단을 불러오는 중이에요.</p>}
      <ErrorText error={members?.error} />
      {members?.data && (members.data.length ? (
        <table className="table" aria-label="기관 명단">
          <thead><tr><th>이름</th><th>역할</th><th>기관 번호</th><th>상태</th><th>코드 만료</th><th>관리</th></tr></thead>
          <tbody>
            {members.data.map((member) => (
              <tr key={member.id}>
                <td>{member.displayName}</td>
                <td>{ROLE_LABEL[member.orgRole] ?? member.orgRole}</td>
                <td>{member.externalId ?? '-'}</td>
                <td>{MEMBER_STATUS_LABEL[member.status] ?? member.status}</td>
                <td>{member.status === 'INVITED' ? showTime(member.claimExpiresAt) : '-'}</td>
                <td className="row-gap">
                  {member.status === 'INVITED' && (
                    <button type="button" className="btn btn-sm" disabled={busy}
                      aria-label={`${member.displayName} 코드 재발급`} onClick={() => reissue(member)}>코드 재발급</button>
                  )}
                  {member.status !== 'REMOVED' && member.orgRole !== 'ORG_ADMIN' && (
                    <button type="button" className="btn btn-sm btn-outline-danger" disabled={busy}
                      aria-label={`${member.displayName} 빼기`} onClick={() => remove(member)}>빼기</button>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      ) : <p className="muted">조건에 맞는 사람이 없어요.</p>)}
    </div>
  )
}

function InviteForm({ busy, onInvite }) {
  const [displayName, setDisplayName] = useState('')
  const [orgRole, setOrgRole] = useState('ORG_STUDENT')
  const [externalId, setExternalId] = useState('')

  async function submit(event) {
    event.preventDefault()
    if (busy || !displayName.trim()) return
    const ok = await onInvite({ displayName: displayName.trim(), orgRole, externalId: externalId.trim() || null })
    if (ok) {
      setDisplayName('')
      setExternalId('')
    }
  }

  return (
    <form className="org-form" aria-label="명단에 추가" onSubmit={(event) => void submit(event)}>
      <label>이름
        <input className="input" value={displayName} maxLength={50} required disabled={busy}
          onChange={(event) => setDisplayName(event.target.value)} />
      </label>
      <label>역할
        <select className="input" value={orgRole} disabled={busy} onChange={(event) => setOrgRole(event.target.value)}>
          <option value="ORG_STUDENT">학생</option>
          <option value="ORG_TEACHER">선생님</option>
        </select>
      </label>
      <label>기관 번호 (선택)
        <input className="input" value={externalId} maxLength={64} disabled={busy}
          onChange={(event) => setExternalId(event.target.value)} />
      </label>
      <button type="submit" className="btn btn-primary" disabled={busy || !displayName.trim()}>초대하기</button>
    </form>
  )
}
