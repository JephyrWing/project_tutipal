import { useEffect, useRef, useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { api, ApiRequestError, AUTH_EXPIRED_EVENT, formatRetryTime, isQuotaError } from '../api/client'
import { sessions } from '../api/sessions'
import { createConversation, sendMessage } from '../api/conversations'
import { reviewApi } from '../api/review'
import { screenApi } from '../api/screen'

import { useSessionEvents } from '../api/realtime'
import { streamChat } from '../api/tutor'
import { createScreenAnalysis } from '../utils/screenAnalysis'
import { createWidgetChat } from '../utils/widgetChat'
import { createStoredWidgetChat } from '../utils/storedWidgetChat'
import { createStoredWidgetAdapter } from '../utils/storedWidgetAdapter'
import { widgetStorageContext } from '../utils/widgetStorageContext'
import { useRetryLock } from '../utils/useRetryLock'
import Icon from '../components/Icon'
import Mascot from '../components/Mascot'
import ScreenAnalysisDialog from '../components/ScreenAnalysisDialog'

/** 화면이 그대로면 서버를 부르지 않으므로, 40초마다 한 장 찍어 비교만 한다 */
const SUMMARY_EVERY_MS = 40_000

/**
 * 목업 07 캐릭터 위젯 (Electron 의 투명 · 항상 위 작은 창).
 * 화면 분석이 켜져 있으면 고른 창을 주기적으로 요약해 말풍선에 보여 주고(07),
 * "질문하기" 로 지금 화면에 대해 물어볼 수 있다(08). 이미지는 저장하지 않는다.
 */
export default function WidgetPage() {
  const navigate = useNavigate()
  const desktop = window.desktop
  const [settings, setSettings] = useState(null)
  const [paused, setPaused] = useState(false)
  const [asking, setAsking] = useState(false)
  const [question, setQuestion] = useState('')
  const [text, setText] = useState('')
  const [analysisResult, setAnalysisResult] = useState(null)
  const [analysisAccessError, setAnalysisAccessError] = useState('')
  const [detailOpen, setDetailOpen] = useState(false)
  const [mood, setMood] = useState('happy')
  /** 선택한 창이 닫히면 다시 선택해야 한다. */
  const [gone, setGone] = useState(false)
  const [suggestion, setSuggestion] = useState(null)
  const [chatting, setChatting] = useState(false)
  const [failedQuestion, setFailedQuestion] = useState(null)
  const [questionLock, lockQuestion] = useRetryLock()
  const lastQuestion = useRef('')
  const chat = useRef(null)
  const storage = useRef(null)
  const [storedView, setStoredView] = useState(null)
  const [preparing, setPreparing] = useState(false)
  const preparation = useRef(null)
  const boundary = useRef(0)
  const mode = useRef(null)
  const busy = () => !!preparation.current || !!chat.current?.busy() || !!storage.current?.view().busy || !!storage.current?.view().opening
  function invalidateChat() {
    boundary.current++
    preparation.current = null
    setPreparing(false)
    mode.current = null
    storage.current?.invalidate()
    chat.current?.reset()
  }

  const analysis = useRef(null)
  const [policySessionId, setPolicySessionId] = useState(null)
  /** 화면 요약 한도(429)로 멈춘 동안 보여 줄 다시 시작 시각 (표시용). */
  const autoQuotaAt = useRef(null)
  const showAutoPaused = () => {
    const at = autoQuotaAt.current ?? new Date(analysis.current.autoPausedUntil())
    setMood('curious')
    setText(`화면 요약 한도를 다 썼어요. ${formatRetryTime(at)} 이후에 다시 살펴볼게요`)
  }
  if (!analysis.current) analysis.current = createScreenAnalysis({
    capture: () => desktop.captureScreen(),
    describe: async (image, _question, signal) => {
      const context = await desktop.getWidgetChatContext()
      if (!context || (context.sessionId !== undefined && (!Number.isSafeInteger(context.sessionId) || context.sessionId < 1))) {
        throw new Error('학습 화면의 수업을 다시 확인해 주세요.')
      }
      return screenApi.describe(image, undefined, signal, context.sessionId)
    },
    checkTarget: (sourceId) => desktop.getScreenTargetStatus(sourceId),
    checkPolicy: async () => {
      const context = await desktop.getWidgetChatContext()
      if (!context || (context.sessionId !== undefined && (!Number.isSafeInteger(context.sessionId) || context.sessionId < 1))) {
        throw new Error('학습 화면의 수업을 다시 확인해 주세요.')
      }
      setPolicySessionId(context.sessionId ?? null)
      if (context.sessionId === undefined) return 'personal'
      const current = await sessions.get(context.sessionId)
      if (current?.ended) throw new ApiRequestError({ status: 410, message: '수업이 종료됐어요' })
      if (current?.id !== context.sessionId || !['STUDENT', 'TEACHER'].includes(current.myRole) || typeof current.hideAnswers !== 'boolean') {
        throw new Error('수업의 화면 분석 권한을 확인하지 못했어요.')
      }
      return JSON.stringify([current.id, current.myRole, current.hideAnswers])
    },
    onResult: result => {
      setAnalysisResult(result)
    },
    onInvalidate: () => { void desktop?.cancelScreenCapture?.(); invalidateChat(); setDetailOpen(false); setFailedQuestion(null); lastQuestion.current = ''; setText(''); setSuggestion(null); setAsking(false); setQuestion(''); setMood('happy') },
    observe: (summary, seconds, observationId) => reviewApi.observe(summary, seconds, observationId),
    onAnswer: (answer) => { if (!busy()) { setText(answer); setMood('happy') } },
    onSuggestion: setSuggestion,
    onGone: (closed) => {
      setGone(closed)
      if (!closed) setSettings(null)
      if (closed) { setMood('curious'); setText('보던 창이 닫혔어요. 볼 창을 다시 골라 주세요.') }
    },
    // 멈춘 동안 다음 주기(창을 다시 고른 뒤 · 질문 답을 보여 준 뒤 포함)마다 안내를 다시 띄운다
    onPaused: showAutoPaused,
    onError: (error, asked) => {
      setDetailOpen(false)
      if (error instanceof ApiRequestError && error.status === 401) { expireAnalysis(); return }
      if (error instanceof ApiRequestError && [403, 404, 410].includes(error.status)) {
        setAnalysisAccessError(error.message)
        expireAnalysis()
        return
      }
      if (!asked && error instanceof ApiRequestError && error.status === 503) return
      if (isQuotaError(error)) {
        // 자동 요약은 엔진이 기다릴 시간만큼 멈췄다가 스스로 다시 시작하고, 질문 한도는 자동 요약에 영향을 주지 않는다.
        if (!asked) {
          autoQuotaAt.current = error.retryAt
          showAutoPaused()
          return
        }
        setMood('curious')
        setText(`질문 한도를 다 썼어요. ${formatRetryTime(error.retryAt)} 이후 다시 물어봐 주세요`)
        return
      }
      setMood('curious')
      setText(error instanceof ApiRequestError && error.status === 401
        ? '메인 창에서 로그인하면 화면을 같이 볼 수 있어요.'
        : error instanceof Error ? error.message : '지금은 화면을 보지 못했어요')
    },
  })
  if (!chat.current) chat.current = createWidgetChat({
    getContext: () => desktop.getWidgetChatContext(),
    getSummary: () => analysis.current.summaryForChat(),
    stream: streamChat,
    onBusy: setChatting,
    onStart: value => { lastQuestion.current = value; setFailedQuestion(null); setSuggestion(null); setText('화면을 보면서 생각하는 중…'); setMood('think') },
    onDelta: answer => { setText(answer); setMood('talk') },
    onDone: answer => { setText(answer || '답변 내용이 도착하지 않았어요.'); setMood('happy') },
    onError: error => {
      if (error instanceof ApiRequestError && error.status === 401) { expireAnalysis(); return }
      setFailedQuestion(lastQuestion.current)
      setMood('curious')
      if (isQuotaError(error)) {
        lockQuestion(error)
        setText(`질문 한도를 다 썼어요. ${formatRetryTime(error.retryAt)} 이후 다시 물어봐 주세요`)
      } else setText(error instanceof ApiRequestError && error.status === 401
        ? '메인 창에서 로그인하면 질문할 수 있어요.'
        : error instanceof Error ? error.message : '답변하지 못했어요.')
    },
  })
  if (!storage.current) storage.current = createStoredWidgetAdapter({
    createChat: callbacks => createStoredWidgetChat({ ...callbacks, createConversation, sendMessage,
      onError: error => {
        callbacks.onError(error)
        if (isQuotaError(error)) lockQuestion(error)
        if ([401, 403, 404, 410].includes(error?.status)) failStorage(error)
      },
    }),
    getSummary: async context => {
      const ownBoundary = boundary.current
      try {
        const settings = await desktop.getScreenSettings()
        if (!settings?.enabled || settings.sourceId !== context.windowId) throw new Error('선택 창이 바뀌었어요.')
        const current = await readStorageContext()
        if (String(current.userId) !== String(context.userId) || current.role !== context.role
            || current.topic?.trim() !== context.topic || current.windowId !== context.windowId
            || String(current.sessionId ?? '') !== String(context.sessionId ?? '')) throw new Error('학습 맥락이 바뀌었어요.')
        return await analysis.current.summaryForChat()
      } catch (error) { if (ownBoundary === boundary.current) failStorage(error); throw error }
    },
    openConversation: id => desktop.openConversation(id),
    onChange: value => {
      setStoredView(value)
      if (value.stage === 'detached') { setQuestion(''); setFailedQuestion(null); lastQuestion.current = ''; setText('') }
      if (value.text) { setText(value.text); setMood(value.busy ? 'talk' : 'happy') }
      if (value.stage === 'sending') { setText('저장을 확인하며 생각하는 중…'); setMood('think') }
      if (value.stage === 'stopped') { setText('답변을 중지했어요.'); setMood('curious') }
      if (value.error) { setText(value.error); setMood('curious') }
    },
  })

  async function readStorageContext() {
    const [navigation, me, settings] = await Promise.all([desktop.getWidgetChatContext(), api.me(), desktop.getScreenSettings()])
    const session = navigation?.mode === 'session' ? await sessions.get(navigation.sessionId) : null
    return widgetStorageContext({ navigation, me, settings, session })
  }

  function failStorage(error) {
    setAsking(false)
    setDetailOpen(false)
    setAnalysisAccessError(error instanceof Error ? error.message : '학습 맥락을 확인하지 못했어요.')
    if ([401, 403, 404, 410].includes(error?.status)) expireAnalysis()
  }

  function expireAnalysis() {
    analysis.current.setRunning(false)
    analysis.current.reset()
    setSettings(null)
    void desktop?.stopScreenAnalysis?.().catch(() => undefined)
  }

  useEffect(() => {
    document.documentElement.classList.add('transparent')
    window.addEventListener(AUTH_EXPIRED_EVENT, expireAnalysis)
    return () => { document.documentElement.classList.remove('transparent'); window.removeEventListener(AUTH_EXPIRED_EVENT, expireAnalysis) }
  }, [])

  // 화면 분석 설정 (메인 창에서 바꾸면 알려 줌)
  useEffect(() => {
    if (!desktop) return
    let active = true
    let loadRevision = 0
    const load = () => {
      const ownRevision = ++loadRevision
      return desktop.getScreenSettings().then((value) => {
        if (active && ownRevision === loadRevision) {
          setSettings(value)
          if (value?.enabled) setAnalysisAccessError('')
        }
      }, () => { if (active && ownRevision === loadRevision) setSettings(null) })
    }
    load()
    desktop.getReviewDeletionState().then(value => { if (active) analysis.current.deletion(value) })
    const unsubscribe = desktop.onScreenSettingsChanged(() => {
      analysis.current.setRunning(false)
      analysis.current.reset()
      setSettings(null)
      setGone(false)
      load()
    })
    const reviewUnsubscribe = desktop.onReviewDeletionChanged(value => analysis.current.deletion(value))
    const contextUnsubscribe = desktop.onWidgetChatContextChanged(() => {
      setAnalysisAccessError('')
      analysis.current.reset()
      // Main navigation after consent can cancel the first capture. Refresh the
      // new context immediately rather than leaving it idle until the next tick.
      void analysis.current.look()
    })
    return () => {
      active = false
      analysis.current.setRunning(false)
      unsubscribe()
      reviewUnsubscribe()
      contextUnsubscribe()
    }
  }, [desktop])

  const watching = !!settings?.enabled && !paused && !gone
  useEffect(() => {
    analysis.current.setRunning(watching)
    if (!watching || asking) return
    if (!busy()) void analysis.current.look()
    const timer = setInterval(() => {
      if (busy()) void analysis.current.summaryForChat().catch(() => undefined)
      else void analysis.current.look()
    }, SUMMARY_EVERY_MS)
    return () => clearInterval(timer)
  }, [watching, asking, settings])

  async function onAsk(e) {
    e.preventDefault()
    const q = question.trim()
    if (!q || busy() || questionLock) return
    const ticket = { boundary: boundary.current }
    preparation.current = ticket
    setPreparing(true)
    setAnalysisAccessError('')
    try {
      const context = await readStorageContext()
      if (preparation.current !== ticket || ticket.boundary !== boundary.current) return
      mode.current = context.mode
      setAsking(false)
      setQuestion('')
      setFailedQuestion(null)
      preparation.current = null
      setPreparing(false)
      if (context.mode === 'teacher') {
        storage.current.invalidate()
        lastQuestion.current = q
        await chat.current.ask(q)
      } else {
        if (!storage.current.setContext(context)) throw new Error('저장할 학습 맥락을 확인해 주세요.')
        lastQuestion.current = q
        storage.current.setDraft(q)
        await storage.current.send()
      }
    } catch (error) {
      if (ticket.boundary !== boundary.current) return
      storage.current.invalidate()
      failStorage(error)
      setMood('curious')
    } finally {
      if (preparation.current === ticket) { preparation.current = null; setPreparing(false) }
    }
  }

  function openAsk() {
    if (busy()) return
    // 화면 분석이 꺼져 있으면 일반 챗봇으로
    if (!settings?.enabled || paused || gone) {
      if (desktop) desktop.openChat()
      else navigate('/chat')
      return
    }
    setAsking(true)
  }

  function togglePause() {
    analysis.current.setRunning(paused)
    setPaused((active) => !active)
  }

  async function openDetail() {
    // Validate the target again; a closed/replaced window must not reopen old text.
    try {
      const current = await analysis.current.resultForDisplay()
      if (current) { setAsking(false); setDetailOpen(true) }
    } catch { setDetailOpen(false) }
  }

  const questionForm = (
    <form className="widget-ask" onSubmit={(e) => void onAsk(e)}>
      <input value={question} onChange={(e) => setQuestion(e.target.value)} maxLength={500}
        placeholder="지금 화면에 대해 물어보세요" autoFocus={!detailOpen} aria-label="화면 질문" />
      <button className="btn btn-primary btn-sm" disabled={!question.trim() || chatting || preparing || storedView?.busy || storedView?.opening || !!questionLock}>보내기</button>
      {!detailOpen && <button type="button" className="btn btn-sm" onClick={() => setAsking(false)} aria-label="취소">✕</button>}
    </form>
  )
  const chatActions = <>
    {(chatting || preparing || storedView?.busy) && <button className="btn btn-sm" onClick={() => {
      if (preparation.current) { preparation.current = null; setPreparing(false); setAsking(false); setQuestion(''); setText('답변을 중지했어요.'); return }
      if (mode.current !== 'teacher') { storage.current.stop(); return }
      const value = lastQuestion.current
      chat.current.reset(); setFailedQuestion(value); setText('답변을 중지했어요.'); setMood('curious')
    }}>답변 중지</button>}
    {!chatting && failedQuestion && <button className="btn btn-sm" disabled={preparing || storedView?.busy || storedView?.opening || !!questionLock}
      onClick={() => { if (!questionLock && !busy()) void chat.current.ask(failedQuestion) }}>질문 다시 시도</button>}
    {storedView?.canRetry && <button className="btn btn-sm" disabled={preparing || !!questionLock} onClick={() => { if (!questionLock && !busy()) void storage.current.retry() }}>질문 다시 시도</button>}
    {mode.current !== 'teacher' && (storedView?.saved || storedView?.stage === 'unconfirmed') && <p role="status">{storedView.saved ? '대화 저장 확인됨' : '답변 저장을 확인하지 못했어요.'}</p>}
    {storedView?.saved && <>
      <button className="btn btn-sm" disabled={preparing || chatting || !storedView.canOpen} onClick={() => { if (!busy()) void storage.current.openRecord() }}>이 대화 기록 열기</button>
      <small>기록에는 대화 본문이 표시돼요. 과거 출처·도움 추천은 복원되지 않아요.</small>
    </>}
  </>

  const off = !settings?.enabled
  const message = analysisAccessError || (off
    ? '화면 분석을 켜면 보고 있는 창을 요약해 드려요. 궁금한 건 질문하기!'
    : paused
      ? '화면 분석을 잠시 멈췄어요. 다시 켜려면 ▶ 를 눌러 주세요.'
      : text || '화면을 살펴보는 중이에요…')

  return (
    <div className="widget">
      {policySessionId && <ScreenPolicyEvents sessionId={policySessionId} invalidate={() => analysis.current.reset()} />}
      <div className="widget-bubble">
        {/* Shrinks and scrolls inside the bubble so the status row below always stays in the window. */}
        <div className="widget-body">
          {suggestion && !asking ? (
            <div className="widget-suggest">
              <p className="widget-text"><b>이 내용 자주 보셨네요, 자세히 설명해 드릴까요?</b></p>
              <div className="widget-row">
                <button className="btn btn-primary btn-sm" onClick={() => { desktop?.openReview(suggestion.id); setSuggestion(null) }}>설명 듣기</button>
                <button className="btn btn-sm" onClick={() => setSuggestion(null)}>나중에</button>
              </div>
            </div>
          ) : asking ? (
            questionForm
          ) : (
            <p className="widget-text" aria-live="polite">{message}</p>
          )}
          <div className="widget-actions">
            {!detailOpen && chatActions}
            {watching && analysisResult && <button className="btn btn-sm" onClick={() => void openDetail()}>자세히 보기</button>}
          </div>
        </div>
        <div className="widget-row">
          <span className="widget-status">
            <span className={off || paused || gone ? 'dot off' : 'dot'} /> {off ? '꺼짐' : gone ? '창 종료' : paused ? '일시정지' : 'AI 보는 중'}
          </span>
          {off || gone ? (
            <button className="btn btn-sm" onClick={() => desktop?.openScreenConsent()}>{off ? '화면 분석 켜기' : '창 다시 고르기'}</button>
          ) : (
            <button className="btn btn-sm" onClick={togglePause} aria-label={paused ? '다시 시작' : '일시정지'}>
              <Icon name={paused ? 'play' : 'pause'} size={16} /> {paused ? '다시' : '일시정지'}
            </button>
          )}
          <button className="btn btn-primary btn-sm" onClick={openAsk} disabled={chatting || preparing || storedView?.busy || storedView?.opening}>
            <Icon name="chat" size={16} /> 질문하기
          </button>
        </div>
      </div>
      <div className="widget-mascot" title="끌어서 옮기기">
        <Mascot mood={off || paused || gone ? 'sleep' : mood} size={110} float={!paused && !off && !gone} />
      </div>
      <ScreenAnalysisDialog open={detailOpen} result={analysisResult} onClose={() => setDetailOpen(false)}>
        <h3>화면에 대해 질문하기</h3>
        {questionForm}
        {lastQuestion.current && <p className="screen-analysis-answer" aria-live="polite">{text}</p>}
        {chatActions}
      </ScreenAnalysisDialog>
    </div>
  )
}

/** Notifications invalidate immediately; REST is authoritative on the next use/tick. */
function ScreenPolicyEvents({ sessionId, invalidate }) {
  const callback = useRef(invalidate)
  callback.current = invalidate
  const connected = useSessionEvents(sessionId, false, event => {
    if (['settings', 'ended', 'removed', 'reconnect'].includes(event.type)) callback.current()
  })
  const wasConnected = useRef(false)
  useEffect(() => {
    if (wasConnected.current && !connected) callback.current()
    wasConnected.current = connected
  }, [connected])
  return null
}
