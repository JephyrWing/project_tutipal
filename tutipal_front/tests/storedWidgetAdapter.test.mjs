import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createStoredWidgetAdapter } from '../src/utils/storedWidgetAdapter.js'

const scope = { mode: 'personal', userId: '1', role: 'USER', topic: '수학', windowId: 'window:1', analysisActive: true }
const pair = { userMessageId: '11', assistantMessageId: '12' }
const saved = { conversationId: '9007199254740993', saved: pair, text: '저장 답변' }
const gate = () => { let resolve, reject; const promise = new Promise((a, b) => { resolve = a; reject = b }); return { promise, resolve, reject } }

function fixture(observe = () => {}) {
  const managers = [], opens = [], views = []
  let onOpen = async () => ({ opened: true })
  const adapter = createStoredWidgetAdapter({
    getSummary: async () => '요약', onChange: value => { views.push(value); observe(value) },
    openConversation: id => { opens.push(id); return onOpen(id) },
    createChat: callbacks => {
      const item = { callbacks, askCalls: [], retryCalls: 0, stops: 0, invalidates: 0, retryable: false,
        action: async () => { callbacks.onStart('질문'); callbacks.onSaved(saved); callbacks.onDone(saved); return true },
        ask: value => { item.askCalls.push(value); return item.action() },
        retry: () => { item.retryCalls++; return item.action() },
        stop: () => { item.stops++; callbacks.onStopped({ saved: false }) },
        invalidate: () => { item.invalidates++; callbacks.onInvalidate() },
        canRetry: () => item.retryable,
      }
      managers.push(item); return item
    },
  })
  adapter.setContext(scope)
  return { adapter, managers, opens, views, openWith: fn => { onOpen = fn } }
}

test('initial buttons do not create/send; whitespace and oversized drafts stay disabled', () => {
  const { adapter: a, managers } = fixture()
  assert.equal(a.view().canSend, false)
  assert.equal(a.view().canOpen, false)
  for (const draft of [' ', 'x'.repeat(501)]) { a.setDraft(draft); assert.equal(a.view().canSend, false) }
  a.setDraft('질문'); assert.equal(a.view().canSend, true)
  assert.deepEqual(managers[0].askCalls, [])
})

test('visible delta without saved never enables record opening', async () => {
  const { adapter: a, managers } = fixture()
  managers[0].action = async () => {
    managers[0].callbacks.onDelta('화면에 보이는 답')
    managers[0].retryable = true
    managers[0].callbacks.onError(new Error('저장 미확인'))
    return false
  }
  a.setDraft('질문'); await a.send()
  assert.equal(a.view().stage, 'unconfirmed')
  assert.equal(a.view().text, '화면에 보이는 답')
  assert.equal(a.view().canOpen, false)
  assert.equal(a.view().canRetry, true)
})

test('saved during flight is confirmed but opening stays disabled until flight ends', async () => {
  const { adapter: a, managers } = fixture(); const pending = gate()
  managers[0].action = async () => { managers[0].callbacks.onSaved(saved); return pending.promise }
  a.setDraft('질문'); const send = a.send()
  assert.equal(a.view().saved, true); assert.equal(a.view().canOpen, false)
  assert.equal(await a.openRecord(), false)
  pending.resolve(true); await send
  assert.equal(a.view().canOpen, true)
})

test('send/retry double clicks share one flight and cannot open a record', async () => {
  const { adapter: a, managers } = fixture(); const pending = gate()
  managers[0].action = () => pending.promise
  a.setDraft('질문'); const first = a.send()
  a.setDraft('두번째'); assert.equal(await a.send(), false)
  assert.equal(await a.retry(), false); assert.equal(await a.openRecord(), false)
  assert.equal(a.view().canStop, true)
  assert.deepEqual(managers[0].askCalls, ['질문'])
  pending.resolve(false); await first
})

test('saved record opens exact string ID once and detaches without deletion', async () => {
  const { adapter: a, managers, opens } = fixture()
  a.setDraft('질문'); await a.send()
  a.setDraft('작성중')
  assert.equal(await a.openRecord(), true)
  assert.deepEqual(opens, ['9007199254740993'])
  assert.equal(a.view().stage, 'detached'); assert.equal(a.view().draft, '')
  assert.equal(managers[0].invalidates, 1)
  assert.equal(await a.send(), false)
})

test('opening double click locks IPC and send; IPC failure allows explicit same-ID retry', async () => {
  const h = fixture(); const a = h.adapter; const pending = gate()
  a.setDraft('질문'); await a.send()
  h.openWith(() => pending.promise)
  const first = a.openRecord()
  assert.equal(await a.openRecord(), false)
  a.setDraft('새 질문'); assert.equal(await a.send(), false)
  pending.reject(new Error('탐색 실패')); assert.equal(await first, false)
  assert.equal(a.view().stage, 'open_error'); assert.equal(a.view().canOpen, true)
  h.openWith(async () => ({ opened: true }))
  assert.equal(await a.openRecord(), true)
  assert.deepEqual(h.opens, ['9007199254740993', '9007199254740993'])
})

test('IPC success without opened receipt is not navigation success', async () => {
  const h = fixture(); const a = h.adapter
  a.setDraft('질문'); await a.send(); h.openWith(async () => ({}))
  assert.equal(await a.openRecord(), false); assert.equal(a.view().stage, 'open_error')
})

for (const invalid of [null, { ...scope, role: 'TEACHER' }, { ...scope, mode: 'record' },
  { ...scope, mode: undefined }, { ...scope, analysisActive: false },
  { ...scope, userId: 9007199254740992 }, { ...scope, sessionId: 5 },
  { ...scope, mode: 'student', role: 'STUDENT' }, { ...scope, windowId: '' }]) {
  test(`invalid scope ${JSON.stringify(invalid)} detaches without personal fallback`, async () => {
    const { adapter: a } = fixture(); a.setDraft('질문'); await a.send()
    assert.equal(a.setContext(invalid), false)
    a.setDraft('질문'); assert.equal(await a.send(), false)
    assert.equal(a.view().conversationId, null); assert.equal(a.view().canOpen, false)
  })
}

test('same context preserves draft and receipt; each identity boundary detaches', async () => {
  for (const changed of [{ userId: '2' }, { topic: '영어' }, { windowId: 'window:2' },
    { mode: 'student', role: 'STUDENT', sessionId: 5 }]) {
    const { adapter: a, managers } = fixture()
    a.setDraft('질문'); await a.send(); a.setDraft('작성중')
    a.setContext({ ...scope })
    assert.equal(a.view().draft, '작성중'); assert.equal(a.view().saved, true)
    a.setContext({ ...scope, ...changed })
    assert.equal(a.view().saved, false); assert.equal(a.view().draft, '')
    assert.equal(managers[0].invalidates, 1)
  }
})

test('question stop keeps manager and retry; old finally cannot unlock a new flight', async () => {
  const { adapter: a, managers } = fixture(); const firstGate = gate(), secondGate = gate()
  const m = managers[0]; m.retryable = true; m.action = () => firstGate.promise
  a.setDraft('질문'); const first = a.send(); a.stop()
  assert.equal(m.stops, 1); assert.equal(m.invalidates, 0); assert.equal(a.view().canRetry, true)
  m.action = () => secondGate.promise
  const second = a.retry(); firstGate.resolve(false); await first
  assert.equal(a.view().busy, true)
  secondGate.resolve(false); await second; assert.equal(a.view().busy, false)
})

test('old context callbacks and IPC completion cannot overwrite a new account', async () => {
  const h = fixture(), a = h.adapter; const pending = gate()
  a.setDraft('질문'); await a.send(); h.openWith(() => pending.promise)
  const opened = a.openRecord()
  a.setContext({ ...scope, userId: '2' }); a.setDraft('새 질문')
  h.managers[0].callbacks.onSaved(saved); h.managers[0].callbacks.onDelta('옛 답')
  pending.resolve({ opened: true }); assert.equal(await opened, false)
  assert.equal(a.view().draft, '새 질문'); assert.equal(a.view().text, '')
  assert.equal(a.view().saved, false); assert.equal(a.view().canSend, true)
})

for (const status of [401, 403, 404, 410]) {
  test(`permission/deletion ${status} detaches instead of offering automatic recreation`, async () => {
    const { adapter: a, managers } = fixture()
    managers[0].action = async () => { managers[0].callbacks.onError(Object.assign(new Error('거절'), { status })); return false }
    a.setDraft('질문'); await a.send(); a.setDraft('다시')
    assert.equal(a.view().canSend, false); assert.equal(a.view().canRetry, false)
    assert.equal(a.view().canOpen, false)
  })
}

test('malformed saved IDs do not enable the record button', async () => {
  const { adapter: a, managers } = fixture()
  managers[0].action = async () => { managers[0].callbacks.onSaved({ ...saved, conversationId: 'https://evil.test' }); return false }
  a.setDraft('질문'); await a.send(); assert.equal(a.view().canOpen, false)
})

test('synchronous context loss while publishing sending state prevents dispatch', async () => {
  let a
  const h = fixture(value => { if (value.stage === 'sending') a.invalidate() })
  a = h.adapter; a.setDraft('질문')
  assert.equal(await a.send(), false)
  assert.deepEqual(h.managers[0].askCalls, [])
})

test('synchronous context loss while publishing opening state prevents IPC', async () => {
  let a
  const h = fixture(value => { if (value.stage === 'opening') a.invalidate() })
  a = h.adapter; a.setDraft('질문'); await a.send()
  assert.equal(await a.openRecord(), false)
  assert.deepEqual(h.opens, [])
})
