import { useEffect, useState } from 'react'
import { ATTENDANCE_LABELS, attendance } from '../api/attendance'

const time = (iso) => (iso ? new Date(iso).toLocaleTimeString('ko-KR', { hour: '2-digit', minute: '2-digit' }) : '–')

/** PT-135 선생님 출석 명단. 접속 변화(reloadKey)와 새로고침 버튼으로 다시 읽는다. */
export default function AttendancePanel({ sessionId, reloadKey }) {
  const [response, setResponse] = useState(null)
  const [refresh, setRefresh] = useState(0)

  useEffect(() => {
    let current = true
    attendance.session(sessionId).then(
      (data) => { if (current) setResponse({ sessionId, data }) },
      (error) => { if (current) setResponse({ sessionId, error: error?.message || '출석을 불러오지 못했어요' }) },
    )
    return () => { current = false }
  }, [sessionId, reloadKey, refresh])

  const current = response?.sessionId === sessionId ? response : null
  const data = current?.data
  const count = (status) => data?.students.filter((s) => s.status === status).length ?? 0

  return (
    <section className="card session-body" aria-label="출석">
      <div className="row-between">
        <strong>
          출석 {count('PRESENT')} · 지각 {count('LATE')} · 결석 {count('ABSENT')}
        </strong>
        <button type="button" className="btn btn-sm" onClick={() => setRefresh((v) => v + 1)}>새로고침</button>
      </div>
      {data && (
        <p className="muted small">
          수업 시작 {time(data.startedAt)} 기준 {data.lateAfterMinutes}분이 지나 처음 들어오면 지각이에요.
          체류 시간은 수업 화면에 접속해 있던 시간이에요.
        </p>
      )}
      {!current && <p role="status" className="muted">출석을 불러오는 중…</p>}
      {current?.error && <p role="alert" className="error-text">{current.error}</p>}
      {data && (data.students.length === 0 ? <p className="muted">학생이 없어요</p> : (
        <table className="table">
          <thead>
            <tr><th>이름</th><th>상태</th><th>첫 접속</th><th>마지막 퇴장</th><th>체류(분)</th><th>접속</th></tr>
          </thead>
          <tbody>
            {data.students.map((s) => (
              <tr key={s.userId}>
                <td>{s.name}{!s.participant && <span className="muted small"> (나감)</span>}</td>
                <td>{ATTENDANCE_LABELS[s.status] ?? s.status}</td>
                <td className="muted">{time(s.firstJoinedAt)}</td>
                <td className="muted">{s.inClass ? '–' : time(s.lastLeftAt)}</td>
                <td>{s.dwellMinutes}</td>
                <td><span className={`dot${s.inClass ? '' : ' off'}`} aria-label={s.inClass ? '접속 중' : '접속 안 함'} /></td>
              </tr>
            ))}
          </tbody>
        </table>
      ))}
    </section>
  )
}
