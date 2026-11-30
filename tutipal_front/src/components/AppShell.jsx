import { NavLink, Outlet } from 'react-router-dom'
import { useAuth } from '../auth'
import Icon, {  } from './Icon'
import Mascot from './Mascot'
import { useOrgAlertCount } from '../utils/useOrgAlertCount'

const MENU = [
  { to: '/', icon: 'home', label: '홈', ready: true },
  { to: '/chat', icon: 'chat', label: '도우미 챗봇', ready: true },
  { to: '/conversations', icon: 'talk', label: 'AI 대화 기록', ready: true, end: false },
  { to: '/review', icon: 'book', label: '복습 기록', ready: true },
  { to: '/orgs', icon: 'school', label: '내 기관', ready: true, end: false },
  { to: '/stats', icon: 'chart', label: '학습 기록 (준비 중)', ready: false },
  { to: '/settings', icon: 'settings', label: '설정', ready: true },
]

/** 목업 공통 틀: 왼쪽 세로 아이콘 메뉴 카드 + 오른쪽 본문 */
export default function AppShell() {
  const { me, logout, logoutError, loggingOut } = useAuth()
  const orgAlerts = useOrgAlertCount(!!me)
  return (
    <div className="shell">
      <nav className="side card" aria-label="메인 메뉴">
        <div className="side-logo">
          <Mascot size={44} />
        </div>
        {MENU.map((m) =>
          m.ready ? (
            <NavLink key={m.to} to={m.to} end={m.end ?? true} className="side-item" title={m.label} aria-label={m.label}>
              <Icon name={m.icon} />
              {m.to === '/orgs' && orgAlerts > 0 && <span className="side-badge" aria-label={`기관 경고 ${orgAlerts}건`}>{orgAlerts}</span>}
            </NavLink>
          ) : (
            <span key={m.to} className="side-item disabled" title={m.label} aria-label={m.label}>
              <Icon name={m.icon} />
            </span>
          ),
        )}
        {me?.role === 'ADMIN' && (
          <NavLink to="/admin/content" className="side-item" title="콘텐츠 관리" aria-label="콘텐츠 관리">
            <Icon name="shield" />
          </NavLink>
        )}
        {me?.role === 'ADMIN' && (
          <NavLink to="/admin/users" className="side-item" title="사용자 관리" aria-label="사용자 관리">
            <Icon name="users" />
          </NavLink>
        )}
        {me?.role === 'ADMIN' && (
          <NavLink to="/admin/orgs" className="side-item" title="기관 관리" aria-label="기관 관리">
            <Icon name="school" />
          </NavLink>
        )}
        <button className="side-item side-bottom" disabled={loggingOut} onClick={() => void logout()} title="로그아웃" aria-label="로그아웃">
          <Icon name="logout" />
        </button>
      </nav>
      <main className="shell-main">
        {logoutError && <div className="card" role="alert"><p className="error-text">{logoutError}</p>
          <button className="btn btn-sm" disabled={loggingOut} onClick={() => void logout()}>다시 로그아웃</button></div>}
        <Outlet />
      </main>
    </div>
  )
}
