import { useEffect, useState } from 'react'
import { learningResults } from '../api/learningResults'
import { tutorCapabilities } from '../api/tutor'
import PracticePanel from './PracticePanel'
import './LearningResultsPage.css'

const VERDICTS = { PENDING: '채점 대기', CORRECT: '정답', INCORRECT: '오답' }
const date = (value) => new Date(value).toLocaleString('ko-KR')
const PRACTICE_REASONS = {
  OPEN: '문항이 마감된 뒤 연습할 수 있어요.',
  NOT_ANSWERED: '제출한 답안이 있어야 연습할 수 있어요.',
  PENDING: '채점이 끝난 뒤 연습할 수 있어요.',
  NOT_WRONG: '오답으로 판정된 문항만 연습할 수 있어요.',
  SESSION_ENDED: '종료된 수업의 기록은 읽기 전용이에요.',
  SESSION_LEFT: '나가거나 내보내진 수업의 기록은 읽기 전용이에요.',
}
const practiceReason = (reason) => Object.hasOwn(PRACTICE_REASONS, reason)
  ? PRACTICE_REASONS[reason] : '이 문항의 연습 가능 여부를 확인하지 못했어요.'

export default function LearningResultsPage() {
  const [page, setPage] = useState(0)
  const [sessionId, setSessionId] = useState('')
  const [verdict, setVerdict] = useState('ALL')
  const [revision, setRevision] = useState(0)
  const [result, setResult] = useState(null)
  const [error, setError] = useState('')
  const [loading, setLoading] = useState(true)
  const [capability, setCapability] = useState('loading')
  const [selected, setSelected] = useState(null)
  const [practiceNotice, setPracticeNotice] = useState('')

  function refresh() {
    setSelected(null)
    setRevision((v) => v + 1)
  }

  useEffect(() => {
    const controller = new AbortController()
    setCapability('loading')
    tutorCapabilities(controller.signal).then(
      (value) => { if (!controller.signal.aborted) setCapability(value.agent && value.variant ? 'enabled' : 'disabled') },
      () => { if (!controller.signal.aborted) setCapability('unknown') },
    )
    return () => controller.abort()
  }, [revision])

  useEffect(() => {
    let active = true
    setLoading(true)
    setResult(null)
    setError('')
    learningResults({ page, sessionId, verdict }).then((next) => {
      if (!active) return
      // A close/leave or regrade may remove the last page's rows.
      if (page > 0 && page >= next.totalPages) { setPage(Math.max(0, next.totalPages - 1)); return }
      setResult(next)
      setLoading(false)
    }, (e) => {
      if (active) { setError(e.message || '기록을 불러오지 못했어요'); setLoading(false) }
    })
    return () => { active = false }
  }, [page, sessionId, verdict, revision])

  useEffect(() => {
    window.addEventListener('focus', refresh)
    return () => window.removeEventListener('focus', refresh)
  }, [])

  return (
    <div className="page learning-results">
      <header className="row-between">
        <h1>내 제출 기록</h1>
        <button className="btn" onClick={() => { setPracticeNotice(''); refresh() }}>새로고침</button>
      </header>
      <p className="muted">진행 중이거나 종료·퇴장한 수업의 내 제출 기록이에요. 종료·퇴장한 수업의 기록은 읽기 전용이며, 정답·모범답안·해설·피드백은 표시하지 않아요.</p>
      {practiceNotice && <p role="alert" className="error-text">{practiceNotice}</p>}
      {capability === 'disabled' && <p className="muted">변형 연습 기능이 꺼져 있어요.</p>}
      {capability === 'unknown' && <p className="muted">변형 연습을 사용할 수 있는지 확인하지 못했어요. 새로고침해 주세요.</p>}
      <div className="card results-filters">
        <label>수업
          <select className="input" aria-label="수업" value={sessionId}
            onChange={(e) => { setSelected(null); setSessionId(e.target.value); setPage(0) }}>
            <option value="">전체 수업</option>
            {sessionId && !result?.sessions.some((s) => String(s.id) === sessionId)
              && <option value={sessionId}>선택한 수업</option>}
            {result?.sessions.map((s) => <option key={s.id} value={s.id}>{s.title}</option>)}
          </select>
        </label>
        <label>판정
          <select className="input" aria-label="판정" value={verdict}
            onChange={(e) => { setSelected(null); setVerdict(e.target.value); setPage(0) }}>
            <option value="ALL">전체 판정</option>
            {Object.entries(VERDICTS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
          </select>
        </label>
      </div>
      {loading ? <p role="status">제출 기록을 불러오는 중이에요…</p>
        : error ? <div role="alert"><p className="error-text">{error}</p>
          <button className="btn" onClick={() => setRevision((v) => v + 1)}>다시 불러오기</button></div>
          : result && <>
            <p>전체 {result.totalCount}개 · 최근 제출 순</p>
            {result.items.length === 0 && <p className="card">조회할 제출 기록이 없어요.</p>}
            {result.items.map((item) => <article key={item.answerId} className="card result-row">
              <div className="row-between"><strong>{item.sessionTitle} · {item.topic}</strong>
                <span className="badge badge-gray">{VERDICTS[item.verdict]}</span></div>
              <h2>{item.question}</h2>
              {item.choices.length > 0 && <ol>{item.choices.map((choice, i) => <li key={i}>{choice}</li>)}</ol>}
              <p className="result-answer"><strong>내 답안: </strong>{item.type === 'CHOICE'
                ? item.choices[item.choiceIndex] ?? '선택한 보기를 확인할 수 없어요' : item.text}</p>
              <time className="muted small" dateTime={item.submittedAt}>제출 {date(item.submittedAt)}</time>
              <div className="result-practice">
                {item.practiceEligibility?.eligible === true && item.practiceEligibility.reason === null
                  ? <button className="btn" disabled={capability !== 'enabled'}
                      aria-expanded={selected === item.answerId}
                      onClick={() => { setPracticeNotice(''); setSelected(item.answerId) }}>변형 연습</button>
                  : <p className="muted small">{practiceReason(item.practiceEligibility?.reason)}</p>}
                {selected === item.answerId && <PracticePanel item={item}
                  onClose={() => setSelected(null)}
                  onRefresh={(message) => { setPracticeNotice(message); refresh() }} />}
              </div>
            </article>)}
            {result.totalPages > 0 && <nav className="results-pagination" aria-label="제출 기록 페이지">
              <button className="btn" disabled={page === 0} onClick={() => { setSelected(null); setPage((v) => v - 1) }}>이전</button>
              <span>{page + 1} / {result.totalPages} 페이지</span>
              <button className="btn" disabled={page + 1 >= result.totalPages} onClick={() => { setSelected(null); setPage((v) => v + 1) }}>다음</button>
            </nav>}
          </>}
    </div>
  )
}
