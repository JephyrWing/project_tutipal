import { useMemo, useState } from 'react'
import { orgAdmin } from '../../api/orgs'
import { ErrorText, showTime, useLoad } from './orgShared'

const ACTION_LABEL = {
  ORG_CREATED: '기관 만듦',
  ADMIN_APPOINTED: '관리자 임명',
  ADMIN_REVOKED: '관리자 해제',
  MEMBER_INVITED: '명단 추가',
  MEMBER_REMOVED: '명단에서 뺌',
  MEMBER_CLAIMED: '계정 연결',
  CLAIM_CODE_REISSUED: '코드 재발급',
  COURSE_CREATED: '강좌 만듦',
  COURSE_UPDATED: '강좌 수정',
  COURSE_ARCHIVED: '강좌 보관',
  COURSE_MEMBER_ADDED: '강좌 학생 추가',
  COURSE_MEMBER_REMOVED: '강좌 학생 뺌',
  OCCURRENCE_CREATED: '회차 만듦',
  OCCURRENCE_CANCELLED: '회차 취소',
  SESSION_OWNER_TRANSFERRED: '수업 방장 이전',
}
const TARGET_LABEL = { ORG: '기관', MEMBER: '명단', COURSE: '강좌', SESSION: '수업' }

/** 감사 기록 (최신순, before 커서로 다음 쪽) */
export default function OrgAuditPanel({ orgId }) {
  const api = useMemo(() => orgAdmin(orgId), [orgId])
  const [cursors, setCursors] = useState([null])
  const cursor = cursors.at(-1)
  const page = useLoad((signal) => api.audit(cursor, signal), [api, cursor])

  return (
    <div className="org-panel">
      {!page && <p role="status">감사 기록을 불러오는 중이에요.</p>}
      <ErrorText error={page?.error} />
      {page?.data && (page.data.items.length ? (
        <table className="table" aria-label="감사 기록">
          <thead><tr><th>시각</th><th>한 일</th><th>대상</th><th>한 사람</th><th>내용</th></tr></thead>
          <tbody>
            {page.data.items.map((entry) => (
              <tr key={entry.id}>
                <td>{showTime(entry.createdAt)}</td>
                <td>{ACTION_LABEL[entry.action] ?? entry.action}</td>
                <td>{TARGET_LABEL[entry.targetType] ?? entry.targetType} #{entry.targetId}</td>
                <td>{entry.actorId === null ? '시스템' : `계정 #${entry.actorId}`}</td>
                <td className="small">{entry.detail ?? '-'}</td>
              </tr>
            ))}
          </tbody>
        </table>
      ) : <p className="muted">기록이 없어요.</p>)}
      {page?.data && (cursors.length > 1 || page.data.nextBefore !== null) && (
        <div className="row-gap" aria-label="감사 기록 페이지">
          <button type="button" className="btn" disabled={cursors.length === 1}
            onClick={() => setCursors((list) => list.slice(0, -1))}>이전</button>
          <button type="button" className="btn" disabled={page.data.nextBefore === null}
            onClick={() => setCursors((list) => [...list, page.data.nextBefore])}>다음</button>
        </div>
      )}
    </div>
  )
}
