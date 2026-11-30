import { boundedScreenSummary } from './screenSummary.js'

const idOf = value => /^[1-9]\d*$/.test(String(value ?? '')) ? String(value) : null
const savedOf = value => idOf(value?.userMessageId) && idOf(value?.assistantMessageId) ? value : null

/** UI adapter supplies authenticated identity/role and the consented window, never a permission grant. */
function contextOf(value) {
  if (!idOf(value?.userId) || typeof value?.windowId !== 'string' || !value.windowId
      || typeof value?.topic !== 'string' || !value.topic.trim() || value.topic.trim().length > 30
      || !['USER', 'ADMIN', 'STUDENT'].includes(value.role)) throw new Error('저장할 학습 맥락을 다시 확인해 주세요')
  const sessionId = value.sessionId == null ? null : idOf(value.sessionId)
  if ((value.role === 'STUDENT' || value.sessionId != null)
      && (!sessionId || !Number.isSafeInteger(Number(sessionId)) || value.role !== 'STUDENT')) {
    throw new Error('학생으로 참여한 수업을 다시 확인해 주세요')
  }
  const topic = value.topic.trim()
  return { key: JSON.stringify([String(value.userId), sessionId, topic, value.windowId]),
    create: sessionId ? { sessionId: Number(sessionId) } : { topic } }
}

/**
 * PT-124 independent storage controller. No renderer/IPC, persistence, auto send, restore or delete.
 * create/send have the API signatures in conversations.js. Call invalidate() synchronously on lifecycle changes.
 * The UI must derive getContext() from real auth/session/consent state and getSummary() from target validation.
 */
export function createStoredWidgetChat({ getContext, getSummary, createConversation, sendMessage,
  newMessageId = () => crypto.randomUUID(), onBusy = () => {}, onStart = () => {}, onDelta = () => {},
  onSaved = () => {}, onDone = () => {}, onError = () => {}, onInvalidate = () => {}, onStopped = () => {} }) {
  let scope = null
  let conversationId = null
  let retryTurn = null
  let flight = null

  function invalidate() {
    const old = flight
    flight = null
    scope = null
    conversationId = null
    retryTurn = null
    old?.controller.abort()
    onBusy(false)
    onInvalidate()
  }

  function stop() {
    const old = flight
    if (!old) return
    flight = null
    old.controller.abort()
    onBusy(false)
    // A saved receipt is final even if done was lost. Without it, retain the same retry snapshot.
    onStopped({ saved: !!old.saved })
  }

  async function run(input, retryOnly) {
    if (flight) return false
    const question = typeof input === 'string' ? input.trim() : ''
    if (!question || question.length > 500) return false
    const item = { controller: new AbortController(), saved: null }
    flight = item
    const current = () => flight === item && !item.controller.signal.aborted
    onBusy(true)
    try {
      let context
      try { context = contextOf(await getContext()) }
      catch (error) {
        if (current()) { invalidate(); onError(error) }
        return false
      }
      if (!current()) return false
      if (scope !== context.key) {
        scope = context.key
        conversationId = null
        retryTurn = null
        onInvalidate()
      }
      if (retryOnly && !retryTurn) return false
      // Re-check consent/target even on retry; only a fresh question uses the returned new summary.
      let summary
      try { summary = await getSummary() }
      catch (error) {
        if (current()) { invalidate(); onError(error) }
        return false
      }
      if (!current()) return false
      let turn = retryTurn?.question === question ? retryTurn : null
      if (!turn) {
        turn = { question, key: newMessageId(), summary: boundedScreenSummary(summary) }
      }
      retryTurn = turn
      onStart(question)
      if (!current()) return false
      if (!conversationId) {
        const created = await createConversation(context.create, item.controller.signal)
        if (!current()) return false
        const id = idOf(created?.id)
        if (!id) throw new Error('대화 번호를 확인하지 못했어요. 기록을 확인해 주세요')
        conversationId = id
      }
      // A slow creation must not send into the old account/window if the adapter changed meanwhile.
      let latest
      try {
        await getSummary() // target may have closed while the creation request was in progress
        latest = contextOf(await getContext())
      } catch (error) {
        if (current()) { invalidate(); onError(error) }
        return false
      }
      if (!current()) return false
      if (latest.key !== scope) { invalidate(); return false }
      let answer = ''
      const receipt = value => {
        if (!current()) return
        const saved = savedOf(value)
        if (!saved) throw new Error('저장 확인을 읽지 못했어요. 같은 질문으로 다시 확인해 주세요')
        if (item.saved) return
        item.saved = saved
        retryTurn = null
        if (typeof saved.answer === 'string') answer = saved.answer
        onSaved({ conversationId, saved, text: answer })
      }
      const result = await sendMessage(conversationId, turn.question, {
        onDelta: delta => { if (current()) { answer += delta; onDelta(answer) } },
        onSaved: receipt,
      }, item.controller.signal, turn.key, { screenSummary: turn.summary })
      if (!current()) return false
      if (!item.saved && result?.saved) receipt(result.saved)
      if (!item.saved) throw new Error('답변은 도착했지만 저장을 확인하지 못했어요. 같은 질문으로 다시 확인해 주세요')
      onDone({ conversationId, saved: item.saved, text: result?.text ?? answer })
      return true
    } catch (error) {
      if (!current()) return false
      if ([401, 403, 404, 410].includes(error?.status)) {
        invalidate() // denied/deleted context is never silently recreated as a personal conversation
      }
      onError(error)
      return false
    } finally {
      if (flight === item) { flight = null; onBusy(false) }
    }
  }

  return {
    ask: input => run(input, false),
    retry: () => retryTurn ? run(retryTurn.question, true) : Promise.resolve(false),
    stop,
    invalidate,
    busy: () => flight !== null,
    canRetry: () => !flight && !!retryTurn,
    conversationId: () => conversationId,
  }
}
