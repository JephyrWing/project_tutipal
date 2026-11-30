import { useState } from 'react'
import { Link, useParams } from 'react-router-dom'
import { myOrgs } from '../api/orgs'
import { ErrorText, useLoad } from './org/orgShared'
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

function OrgAdminTabs({ org }) {
  const [tab, setTab] = useState('members')
  // 명단 · 가져오기 탭은 한 번 열면 숨기기만 한다: 한 번만 보이는 연결 코드가 탭을 옮겨도 사라지지 않게.
  // (강좌 · 감사 기록은 열 때마다 새로 불러온다.)
  const [visited, setVisited] = useState(() => new Set(['members']))
  const open = (id) => { setTab(id); setVisited((current) => new Set(current).add(id)) }
  const panel = (id, element) => visited.has(id) && <div hidden={tab !== id}>{element}</div>
  return (
    <div className="page org-page">
      <section className="card session-body">
        <div className="row-between">
          <h1>{org.name} 관리</h1>
          <Link className="btn btn-sm" to="/orgs">내 기관</Link>
        </div>
        <div className="tabs" role="tablist" aria-label="기관 관리 메뉴">
          {TABS.map((item) => (
            <button key={item.id} type="button" role="tab" aria-selected={tab === item.id}
              onClick={() => open(item.id)}>{item.label}</button>
          ))}
        </div>
        {panel('members', <OrgMembersPanel orgId={org.orgId} active={tab === 'members'} />)}
        {tab === 'courses' && <OrgCoursesPanel orgId={org.orgId} />}
        {panel('import', <OrgImportPanel orgId={org.orgId} />)}
        {tab === 'audit' && <OrgAuditPanel orgId={org.orgId} />}
      </section>
    </div>
  )
}
