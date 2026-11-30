import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createStoredWidgetChat } from '../src/utils/storedWidgetChat.js'

const saved = { userMessageId: '11', assistantMessageId: '12' }
const deferred = () => { let resolve, reject; const promise = new Promise((a, b) => { resolve = a; reject = b }); return { promise, resolve, reject } }
const tick = () => new Promise(resolve => setImmediate(resolve))
function fixture(overrides = {}) {
  const data = { context: { userId: 1, role: 'USER', topic: '수학', windowId: 'window:1' }, summary: '요약 A',
    creates: [], sends: [], done: [], saved: [], errors: [], delta: [], busy: [], invalidated: 0, stopped: [], key: 0 }
  const manager = createStoredWidgetChat({
    getContext: async () => data.context, getSummary: async () => data.summary,
    createConversation: async (...args) => { data.creates.push(args); return { id: '31' } },
    sendMessage: async (...args) => { data.sends.push(args); args[2].onDelta('답'); args[2].onSaved(saved); return { text: '답', saved } },
    newMessageId: () => `key-${++data.key}`,
    onDone: value => data.done.push(value), onSaved: value => data.saved.push(value),
    onError: value => data.errors.push(value), onDelta: value => data.delta.push(value),
    onBusy: value => data.busy.push(value), onInvalidate: () => data.invalidated++, onStopped: value => data.stopped.push(value),
    ...overrides,
  })
  return { data, manager }
}

test('no automatic creation; same context reuses conversation ID, new questions use new keys', async () => {
  const { data: d, manager: m } = fixture()
  assert.equal(d.creates.length, 0)
  assert.equal(await m.ask('첫 질문'), true)
  d.summary = '요약 B'
  assert.equal(await m.ask('다음 질문'), true)
  assert.equal(d.creates.length, 1)
  assert.deepEqual(d.creates[0][0], { topic: '수학' })
  assert.deepEqual(d.sends.map(x => [x[0], x[4], x[5].screenSummary]), [['31', 'key-1', '요약 A'], ['31', 'key-2', '요약 B']])
  assert.equal(m.conversationId(), '31')
  assert.equal(m.canRetry(), false)
})

test('student context creates a session conversation without client topic override', async () => {
  const { data: d, manager: m } = fixture()
  d.context = { ...d.context, role: 'STUDENT', sessionId: 5 }
  await m.ask('질문')
  assert.deepEqual(d.creates[0][0], { sessionId: 5 })
})

test('duplicate clicks during creation do not create or send a second request', async () => {
  const gate = deferred(); let count = 0
  const { data: d, manager: m } = fixture({ createConversation: async () => { count++; return gate.promise } })
  const one = m.ask('질문'); await tick()
  assert.equal(await m.ask('질문'), false)
  assert.equal(await m.retry(), false)
  gate.resolve({ id: '31' }); assert.equal(await one, true)
  assert.equal(count, 1); assert.equal(d.sends.length, 1)
})

test('saved missing after visible answer is not success; explicit retry keeps ID key and old summary', async () => {
  let first = true; const sends = []
  const { data: d, manager: m } = fixture({ sendMessage: async (...args) => {
    sends.push(args); args[2].onDelta('보인 답')
    if (first) { first = false; return { text: '보인 답', saved: null } }
    args[2].onSaved(saved); return { text: '저장 답', saved }
  } })
  assert.equal(await m.ask('질문'), false)
  assert.equal(d.done.length, 0); assert.equal(m.canRetry(), true)
  d.summary = '갱신된 요약'
  assert.equal(await m.retry(), true)
  assert.deepEqual(sends.map(x => [x[0], x[1], x[4], x[5]]), [['31', '질문', 'key-1', { screenSummary: '요약 A' }], ['31', '질문', 'key-1', { screenSummary: '요약 A' }]])
  assert.equal(d.creates.length, 1); assert.equal(d.done.length, 1)
})

test('transport failure then same question ask uses the same snapshot; different question gets a new key', async () => {
  const sends = []
  const { data: d, manager: m } = fixture({ sendMessage: async (...a) => { sends.push(a); throw new Error('offline') } })
  await m.ask('질문'); d.summary = '새 요약'; await m.ask('질문'); await m.ask('다른 질문')
  assert.deepEqual(sends.map(x => [x[4], x[5].screenSummary]), [['key-1', '요약 A'], ['key-1', '요약 A'], ['key-2', '새 요약']])
  assert.equal(d.creates.length, 1)
})

test('saved receipt without done still prevents retry and uses replacement answer', async () => {
  const receipt = { ...saved, answer: '서버에 먼저 저장된 답', replaced: true }
  const { data: d, manager: m } = fixture({ sendMessage: async (_id, _q, handlers) => {
    handlers.onDelta('다른 답'); handlers.onSaved(receipt); return { text: receipt.answer, saved: receipt }
  } })
  assert.equal(await m.ask('질문'), true)
  assert.equal(d.saved[0].text, receipt.answer); assert.equal(d.done[0].text, receipt.answer)
  assert.equal(m.canRetry(), false)
})

test('malformed saved is not accepted as completion', async () => {
  const { data: d, manager: m } = fixture({ sendMessage: async () => ({ text: '답', saved: {} }) })
  assert.equal(await m.ask('질문'), false); assert.equal(d.done.length, 0); assert.equal(m.canRetry(), true)
})

test('stop before saved keeps retry and ignores late events and resolution', async () => {
  const gate = deferred(); let handlers, signal
  const { data: d, manager: m } = fixture({ sendMessage: async (_id, _q, h, s) => { handlers = h; signal = s; return gate.promise } })
  const work = m.ask('질문'); await tick(); m.stop()
  assert.equal(signal.aborted, true); assert.equal(m.canRetry(), true)
  handlers.onDelta('늦은 답'); handlers.onSaved(saved); gate.resolve({ text: '늦은 답', saved })
  assert.equal(await work, false); assert.equal(d.saved.length, 0); assert.equal(d.delta.length, 0)
  assert.deepEqual(d.stopped, [{ saved: false }])
})

test('stop after saved preserves confirmation and does not offer a duplicate retry', async () => {
  const gate = deferred(); let h
  const { data: d, manager: m } = fixture({ sendMessage: async (_id, _q, handlers) => { h = handlers; return gate.promise } })
  const work = m.ask('질문'); await tick(); h.onSaved(saved); m.stop()
  assert.equal(m.canRetry(), false); assert.deepEqual(d.stopped, [{ saved: true }])
  gate.resolve({ text: '답', saved }); await work
  assert.equal(d.saved.length, 1)
})

test('late old finally cannot unlock a new request or replace its result', async () => {
  const oldGate = deferred(), newGate = deferred(); const handlers = []
  const { data: d, manager: m } = fixture({ sendMessage: async (_id, _q, h) => {
    handlers.push(h); return handlers.length === 1 ? oldGate.promise : newGate.promise
  } })
  const old = m.ask('첫 질문'); await tick(); m.invalidate()
  const next = m.ask('새 질문'); await tick()
  handlers[0].onDelta('이전 답'); handlers[0].onSaved(saved)
  oldGate.resolve({ text: '이전 답', saved }); await old
  assert.equal(m.busy(), true); assert.equal(d.saved.length, 0); assert.equal(d.delta.length, 0)
  handlers[1].onSaved(saved); newGate.resolve({ text: '새 답', saved }); await next
  assert.equal(m.busy(), false); assert.equal(d.done[0].text, '새 답')
})

for (const field of ['userId', 'sessionId', 'topic', 'windowId']) {
  test(`${field} change invalidates retry/ID and creates fresh context on next explicit ask`, async () => {
    const { data: d, manager: m } = fixture()
    await m.ask('질문')
    const next = { userId: 2, sessionId: 5, topic: '영어', windowId: 'window:2' }[field]
    d.context = { ...d.context, [field]: next, ...(field === 'sessionId' ? { role: 'STUDENT' } : {}) }
    await m.ask('새 질문')
    assert.equal(d.creates.length, 2)
    assert.equal(d.sends[1][4], 'key-2')
  })
}

test('explicit lifecycle invalidation aborts creation and discards late ID without deleting on server', async () => {
  const gate = deferred(); let signal
  const { data: d, manager: m } = fixture({ createConversation: async (_args, s) => { signal = s; return gate.promise } })
  const work = m.ask('질문'); await tick(); m.invalidate()
  gate.resolve({ id: '99' }); assert.equal(await work, false)
  assert.equal(signal.aborted, true); assert.equal(m.conversationId(), null)
  assert.equal(m.canRetry(), false); assert.equal(d.sends.length, 0)
})

test('context change during slow creation never sends old question into a new window', async () => {
  const gate = deferred()
  const { data: d, manager: m } = fixture({ createConversation: () => gate.promise })
  const work = m.ask('질문'); await tick(); d.context = { ...d.context, windowId: 'window:2' }
  gate.resolve({ id: '99' }); assert.equal(await work, false)
  assert.equal(d.sends.length, 0); assert.equal(m.conversationId(), null); assert.equal(m.canRetry(), false)
})

test('closed target during creation does not send a stale summary', async () => {
  let checks = 0
  const { data: d, manager: m } = fixture({ getSummary: async () => { if (++checks > 1) throw new Error('closed'); return '요약' } })
  assert.equal(await m.ask('질문'), false); assert.equal(d.sends.length, 0)
  assert.equal(m.conversationId(), null); assert.equal(m.canRetry(), false)
})

test('creation response lost cannot prove absence of a server row; next explicit retry may create again', async () => {
  let attempts = 0
  const { data: d, manager: m } = fixture({ createConversation: async () => {
    if (++attempts === 1) throw new Error('response lost after possible server creation')
    return { id: '32' }
  } })
  assert.equal(await m.ask('질문'), false); assert.equal(m.conversationId(), null)
  assert.equal(await m.retry(), true); assert.equal(attempts, 2)
  assert.equal(d.sends.length, 1); assert.equal(m.conversationId(), '32')
})

for (const status of [401, 403, 404, 410]) {
  test(`HTTP ${status} clears context without automatic personal fallback`, async () => {
    const { data: d, manager: m } = fixture({ sendMessage: async () => { throw Object.assign(new Error('denied'), { status }) } })
    await m.ask('질문')
    assert.equal(m.conversationId(), null); assert.equal(m.canRetry(), false); assert.equal(d.creates.length, 1)
  })
}

for (const context of [null, { userId: 1 }, { userId: 1, role: 'TEACHER', topic: '수학', windowId: 'window:1' },
  { userId: 1, role: 'USER', topic: '수학', windowId: 'window:1', sessionId: 4 },
  { userId: 1, role: 'STUDENT', topic: '수학', windowId: 'window:1', sessionId: '9007199254740992' }]) {
  test(`invalid context ${JSON.stringify(context)} never creates a fallback conversation`, async () => {
    const { data: d, manager: m } = fixture({ getContext: async () => context })
    assert.equal(await m.ask('질문'), false); assert.equal(d.creates.length, 0); assert.equal(d.sends.length, 0)
  })
}

test('invalidated retry is not automatically restarted in a new context', async () => {
  const { data: d, manager: m } = fixture({ sendMessage: async () => { throw new Error('offline') } })
  await m.ask('질문'); d.context = { ...d.context, windowId: 'window:2' }
  assert.equal(await m.retry(), false); assert.equal(d.creates.length, 1); assert.equal(m.canRetry(), false)
})

for (const sessionId of [undefined, null]) {
  test(`student without sessionId (${sessionId}) rejects before summary/create/send`, async () => {
    let summaries = 0
    const { data: d, manager: m } = fixture({ getSummary: async () => { summaries++; return 'private summary' } })
    d.context = { ...d.context, role: 'STUDENT', sessionId }
    assert.equal(await m.ask('question'), false)
    assert.equal(summaries, 0); assert.equal(d.creates.length, 0); assert.equal(d.sends.length, 0)
    assert.equal(m.conversationId(), null); assert.equal(m.canRetry(), false); assert.equal(m.busy(), false)
    assert.equal(d.errors.length, 1)
    assert.equal(await m.retry(), false)
  })
  test(`student retry loses sessionId (${sessionId}) without personal fallback`, async () => {
    const { data: d, manager: m } = fixture({ sendMessage: async (...args) => { d.sends.push(args); throw new Error('offline') } })
    d.context = { ...d.context, role: 'STUDENT', sessionId: 5 }
    await m.ask('question')
    assert.equal(m.canRetry(), true); assert.equal(m.conversationId(), '31')
    d.context = { ...d.context, sessionId }
    assert.equal(await m.retry(), false)
    assert.equal(d.creates.length, 1); assert.equal(d.sends.length, 1)
    assert.deepEqual(d.creates[0][0], { sessionId: 5 })
    assert.equal(m.conversationId(), null); assert.equal(m.canRetry(), false)
  })
}

test('student session disappears during pending creation: late ID cannot send or retry', async () => {
  const gate = deferred()
  const { data: d, manager: m } = fixture({ createConversation: () => gate.promise })
  d.context = { ...d.context, role: 'STUDENT', sessionId: 5 }
  const pending = m.ask('question'); await tick()
  delete d.context.sessionId
  gate.resolve({ id: '99' })
  assert.equal(await pending, false)
  assert.equal(d.sends.length, 0); assert.equal(m.conversationId(), null); assert.equal(m.canRetry(), false)
  assert.equal(d.errors.length, 1)
})

test('personal admin stays personal; missing-session student needs an explicit valid ask to recover', async () => {
  const { data: d, manager: m } = fixture()
  d.context = { ...d.context, role: 'ADMIN' }
  assert.equal(await m.ask('personal question'), true)
  assert.deepEqual(d.creates[0][0], { topic: d.context.topic })
  d.context = { ...d.context, role: 'STUDENT' }
  assert.equal(await m.ask('student question'), false)
  assert.equal(d.creates.length, 1); assert.equal(d.sends.length, 1)
  d.context.sessionId = 5
  assert.equal(await m.retry(), false)
  assert.equal(d.creates.length, 1)
  assert.equal(await m.ask('student question'), true)
  assert.deepEqual(d.creates[1][0], { sessionId: 5 })
})
