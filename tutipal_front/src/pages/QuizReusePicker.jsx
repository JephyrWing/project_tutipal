import { useEffect, useState } from 'react'
import { quizzes } from '../api/quizzes'
import { sessions } from '../api/sessions'

const failed = '지난 수업 문제를 불러오지 못했어요.'

export default function QuizReusePicker({ sessionId, disabled, onCopy }) {
  const [open, setOpen] = useState(false)
  const [rooms, setRooms] = useState(null)
  const [sourceId, setSourceId] = useState('')
  const [templates, setTemplates] = useState(null)
  const [quizId, setQuizId] = useState('')
  const [error, setError] = useState('')
  const [attempt, setAttempt] = useState(0)

  useEffect(() => {
    if (!open || rooms !== null) return
    let current = true
    sessions.endedMine().then(
      rows => { if (current) setRooms(rows) },
      err => { if (current) setError(err?.message || failed) },
    )
    return () => { current = false }
  }, [open, rooms, attempt])

  useEffect(() => {
    if (!sourceId) return
    let current = true
    quizzes.reuseTemplates(sessionId, sourceId).then(
      rows => { if (current) setTemplates(rows) },
      err => { if (current) setError(err?.message || failed) },
    )
    return () => { current = false }
  }, [sessionId, sourceId, attempt])

  function chooseRoom(id) {
    setSourceId(id)
    setTemplates(null)
    setQuizId('')
    setError('')
  }

  if (!open) {
    return <button type="button" className="btn btn-sm" disabled={disabled}
      onClick={() => setOpen(true)}>지난 수업 문제 불러오기</button>
  }

  let notice = ''
  if (rooms === null) notice = '종료 수업을 불러오는 중…'
  else if (rooms.length === 0) notice = '내가 종료한 수업이 없어요.'
  else if (sourceId && templates === null) notice = '지난 문항을 불러오는 중…'
  else if (templates?.length === 0) notice = '학생에게 전송한 문항이 없어요.'

  const selected = templates?.find(quiz => String(quiz.id) === quizId)
  return (
    <fieldset className="quiz-fields" disabled={disabled}>
      <legend>지난 수업 문제 불러오기</legend>
      {rooms?.length > 0 && <label className="field small-label">
        종료 수업
        <select className="input" value={sourceId} onChange={event => chooseRoom(event.target.value)}>
          <option value="">수업 선택</option>
          {rooms.map(room => <option key={room.id} value={room.id}>{room.title}</option>)}
        </select>
      </label>}
      {templates?.length > 0 && <label className="field small-label">
        지난 문항
        <select className="input" value={quizId} onChange={event => setQuizId(event.target.value)}>
          <option value="">문항 선택</option>
          {templates.map((quiz, index) => <option key={quiz.id} value={quiz.id}>
            {index + 1}. {quiz.question}
          </option>)}
        </select>
      </label>}
      {selected && <button type="button" className="btn btn-sm" onClick={() => onCopy(selected)}>
        선택한 문제 복사
      </button>}
      {error ? <div className="row-between">
        <span role="alert" className="error-text">{error}</span>
        <button type="button" className="btn btn-sm" onClick={() => {
          setError('')
          setAttempt(value => value + 1)
        }}>다시 불러오기</button>
      </div> : notice && <span role="status" className="muted small">{notice}</span>}
    </fieldset>
  )
}
