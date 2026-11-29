const positiveId = value => {
  if (typeof value === 'number' && !Number.isSafeInteger(value)) return null
  if (!['number', 'string'].includes(typeof value)) return null
  const id = String(value)
  return /^[1-9][0-9]{0,18}$/.test(id) && BigInt(id) <= 9223372036854775807n ? id : null
}

function storageContext(value) {
  const userId = positiveId(value?.userId)
  const topic = typeof value?.topic === 'string' ? value.topic.trim() : ''
  if (!userId || !topic || topic.length > 30 || typeof value?.windowId !== 'string'
      || !value.windowId.trim() || value.analysisActive !== true) return null
  const personal = value.mode === 'personal' && ['USER', 'ADMIN'].includes(value.role) && value.sessionId == null
  const sessionId = positiveId(value.sessionId)
  const student = value.mode === 'student' && value.role === 'STUDENT' && sessionId && Number.isSafeInteger(Number(sessionId))
  if (!personal && !student) return null
  return Object.freeze({ userId, role: value.role, topic, windowId: value.windowId,
    ...(student ? { sessionId: Number(sessionId) } : {}) })
}

/** Pure UI adapter. Inject PR109's factory and PR111's ID-only IPC; no app wiring or network here. */
export function createStoredWidgetAdapter({ createChat, getSummary, openConversation, onChange = () => {} }) {
  let epoch = 0
  let context = null
  let contextKey = null
  let chat = null
  let flight = null
  let opening = null
  let draft = ''
  let text = ''
  let error = ''
  let stage = 'detached'
  let recordId = null

  function view() {
    const busy = !!flight
    const locked = busy || !!opening
    const question = draft.trim()
    return Object.freeze({ stage, draft, text, error, conversationId: recordId,
      saved: recordId !== null, busy, opening: !!opening,
      canSend: !!context && !locked && !!question && question.length <= 500,
      canRetry: !!context && !locked && !!chat?.canRetry(),
      canStop: busy, canOpen: !!context && !locked && recordId !== null })
  }
  const publish = () => onChange(view())

  function invalidate() {
    epoch++
    const old = chat
    chat = null
    context = null
    contextKey = null
    flight = null
    opening = null
    draft = ''; text = ''; error = ''; recordId = null; stage = 'detached'
    old?.invalidate()
    publish()
  }

  function setContext(input) {
    const next = storageContext(input)
    if (!next) { invalidate(); return false }
    const key = JSON.stringify(next)
    if (key === contextKey) return true
    invalidate()
    context = next
    contextKey = key
    const own = epoch
    const current = () => epoch === own && context === next
    chat = createChat({
      getContext: async () => {
        if (!current()) throw new Error('학습 맥락이 바뀌었어요.')
        return next
      },
      getSummary: async () => {
        if (!current()) throw new Error('학습 맥락이 바뀌었어요.')
        let summary
        try { summary = await getSummary(next) }
        catch (value) { if (current()) invalidate(); throw value }
        if (!current()) throw new Error('학습 맥락이 바뀌었어요.')
        return summary
      },
      onBusy: () => { if (current()) publish() },
      onStart: () => {
        if (!current()) return
        text = ''; error = ''; recordId = null; stage = 'sending'; publish()
      },
      onDelta: value => { if (current()) { text = value; stage = 'streaming'; publish() } },
      onSaved: value => {
        if (!current()) return
        const id = positiveId(value?.conversationId)
        if (!id || !positiveId(value?.saved?.userMessageId) || !positiveId(value?.saved?.assistantMessageId)) return
        recordId = id; text = value.text; stage = 'saved'; publish()
      },
      onDone: value => { if (current() && recordId) { text = value.text; stage = 'saved'; publish() } },
      onError: value => {
        if (!current()) return
        if ([401, 403, 404, 410].includes(value?.status)) {
          invalidate()
          error = value.message; stage = 'detached'; publish()
          return
        }
        error = value instanceof Error ? value.message : '처리하지 못했어요.'
        stage = recordId ? 'saved_error' : 'unconfirmed'
        publish()
      },
      // The manager also invokes this on its first scope setup. Do not invalidate the adapter's epoch here.
      onInvalidate: () => { if (current()) { recordId = null; text = ''; error = ''; stage = 'idle'; publish() } },
      onStopped: () => { if (current()) { stage = recordId ? 'saved' : 'stopped'; publish() } },
    })
    stage = 'idle'
    publish()
    return true
  }

  async function run(retry) {
    if (!(retry ? view().canRetry : view().canSend)) return false
    const manager = chat
    const item = { epoch }
    const question = draft.trim()
    flight = item
    error = ''; recordId = null; text = ''; stage = 'sending'
    if (!retry) draft = ''
    publish()
    try {
      if (flight !== item || epoch !== item.epoch) return false
      const result = await (retry ? manager.retry() : manager.ask(question))
      return flight === item && epoch === item.epoch ? result : false
    } catch (value) {
      if (flight === item) { error = value instanceof Error ? value.message : '처리하지 못했어요.'; stage = recordId ? 'saved_error' : 'unconfirmed' }
      return false
    } finally {
      if (flight === item) { flight = null; publish() }
    }
  }

  async function openRecord() {
    if (!view().canOpen) return false
    const item = { epoch, id: recordId }
    opening = item
    stage = 'opening'; error = ''; publish()
    try {
      if (opening !== item || epoch !== item.epoch) return false
      const result = await openConversation(item.id)
      if (opening !== item || epoch !== item.epoch) return false
      if (result?.opened !== true) throw new Error('대화 기록을 열었는지 확인하지 못했어요.')
      // Opening Main's record page detaches the widget; never infer a new personal scope from that route.
      invalidate()
      return true
    } catch (value) {
      if (opening === item) {
        stage = 'open_error'; error = value instanceof Error ? value.message : '대화 기록을 열지 못했어요.'
      }
      return false
    } finally {
      if (opening === item) { opening = null; publish() }
    }
  }

  return {
    view, setContext, invalidate, openRecord,
    setDraft(value) { draft = typeof value === 'string' ? value : ''; publish() },
    send: () => run(false), retry: () => run(true),
    stop() {
      if (!flight) return
      flight = null
      chat.stop()
      stage = recordId ? 'saved' : 'stopped'
      publish()
    },
  }
}
