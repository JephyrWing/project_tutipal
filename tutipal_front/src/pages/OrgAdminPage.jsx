import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Link, useParams } from 'react-router-dom'
import { myOrgs, orgAdmin } from '../api/orgs'
import { remainingText } from '../utils/orgAlerts'
import { ORG_ALERTS_CHANGED_EVENT } from '../utils/useOrgAlertCount'
import { ErrorText, showTime, useLoad } from './org/orgShared'
import OrgMembersPanel from './org/OrgMembersPanel'
import OrgCoursesPanel from './org/OrgCoursesPanel'
import OrgImportPanel from './org/OrgImportPanel'
import OrgAuditPanel from './org/OrgAuditPanel'

const TABS = [
  { id: 'members', label: '명단' },
  { id: 'courses', label: '강좌 · 회차' },
  { id: 'import', label: 'CSV 가져오기' },
  { id: 'audit', label: '감사 기록' },
]

/**
 * PT-137 기관 관리자 화면 (/orgs/:orgId/admin). /api/orgs/me 에 이 기관의 ORG_ADMIN 역할이 있을 때만 연다.
 * 서버도 기관 권한을 다시 확인한다 (남의 기관 403).
 */
export default function OrgAdminPage() {
  const { orgId } = useParams()
  const mine = useLoad((signal) => myOrgs.me(signal), [orgId])
  const org = mine?.data?.orgs?.find((row) => String(row.orgId) === orgId)
  const isAdmin = !!org?.roles?.includes('ORG_ADMIN')

  if (!/^\d+$/.test(orgId ?? '')) return <NotAllowed />
  if (!mine) return <div className="page"><p role="status">기관 정보를 불러오는 중이에요.</p></div>
  if (mine.error) return <div className="page"><ErrorText error={mine.error} /></div>
  if (!isAdmin) return <NotAllowed />
  return <OrgAdminTabs org={org} />
}

function NotAllowed() {
  return (
    <div className="page">
      <section className="card session-body">
        <h1>기관 관리</h1>
        <p role="alert">이 기관을 관리할 권한이 없어요.</p>
        <Link className="btn" to="/orgs">내 기관으로</Link>
      </section>
    </div>
  )
}

const ALERT_INTERVAL_MS = 60_000

/**
 * PT-146 담당 선생님이 없는 강좌 경고. 열 때 · 1분마다 · 강좌나 명단을 바꾼 뒤 다시 읽는다.
 * 실패하면 이전 목록을 그대로 둔다 (경고가 잠깐 사라져 보이지 않게).
 */
function useOrgAlerts(orgId) {
  const api = useMemo(() => orgAdmin(orgId), [orgId])
  const [alerts, setAlerts] = useState(null)
  const [tick, setTick] = useState(0)
  const reload = useCallback(() => setTick((n) => n + 1), [])
  useEffect(() => {
    const timer = setInterval(reload, ALERT_INTERVAL_MS)
    return () => clearInterval(timer)
  }, [reload])
  useEffect(() => {
    const control = new AbortController()
    api.alerts(control.signal).then((list) => {
      if (control.signal.aborted) return
      setAlerts(list)
      window.dispatchEvent(new CustomEvent(ORG_ALERTS_CHANGED_EVENT, { detail: { orgId, count: list.length } }))
    }, () => undefined)
    return () => control.abort()
  }, [api, orgId, tick])
  return [alerts, reload]
}

function AlertRows({ alerts, onAssign }) {
  return (
    <ul className="org-alert-list">
      {alerts.map((alert) => (
        <li key={alert.courseId}>
          <span>
            <strong>{alert.courseTitle}</strong>
            <span className="muted small"> · 남은 회차 {alert.affectedOccurrences}개
              {alert.nextOccurrenceAt && ` · 다음 회차 ${showTime(alert.nextOccurrenceAt)}`}</span>
            <br />
            <span className="small">{remainingText(alert.deleteAt)} · {showTime(alert.deleteAt)}(내 PC 시간)에 남은 회차가 취소돼요</span>
          </span>
          <button type="button" className="btn btn-sm btn-primary" aria-label={`${alert.courseTitle} 담당 선생님 지정`}
            onClick={() => onAssign(alert.courseId)}>담당 선생님 지정</button>
        </li>
      ))}
    </ul>
  )
}

/** 페이지를 열 때 경고가 있으면 한 번 띄우는 창. 닫아도 위쪽 배너는 경고가 없어질 때까지 남는다. */
function AlertDialog({ alerts, onAssign, onClose }) {
  const ref = useRef(null)
  useEffect(() => {
    const dialog = ref.current
    if (dialog && !dialog.open) dialog.showModal?.()
    return () => { if (dialog?.open) dialog.close() }
  }, [])
  return (
    <dialog ref={ref} className="modal card session-body org-alert-dialog" aria-label="담당 선생님이 없는 강좌"
      onCancel={(event) => { event.preventDefault(); onClose() }}>
      <h2>담당 선생님이 없는 강좌가 있어요</h2>
      <p className="muted">담당 선생님을 정하지 않으면 유예 기간이 끝날 때 남은 회차가 취소돼요. 그동안 회차는 열리지 않아요.</p>
      <AlertRows alerts={alerts} onAssign={onAssign} />
      <div className="row-gap">
        <button type="button" className="btn" onClick={onClose}>나중에 (닫기)</button>
      </div>
    </dialog>
  )
}

function OrgAdminTabs({ org }) {
  const [tab, setTab] = useState('members')
  const [alerts, reloadAlerts] = useOrgAlerts(org.orgId)
  const [dialog, setDialog] = useState('pending')
  const [focus, setFocus] = useState(null)
  // 처음 받은 경고 목록에 경고가 있으면 한 번만 창을 띄운다.
  useEffect(() => {
    if (alerts && dialog === 'pending') setDialog(alerts.length ? 'open' : 'done')
  }, [alerts, dialog])
  // 명단 · 가져오기 탭은 한 번 열면 숨기기만 한다: 한 번만 보이는 연결 코드가 탭을 옮겨도 사라지지 않게.
  // (강좌 · 감사 기록은 열 때마다 새로 불러온다.)
  const [visited, setVisited] = useState(() => new Set(['members']))
  const open = (id) => { setTab(id); setVisited((current) => new Set(current).add(id)) }
  const assign = (courseId) => {
    setDialog('done')
    setFocus({ courseId, nonce: Date.now() })
    open('courses')
  }
  const panel = (id, element) => visited.has(id) && <div hidden={tab !== id}>{element}</div>
  return (
    <div className="page org-page">
      <section className="card session-body">
        <div className="row-between">
          <h1>{org.name} 관리</h1>
          <Link className="btn btn-sm" to="/orgs">내 기관</Link>
        </div>
        {alerts?.length > 0 && (
          <div className="org-alert-banner" role="alert" aria-label="담당 선생님 미지정 경고">
            <span>담당 선생님이 없는 강좌 {alerts.length}개 · 정하지 않으면 남은 회차가 취소돼요</span>
            <button type="button" className="btn btn-sm" onClick={() => setDialog('open')}>자세히</button>
          </div>
        )}
        {dialog === 'open' && alerts?.length > 0 && (
          <AlertDialog alerts={alerts} onAssign={assign} onClose={() => setDialog('done')} />
        )}
        <div className="tabs" role="tablist" aria-label="기관 관리 메뉴">
          {TABS.map((item) => (
            <button key={item.id} type="button" role="tab" aria-selected={tab === item.id}
              onClick={() => open(item.id)}>{item.label}</button>
          ))}
        </div>
        {panel('members', <OrgMembersPanel orgId={org.orgId} active={tab === 'members'} onChanged={reloadAlerts} />)}
        {tab === 'courses' && <OrgCoursesPanel orgId={org.orgId} focus={focus} onChanged={reloadAlerts} />}
        {panel('import', <OrgImportPanel orgId={org.orgId} onImported={reloadAlerts} />)}
        {tab === 'audit' && <OrgAuditPanel orgId={org.orgId} />}
      </section>
    </div>
  )
}
