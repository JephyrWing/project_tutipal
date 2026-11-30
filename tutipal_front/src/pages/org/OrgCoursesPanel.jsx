import { useEffect, useMemo, useRef, useState } from 'react'
import { orgAdmin } from '../../api/orgs'
import { SUBJECTS } from '../../components/SubjectPicker'
import { ErrorText, useLoad } from './orgShared'
import CourseOccurrences from './CourseOccurrences'

const WEEKDAYS = ['월', '화', '수', '목', '금', '토', '일']
const EMPTY = {
  title: '', topic: '', teacherMemberId: '', weekday: '', startTime: '', durationMinutes: '50',
  periodStart: '', periodEnd: '', aiRetentionDays: '90',
}

const formOf = (course) => course ? {
  title: course.title,
  topic: course.topic,
  teacherMemberId: course.teacherMemberId ? String(course.teacherMemberId) : '',
  weekday: course.weekday ? String(course.weekday) : '',
  startTime: course.startTime ? String(course.startTime).slice(0, 5) : '',
  durationMinutes: String(course.durationMinutes ?? 50),
  periodStart: course.periodStart ?? '',
  periodEnd: course.periodEnd ?? '',
  aiRetentionDays: String(course.aiRetentionDays ?? 90),
} : EMPTY

const bodyOf = (form) => ({
  title: form.title.trim(),
  topic: form.topic.trim(),
  teacherMemberId: form.teacherMemberId ? Number(form.teacherMemberId) : null,
  weekday: form.weekday ? Number(form.weekday) : null,
  startTime: form.startTime || null,
  durationMinutes: form.durationMinutes ? Number(form.durationMinutes) : null,
  periodStart: form.periodStart || null,
  periodEnd: form.periodEnd || null,
  aiRetentionDays: form.aiRetentionDays === '' ? null : Number(form.aiRetentionDays),
})

/** 클라이언트에서 먼저 막는 것만 (나머지는 서버가 400/409 로 알려 준다). */
function problemOf(form) {
  if (!form.title.trim() || !form.topic.trim()) return '강좌 이름과 과목을 입력해 주세요.'
  if (!!form.weekday !== !!form.startTime) return '요일과 시작 시각은 함께 정하거나 함께 비워 주세요.'
  if (form.periodStart && form.periodEnd && form.periodEnd < form.periodStart) return '기간 끝이 시작보다 빨라요.'
  return null
}

/** 강좌 목록 · 만들기 · 고치기 · 보관, 선생님 지정, 학생 명단, 회차 */
export default function OrgCoursesPanel({ orgId, focus = null, onChanged }) {
  const api = useMemo(() => orgAdmin(orgId), [orgId])
  const [refresh, setRefresh] = useState(0)
  const [selectedId, setSelectedId] = useState(null)
  const [creating, setCreating] = useState(false)
  const courses = useLoad((signal) => api.courses(signal), [api, refresh], { keep: true })
  const teachers = useLoad((signal) => api.members({ role: 'ORG_TEACHER' }, signal), [api])
  const teacherOptions = (teachers?.data ?? []).filter((member) => member.status !== 'REMOVED')
  const selected = courses?.data?.find((course) => course.id === selectedId) ?? null
  const changed = () => { setRefresh((n) => n + 1); onChanged?.() }
  // 경고의 "담당 선생님 지정" 으로 왔으면 그 강좌를 열고 담당 선생님 칸으로 옮긴다.
  useEffect(() => {
    if (!focus) return
    setSelectedId(focus.courseId)
    setCreating(false)
  }, [focus])

  return (
    <div className="org-panel">
      <div className="row-gap">
        <button type="button" className="btn btn-primary" onClick={() => { setCreating(true); setSelectedId(null) }}>새 강좌</button>
      </div>
      {creating && (
        <CourseForm key="new" title="새 강좌" teachers={teacherOptions} submitLabel="강좌 만들기"
          onSubmit={(body) => api.createCourse(body)} onCancel={() => setCreating(false)}
          onSaved={(course) => { setCreating(false); setSelectedId(course.id); changed() }} />
      )}
      {!courses && <p role="status">강좌를 불러오는 중이에요.</p>}
      <ErrorText error={courses?.error} />
      {courses?.data && (courses.data.length ? (
        <table className="table" aria-label="강좌 목록">
          <thead><tr><th>강좌</th><th>과목</th><th>선생님</th><th>일정</th><th>학생</th><th>상태</th><th>관리</th></tr></thead>
          <tbody>
            {courses.data.map((course) => (
              <tr key={course.id}>
                <td>{course.title}</td>
                <td>{course.topic}</td>
                <td>{course.teacherName ?? '-'}</td>
                <td>{course.weekday ? `${WEEKDAYS[course.weekday - 1]} ${String(course.startTime).slice(0, 5)} · ${course.durationMinutes}분` : '-'}</td>
                <td>{course.studentCount}</td>
                <td>{course.archived ? <span className="badge badge-gray">보관됨</span> : <span className="badge badge-ok">운영 중</span>}</td>
                <td><button type="button" className="btn btn-sm" aria-label={`${course.title} 열기`}
                  onClick={() => { setSelectedId(course.id); setCreating(false) }}>열기</button></td>
              </tr>
            ))}
          </tbody>
        </table>
      ) : <p className="muted">아직 강좌가 없어요.</p>)}
      {selected && <CourseDetail key={selected.id} api={api} course={selected} teachers={teacherOptions}
        focusTeacher={focus?.courseId === selected.id ? focus.nonce : null}
        onChanged={changed} onClose={() => setSelectedId(null)} />}
    </div>
  )
}

function CourseForm({ title, initial, teachers, submitLabel, onSubmit, onSaved, onCancel, disabled, focusTeacher = null }) {
  const [form, setForm] = useState(() => formOf(initial))
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState(null)
  const problem = problemOf(form)
  const set = (key) => (event) => setForm((current) => ({ ...current, [key]: event.target.value }))
  const off = busy || disabled
  const teacherRef = useRef(null)
  useEffect(() => {
    if (focusTeacher === null || !teacherRef.current) return
    teacherRef.current.scrollIntoView?.({ block: 'center' })
    teacherRef.current.focus()
  }, [focusTeacher])

  async function submit(event) {
    event.preventDefault()
    if (off) return
    if (problem) {
      setError(problem)
      return
    }
    setBusy(true)
    setError(null)
    try {
      onSaved(await onSubmit(bodyOf(form)))
    } catch (failure) {
      setError(failure)
    } finally {
      setBusy(false)
    }
  }

  return (
    <form className="org-form org-course-form" aria-label={title} onSubmit={(event) => void submit(event)}>
      <h3>{title}</h3>
      <label>강좌 이름
        <input className="input" value={form.title} maxLength={50} required disabled={off} onChange={set('title')} />
      </label>
      <label>과목
        <input className="input" value={form.topic} maxLength={30} required disabled={off} onChange={set('topic')}
          list="org-course-subjects" />
        <datalist id="org-course-subjects">
          {SUBJECTS.flatMap((group) => group.items).map((item) => <option key={item} value={item} />)}
        </datalist>
      </label>
      <label>담당 선생님
        <select ref={teacherRef} className="input" value={form.teacherMemberId} disabled={off} onChange={set('teacherMemberId')}>
          <option value="">정하지 않음</option>
          {form.teacherMemberId && !teachers.some((member) => String(member.id) === form.teacherMemberId) && (
            <option value={form.teacherMemberId}>{initial?.teacherName ?? '이전 선생님'} (지금은 지정할 수 없음)</option>
          )}
          {teachers.map((member) => (
            <option key={member.id} value={member.id}>
              {member.displayName}{member.status === 'INVITED' ? ' (연결 전)' : ''}
            </option>
          ))}
        </select>
      </label>
      <div className="org-form-row">
        <label>요일
          <select className="input" value={form.weekday} disabled={off} onChange={set('weekday')}>
            <option value="">없음</option>
            {WEEKDAYS.map((day, index) => <option key={day} value={index + 1}>{day}</option>)}
          </select>
        </label>
        <label>시작 시각
          <input className="input" type="time" value={form.startTime} disabled={off} onChange={set('startTime')} />
        </label>
        <label>수업 시간 (분)
          <input className="input" type="number" min={5} max={600} value={form.durationMinutes} disabled={off}
            onChange={set('durationMinutes')} />
        </label>
      </div>
      <div className="org-form-row">
        <label>기간 시작
          <input className="input" type="date" value={form.periodStart} disabled={off} onChange={set('periodStart')} />
        </label>
        <label>기간 끝
          <input className="input" type="date" value={form.periodEnd} disabled={off} onChange={set('periodEnd')} />
        </label>
        <label>AI 대화 보관 (일)
          <input className="input" type="number" min={0} max={90} value={form.aiRetentionDays} disabled={off}
            onChange={set('aiRetentionDays')} />
        </label>
      </div>
      <div className="row-gap">
        <button type="submit" className="btn btn-primary" disabled={off}>{submitLabel}</button>
        {onCancel && <button type="button" className="btn" disabled={busy} onClick={onCancel}>취소</button>}
      </div>
      <ErrorText error={error} />
    </form>
  )
}

function CourseDetail({ api, course, teachers, focusTeacher, onChanged, onClose }) {
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState(null)
  const [notice, setNotice] = useState('')

  async function archive() {
    if (busy || !window.confirm(`${course.title} 강좌를 보관할까요? 아직 열리지 않은 회차는 취소돼요.`)) return
    setBusy(true)
    setError(null)
    try {
      await api.archiveCourse(course.id)
      setNotice('강좌를 보관했어요.')
      onChanged()
    } catch (failure) {
      setError(failure)
    } finally {
      setBusy(false)
    }
  }

  return (
    <section className="card session-body org-course" aria-label={`${course.title} 강좌`}>
      <div className="row-between">
        <h2>{course.title} {course.archived && <span className="badge badge-gray">보관됨</span>}</h2>
        <div className="row-gap">
          {!course.archived && <button type="button" className="btn btn-sm btn-outline-danger" disabled={busy}
            onClick={() => void archive()}>강좌 보관</button>}
          <button type="button" className="btn btn-sm" onClick={onClose}>닫기</button>
        </div>
      </div>
      {notice && <p role="status">{notice}</p>}
      <ErrorText error={error} />
      <CourseForm key={`${course.id}:${course.archived}`} title="강좌 정보" initial={course} teachers={teachers}
        submitLabel="저장" disabled={course.archived} focusTeacher={focusTeacher}
        onSubmit={(body) => api.updateCourse(course.id, body)}
        onSaved={() => { setNotice('강좌 정보를 저장했어요.'); onChanged() }} />
      <CourseStudents api={api} course={course} onChanged={onChanged} />
      <CourseOccurrences api={api} course={course} />
    </section>
  )
}

function CourseStudents({ api, course, onChanged }) {
  const [refresh, setRefresh] = useState(0)
  const [pick, setPick] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState(null)
  const roster = useLoad((signal) => api.courseMembers(course.id, signal), [api, course.id, refresh])
  const students = useLoad((signal) => api.members({ role: 'ORG_STUDENT' }, signal), [api, refresh])
  const enrolled = new Set((roster?.data ?? []).map((member) => member.id))
  const candidates = (students?.data ?? []).filter((member) => member.status !== 'REMOVED' && !enrolled.has(member.id))

  async function change(action) {
    if (busy) return
    setBusy(true)
    setError(null)
    try {
      await action()
      setPick('')
      setRefresh((n) => n + 1)
      onChanged()
    } catch (failure) {
      setError(failure)
    } finally {
      setBusy(false)
    }
  }

  return (
    <div className="org-subsection" aria-label="강좌 학생">
      <h3>학생 명단</h3>
      {!course.archived && (
        <div className="row-gap">
          <label className="org-inline">학생 추가
            <select className="input" value={pick} disabled={busy} onChange={(event) => setPick(event.target.value)}>
              <option value="">학생을 고르세요</option>
              {candidates.map((member) => (
                <option key={member.id} value={member.id}>
                  {member.displayName}{member.externalId ? ` (${member.externalId})` : ''}{member.status === 'INVITED' ? ' · 연결 전' : ''}
                </option>
              ))}
            </select>
          </label>
          <button type="button" className="btn" disabled={busy || !pick}
            onClick={() => void change(() => api.addCourseMember(course.id, Number(pick)))}>추가</button>
        </div>
      )}
      <ErrorText error={error ?? students?.error} />
      {!roster && <p role="status">학생 명단을 불러오는 중이에요.</p>}
      <ErrorText error={roster?.error} />
      {roster?.data && (roster.data.length ? (
        <ul className="org-list">
          {roster.data.map((member) => (
            <li key={member.id}>
              <span>{member.displayName}{member.status === 'INVITED' && <span className="muted small"> · 연결 전</span>}</span>
              {!course.archived && <button type="button" className="btn btn-sm" disabled={busy}
                aria-label={`${member.displayName} 강좌에서 빼기`}
                onClick={() => void change(() => api.removeCourseMember(course.id, member.id))}>빼기</button>}
            </li>
          ))}
        </ul>
      ) : <p className="muted">아직 학생이 없어요.</p>)}
    </div>
  )
}
