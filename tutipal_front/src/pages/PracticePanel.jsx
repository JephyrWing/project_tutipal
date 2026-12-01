import { useEffect, useRef, useState } from 'react'
import { formatRetryTime, isQuotaError } from '../api/client'
import { streamChat, tutorCapabilities } from '../api/tutor'

const REQUEST = [{ role: 'user', content: '이 오답과 같은 개념을 연습할 변형 문제를 만들어 주세요.' }]
const ACCESS_ERRORS = {
  401: '로그인 상태를 확인하고 다시 이용해 주세요.',
  403: '이 수업의 연습 권한을 확인할 수 없어요.',
  404: '연습할 문항을 찾을 수 없어요.',
  409: '이 문항은 현재 연습할 수 없어요. 최신 제출 기록을 확인해 주세요.',
  410: '이 수업이 종료됐어요.',
}

function readVariant(event) {
  const question = event?.variant
  if (event?.route !== 'variant' || !question || typeof question.question !== 'string' || !question.question.trim()) return null
  if (question.type === 'CHOICE') {
    if (!Array.isArray(question.choices) || question.choices.length < 2
      || !question.choices.every((choice) => typeof choice === 'string' && choice.trim())) return null
  } else if (question.type !== 'TEXT') {
    return null
  }
  return { question, hidden: event.answerHidden !== false }
}

function VariantQuestion({ result }) {
  const { question, hidden } = result
  const choice = question.type === 'CHOICE'
  const answer = choice && Number.isInteger(question.answerIndex) ? question.choices[question.answerIndex] : question.modelAnswer
  return <>
    {/* PM 결정(2026-12-01, PT-89): 변형 검증을 정답·해설 일치만 보도록 완화했으므로 학생에게 오류 가능성을 알린다. */}
    <p className="muted" role="note">AI가 만든 연습 문제라 정답이나 해설이 틀릴 수 있어요. 이상하면 선생님께 확인해 주세요.</p>
    <p>{question.question}</p>
    {choice ? <fieldset>
      <legend>보기 선택</legend>
      {question.choices.map((option, index) => <label key={index}>
        <input type="radio" name="practice-choice" value={index} /> {option}
      </label>)}
    </fieldset> : <label>연습 답안<textarea className="input" rows={3} /></label>}
    {hidden ? <p className="muted">수업 설정에 따라 정답과 해설을 표시하지 않아요.</p>
      : (typeof answer === 'string' || typeof question.explanation === 'string') && <details>
        <summary>정답과 해설 보기</summary>
        {typeof answer === 'string' && <p><strong>정답: </strong>{answer}</p>}
        {typeof question.explanation === 'string' && <p><strong>해설: </strong>{question.explanation}</p>}
      </details>}
  </>
}

export default function PracticePanel({ item, onClose, onRefresh }) {
  const request = useRef(null)
  const [state, setState] = useState({ kind: 'idle' })
  useEffect(() => () => request.current?.abort(), [])

  function stop() {
    request.current?.abort()
    request.current = null
    setState({ kind: 'stopped' })
  }

  async function generate() {
    if (request.current) return
    const controller = new AbortController()
    request.current = controller
    const { signal } = controller
    let event
    setState({ kind: 'generating' })
    try {
      const capability = await tutorCapabilities(signal)
      signal.throwIfAborted()
      if (!capability.agent || !capability.variant) {
        onRefresh('변형 연습 기능이 꺼져 있어요.')
        return
      }
      // Only the IDs and fixed prompt are submitted. Spring rechecks the latest verdict and role.
      await streamChat('변형 연습', REQUEST, () => {}, signal, item.sessionId, undefined,
        (next) => { event = next }, { variantQuizId: item.quizId })
      signal.throwIfAborted()
      const result = readVariant(event)
      if (result) setState({ kind: 'success', result })
      else setState({ kind: 'failed', message: '검증을 통과한 변형 문제를 받지 못했어요.',
        retryable: event?.route === 'variant' && event.variant === null && event.retryable === true })
    } catch (error) {
      if (signal.aborted) return
      if (error.status === 503 && error.code === 'VARIANT_DISABLED') {
        onRefresh('변형 연습 기능이 꺼져 있어요.')
      } else if (ACCESS_ERRORS[error.status]) {
        onRefresh(ACCESS_ERRORS[error.status])
      } else {
        const message = isQuotaError(error)
          ? `AI 사용 한도에 도달했어요. ${formatRetryTime(error.retryAt)} 이후에 다시 이용해 주세요.`
          : error.message || '변형 문제를 만들지 못했어요.'
        setState({ kind: 'failed', message })
      }
    } finally {
      if (request.current === controller) request.current = null
    }
  }

  return <section className="practice-panel" aria-label="변형 연습">
    <h3>변형 연습</h3>
    {state.kind === 'generating' && <p role="status">변형 문제를 만들고 있어요…</p>}
    {state.kind === 'stopped' && <p role="status">문제 만들기를 중지했어요.</p>}
    {state.kind === 'failed' && <p role="alert" className="error-text">{state.message}</p>}
    {state.kind === 'success' && <VariantQuestion result={state.result} />}
    <div className="practice-actions">
      {['idle', 'stopped'].includes(state.kind) && <button className="btn" onClick={generate}>문제 만들기</button>}
      {state.kind === 'generating' && <button className="btn" onClick={stop}>중지</button>}
      {state.retryable && <button className="btn" onClick={generate}>다시 만들기</button>}
      <button className="btn" onClick={onClose}>연습 닫기</button>
    </div>
  </section>
}
