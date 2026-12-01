import { useState } from 'react'
import { ATTENDANCE_LABELS } from '../../api/attendance'
import { ErrorText, showTime, StatusBadge, useLoad } from './orgShared'

const LIVE = new Set(['SCHEDULED', 'OPEN'])

/** datetime-local 값(내 PC 시간대) → ISO 시각 */
const toInstant = (value) => (value ? new Date(value).toISOString() : null)

/** 회차: 목록 · 하나 만들기 · 기간으로 만들기 · 취소, 회차별 출석 요약 */
export default function CourseOccurrences({ api, course }) {
  const [refresh, setRefresh] = useState(0)
  const [startsAt, setStartsAt] = useState('')
  const [endsAt, setEndsAt] = useState('')
  const [from, setFrom] = useState('')
  const [to, setTo] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState(null)
  const [notice, setNotice] = useState('')
  const [attendanceOf, setAttendanceOf] = useState(null)
  const list = useLoad((signal) => api.occurrences(course.id, signal), [api, course.id, refresh])

  async function run(action, message) {
    if (busy) return false
    setBusy(true)
    setError(null)
    setNotice('')
    try {
      const result = await action()
      setNotice(typeof message === 'function' ? message(result) : message)
      setRefresh((n) => n + 1)
      return true
    } catch (failure) {
      setError(failure)
      return false
    } finally {
      setBusy(false)
    }
  }

  function create(event) {
    event.preventDefault()
    if (!startsAt) return
    if (endsAt && endsAt <= startsAt) {
      setError('끝나는 시각이 시작보다 늦어야 해요.')
      return
    }
    void run(() => api.createOccurrence(course.id, toInstant(startsAt), toInstant(endsAt)), '회차를 만들었어요.')
      .then((ok) => { if (ok) { setStartsAt(''); setEndsAt('') } })
  }

  function generate(event) {
    event.preventDefault()
    if (from && to && to < from) {
      setError('기간 끝이 시작보다 빨라요.')
      return
    }
    void run(() => api.generate(course.id, from, to), (made) => `회차 ${made?.length ?? 0}개를 만들었어요.`)
  }

  function cancel(occurrence) {
    if (!window.confirm(`${showTime(occurrence.scheduledAt)} 회차를 취소할까요?`)) return
    void run(() => api.cancelOccurrence(course.id, occurrence.sessionId), '회차를 취소했어요.')
  }

  return (
    <div className="org-subsection" aria-label="회차">
      <h3>회차</h3>
      {!course.archived && (
        <div className="org-occurrence-forms">
          <form className="org-form" aria-label="회차 만들기" onSubmit={create}>
            <div className="org-form-row">
              <label>시작 (내 PC 시간)
                <input className="input" type="datetime-local" value={startsAt} required disabled={busy}
                  onChange={(event) => setStartsAt(event.target.value)} />
              </label>
              <label>끝 (선택)
                <input className="input" type="datetime-local" value={endsAt} disabled={busy}
                  onChange={(event) => setEndsAt(event.target.value)} />
              </label>
            </div>
            <button type="submit" className="btn btn-primary" disabled={busy || !startsAt}>회차 만들기</button>
          </form>
          <form className="org-form" aria-label="기간으로 회차 만들기" onSubmit={generate}>
            <p className="muted small">강좌의 요일 · 시작 시각으로 기간 안의 회차를 만들어요. 비우면 오늘부터 강좌 기간 끝까지.</p>
            <div className="org-form-row">
              <label>부터
                <input className="input" type="date" value={from} disabled={busy} onChange={(event) => setFrom(event.target.value)} />
              </label>
              <label>까지
                <input className="input" type="date" value={to} disabled={busy} onChange={(event) => setTo(event.target.value)} />
              </label>
            </div>
            <button type="submit" className="btn" disabled={busy || !course.weekday}>기간으로 만들기</button>
            {!course.weekday && <p className="muted small">요일 · 시작 시각을 정한 강좌만 기간으로 만들 수 있어요.</p>}
          </form>
        </div>
      )}
      {notice && <p role="status">{notice}</p>}
      <ErrorText error={error} />
      {!list && <p role="status">회차를 불러오는 중이에요.</p>}
      <ErrorText error={list?.error} />
      {list?.data && (list.data.length ? (
        <table className="table" aria-label="회차 목록">
          <thead><tr><th>시작</th><th>끝</th><th>상태</th><th>참가자</th><th>관리</th></tr></thead>
          <tbody>
            {list.data.map((occurrence) => (
              <tr key={occurrence.sessionId}>
                <td>{showTime(occurrence.scheduledAt)}</td>
                <td>{showTime(occurrence.scheduledEndAt)}</td>
                <td><StatusBadge status={occurrence.status} /></td>
                <td>{occurrence.participantCount}</td>
                <td className="row-gap">
                  {(occurrence.status === 'OPEN' || occurrence.status === 'ENDED') && (
                    <button type="button" className="btn btn-sm" aria-pressed={attendanceOf === occurrence.sessionId}
                      onClick={() => setAttendanceOf((current) => current === occurrence.sessionId ? null : occurrence.sessionId)}>
                      출석
                    </button>
                  )}
                  {LIVE.has(occurrence.status) && (
                    <button type="button" className="btn btn-sm btn-outline-danger" disabled={busy}
                      aria-label={`${showTime(occurrence.scheduledAt)} 회차 취소`} onClick={() => cancel(occurrence)}>취소</button>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      ) : <p className="muted">아직 회차가 없어요.</p>)}
      {attendanceOf !== null && <AttendanceSummary key={attendanceOf} api={api} courseId={course.id} sessionId={attendanceOf} />}
      <CourseAttendanceOverview api={api} courseId={course.id} refresh={refresh} />
    </div>
  )
}

const percent = (rate) => (rate === null || rate === undefined ? '-' : `${Math.round(rate * 100)}%`)

/** PT-147 회차 하나의 출석 (기관 관리자용, 학습 데이터 없음). 410 = 보관 기간 지남, held=false = 진행되지 않은 회차. */
function AttendanceSummary({ api, courseId, sessionId }) {
  const roster = useLoad((signal) => api.occurrenceAttendance(courseId, sessionId, signal), [api, courseId, sessionId])
  if (!roster) return <p role="status">출석을 불러오는 중이에요.</p>
  if (roster.status === 410) return <p className="muted" role="status">보관 기간이 지나 이 회차의 출석 기록이 없어요.</p>
  if (roster.error) return <ErrorText error={roster.error} />
  const data = roster.data
  if (!data.held) return <p className="muted" role="status">진행되지 않은 회차예요. 결석으로 처리하지 않아요.</p>
  return (
    <div className="org-subsection" aria-label="출석 요약">
      <p>
        출석 {data.counts.present} · 지각 {data.counts.late} · 결석 {data.counts.absent} (전체 {data.counts.total}명)
        <span className="muted small"> · 시작 {data.lateAfterMinutes}분 뒤부터 지각</span>
      </p>
      {data.students.length > 0 && (
        <table className="table">
          <thead><tr><th>학생</th><th>상태</th><th>처음 들어온 시각</th><th>머문 시간</th></tr></thead>
          <tbody>
            {data.students.map((student) => (
              <tr key={student.userId}>
                <td>{student.displayName}{!student.participant && <span className="muted small"> · 나감</span>}</td>
                <td>{ATTENDANCE_LABELS[student.status] ?? student.status}</td>
                <td>{showTime(student.firstJoinedAt)}</td>
                <td>{student.dwellMinutes}분</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </div>
  )
}

/** PT-147 강좌 출석 개요: 기간 안 회차별 출석률 (날짜는 기관 시간대, 비우면 서버 기본 기간) */
function CourseAttendanceOverview({ api, courseId, refresh }) {
  const [from, setFrom] = useState('')
  const [to, setTo] = useState('')
  const [range, setRange] = useState({ from: '', to: '' })
  const overview = useLoad((signal) => api.courseAttendance(courseId, range, signal), [api, courseId, range, refresh])
  const data = overview?.data

  function apply(event) {
    event.preventDefault()
    setRange({ from, to })
  }

  return (
    <div className="org-subsection" aria-label="강좌 출석 개요">
      <h3>출석 개요</h3>
      <form className="org-form-row org-attendance-range" onSubmit={apply}>
        <label>부터
          <input className="input" type="date" value={from} onChange={(event) => setFrom(event.target.value)} />
        </label>
        <label>까지
          <input className="input" type="date" value={to} onChange={(event) => setTo(event.target.value)} />
        </label>
        <button type="submit" className="btn btn-sm" disabled={!!from && !!to && to < from}>기간 보기</button>
      </form>
      {!overview && <p role="status">출석 개요를 불러오는 중이에요.</p>}
      <ErrorText error={overview?.error} />
      {data && <>
        <p className="muted small">{data.from} ~ {data.to} ({data.timeZone} 기준) · 시작 {data.lateAfterMinutes}분 뒤부터 지각</p>
        {data.occurrences.length ? (
          <table className="table" aria-label="회차별 출석률">
            <thead><tr><th>시작</th><th>상태</th><th>출석 · 지각 · 결석</th><th>출석률</th></tr></thead>
            <tbody>
              {data.occurrences.map((row) => (
                <tr key={row.sessionId}>
                  <td>{showTime(row.scheduledAt)}</td>
                  <td><StatusBadge status={row.status} /></td>
                  <td>{row.expired ? '보관 기간 지남' : !row.held ? '진행되지 않음'
                    : row.counts ? `${row.counts.present} · ${row.counts.late} · ${row.counts.absent}` : '-'}</td>
                  <td>{percent(row.rate)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        ) : <p className="muted">이 기간에 회차가 없어요.</p>}
        {data.truncated && <p className="muted small">회차가 많아 앞의 100개만 보여요. 기간을 좁혀 주세요.</p>}
      </>}
    </div>
  )
}
