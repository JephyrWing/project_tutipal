// Explicit cross-PR check, separate from default *.test.mjs. Reads the protected PR109 module without copying it.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { pathToFileURL } from 'node:url'
import { createStoredWidgetAdapter } from '../src/utils/storedWidgetAdapter.js'

if (!process.env.PT124_STORED_CHAT_MODULE) throw new Error('Set PT124_STORED_CHAT_MODULE to the verified PR109 storedWidgetChat.js')
const { createStoredWidgetChat } = await import(pathToFileURL(process.env.PT124_STORED_CHAT_MODULE))
const scope = { mode: 'personal', userId: '1', role: 'USER', topic: '수학', windowId: 'window:1', analysisActive: true }
const pair = { userMessageId: '11', assistantMessageId: '12' }
const gate = () => { let resolve; const promise = new Promise(r => { resolve = r }); return { promise, resolve } }
const tick = () => new Promise(r => setImmediate(r))

function fixture() {
  const d = { creates: [], sends: [], opens: [], summary: '요약 A', key: 0,
    send: async args => { args[2].onDelta('답변'); args[2].onSaved(pair); return { text: '답변', saved: pair } } }
  const a = createStoredWidgetAdapter({
    getSummary: async () => { if (d.summaryError) throw d.summaryError; return d.summary },
    openConversation: async id => { d.opens.push(id); return { opened: true } },
    createChat: callbacks => createStoredWidgetChat({ ...callbacks,
      createConversation: async (...args) => { d.creates.push(args); return { id: '31' } },
      sendMessage: async (...args) => { d.sends.push(args); return d.send(args) },
      newMessageId: () => `key-${++d.key}`,
    }),
  })
  a.setContext(scope)
  return { a, d }
}

test('PR109 composition: saved receipt enables same-ID IPC and opening detaches', async () => {
  const { a, d } = fixture()
  a.setDraft('질문'); assert.equal(await a.send(), true)
  assert.equal(a.view().saved, true); assert.equal(a.view().canOpen, true)
  assert.equal(await a.openRecord(), true)
  assert.deepEqual(d.opens, ['31']); assert.equal(a.view().canSend, false)
})

test('PR109 composition: missing saved retries same key and old summary; a new question uses a new key', async () => {
  const { a, d } = fixture()
  d.send = async args => { args[2].onDelta('미확인 답'); return { text: '미확인 답' } }
  a.setDraft('질문'); assert.equal(await a.send(), false)
  assert.equal(a.view().canOpen, false); assert.equal(a.view().canRetry, true)
  d.summary = '요약 B'
  d.send = async args => { args[2].onSaved(pair); return { text: '저장 답', saved: pair } }
  assert.equal(await a.retry(), true)
  assert.deepEqual(d.sends.map(args => [args[0], args[4], args[5].screenSummary]), [['31', 'key-1', '요약 A'], ['31', 'key-1', '요약 A']])
  a.setDraft('새 질문'); await a.send()
  assert.equal(d.creates.length, 1)
  assert.deepEqual([d.sends[2][4], d.sends[2][5].screenSummary], ['key-2', '요약 B'])
})

test('PR109 composition: duplicate clicks and stop-before-saved retain explicit retry', async () => {
  const { a, d } = fixture(); const pending = gate()
  d.send = async () => pending.promise
  a.setDraft('질문'); const running = a.send(); await tick()
  a.setDraft('다른 질문'); assert.equal(await a.send(), false); assert.equal(await a.retry(), false)
  a.stop(); assert.equal(a.view().canRetry, true)
  const old = d.sends[0]
  old[2].onSaved(pair); old[2].onDelta('늦은 답')
  assert.equal(a.view().saved, false)
  pending.resolve({ text: '늦은 답', saved: pair }); await running
  d.send = async args => { args[2].onSaved(pair); return { text: '저장', saved: pair } }
  await a.retry(); assert.equal(d.creates.length, 1)
  assert.equal(d.sends[0][4], d.sends[1][4]); assert.equal(a.view().saved, true)
})

test('PR109 composition: stop-after-saved preserves record and disables retry', async () => {
  const { a, d } = fixture(); const pending = gate()
  d.send = async args => { args[2].onSaved(pair); return pending.promise }
  a.setDraft('질문'); const running = a.send(); await tick(); a.stop()
  assert.equal(a.view().saved, true); assert.equal(a.view().canOpen, true); assert.equal(a.view().canRetry, false)
  pending.resolve({ text: '답', saved: pair }); await running
})

test('PR109 composition: context switch drops late results and creates a new independent ID scope', async () => {
  const { a, d } = fixture(); const pending = gate()
  d.send = () => pending.promise
  a.setDraft('질문'); const running = a.send(); await tick()
  a.setContext({ ...scope, userId: '2' })
  d.sends[0][2].onSaved(pair); pending.resolve({ text: '옛 답', saved: pair }); await running
  assert.equal(a.view().saved, false); assert.equal(a.view().text, '')
  d.send = async args => { args[2].onSaved(pair); return { text: '새 답', saved: pair } }
  a.setDraft('새 질문'); await a.send(); assert.equal(d.creates.length, 2)
})

test('PR109 composition: target validation failure detaches and never sends', async () => {
  const { a, d } = fixture(); d.summaryError = new Error('선택 창 종료')
  a.setDraft('질문'); assert.equal(await a.send(), false)
  assert.equal(a.view().canSend, false); assert.equal(a.view().canRetry, false)
  assert.equal(d.sends.length, 0); assert.equal(d.creates.length, 0)
})

test('PR109 composition: student context remains session scoped and never personal', async () => {
  const { a, d } = fixture()
  a.setContext({ ...scope, mode: 'student', role: 'STUDENT', sessionId: 5 })
  a.setDraft('질문'); await a.send()
  assert.deepEqual(d.creates[0][0], { sessionId: 5 })
  a.setContext({ ...scope, mode: 'record' }); a.setDraft('질문')
  assert.equal(await a.send(), false); assert.equal(d.creates.length, 1)
})

test('PR109 composition: post-saved transport error preserves confirmation without retry', async () => {
  const { a, d } = fixture()
  d.send = async args => { args[2].onSaved(pair); throw new Error('연결 종료') }
  a.setDraft('질문'); await a.send()
  assert.equal(a.view().stage, 'saved_error'); assert.equal(a.view().canOpen, true); assert.equal(a.view().canRetry, false)
})
