import { test, beforeEach, afterEach } from 'node:test'
import assert from 'node:assert/strict'
import { createConversation, sendMessage } from '../src/api/conversations.js'
import { advanceAuthGeneration } from '../src/api/client.js'
import { createStoredWidgetChat } from '../src/utils/storedWidgetChat.js'
const enc = new TextEncoder()
const event = (name, data) => `event:${name}\ndata:${JSON.stringify(data)}\n\n`
const saved = { userMessageId: '1', assistantMessageId: '2' }
let original, calls
beforeEach(() => { original = globalThis.fetch; calls = []; advanceAuthGeneration() })
afterEach(() => { globalThis.fetch = original })
function serve(reply) {
  globalThis.fetch = async (url, init = {}) => {
    if (url === '/api/auth/csrf') return Response.json({ headerName: 'X-CSRF', token: 'mock' })
    calls.push({ url, init }); return reply(url, init)
  }
}
function sse(text) { return new Response(new ReadableStream({ start(c) { c.enqueue(enc.encode(text)); c.close() } })) }
const ok = () => sse(event('delta', { t: '답' }) + event('saved', saved) + event('done', {}))

test('old requests retain their exact body without new fields', async () => {
  serve(ok)
  await sendMessage('3', '질문')
  assert.deepEqual(JSON.parse(calls[0].init.body), { content: '질문' })
})
test('optional summary is bounded, surrogate-safe, and detail/image are never forwarded', async () => {
  serve(ok)
  await sendMessage('3', '질문', {}, undefined, 'key', { screenSummary: '😀'.repeat(2001), detail: '비공개 상세', image: '비공개 이미지' })
  assert.deepEqual(JSON.parse(calls[0].init.body), { content: '질문', clientMessageId: 'key', screenSummary: '😀'.repeat(2000) })
  assert.equal(calls.length, 1)
})
test('blank or structured summary is omitted rather than falling back to detail', async () => {
  serve(ok)
  for (const screenSummary of ['', '  ', { detail: '비공개' }, null]) await sendMessage('3', '질문', {}, undefined, undefined, { screenSummary })
  assert.ok(calls.every(c => !('screenSummary' in JSON.parse(c.init.body))))
})
test('aborted before CSRF never starts creation or message fetch', async () => {
  serve(ok)
  const c = new AbortController(); c.abort()
  await assert.rejects(sendMessage('3', '질문', {}, c.signal), { name: 'AbortError' })
  assert.equal(calls.length, 0)
})
test('abort while CSRF awaits blocks the later message fetch even if mock ignores abort', async () => {
  let release
  globalThis.fetch = async url => {
    assert.equal(url, '/api/auth/csrf')
    return new Promise(r => { release = () => r(Response.json({ headerName: 'X-CSRF', token: 'mock' })) })
  }
  const c = new AbortController(); const pending = sendMessage('3', '질문', {}, c.signal)
  await new Promise(r => setImmediate(r)); c.abort(); release()
  await assert.rejects(pending, { name: 'AbortError' })
})
test('creation passes its optional signal without changing the stored scope body', async () => {
  serve(() => Response.json({ id: '3' }))
  const c = new AbortController()
  await createConversation({ sessionId: 4 }, c.signal)
  assert.deepEqual(JSON.parse(calls[0].init.body), { sessionId: 4 })
  assert.equal(calls[0].init.signal, c.signal)
})
test('late saved after abort is not accepted when abort precedes the receipt', async () => {
  const c = new AbortController(); let receipts = 0
  serve(() => sse(event('delta', { t: '답' }) + event('saved', saved) + event('done', {})))
  await assert.rejects(sendMessage('3', '질문', { onDelta: () => c.abort(), onSaved: () => receipts++ }, c.signal), { name: 'AbortError' })
  assert.equal(receipts, 0)
})
test('abort after saved still returns confirmed storage and suppresses later delta', async () => {
  const c = new AbortController(); let deltas = 0
  serve(() => sse(event('delta', { t: '답' }) + event('saved', saved) + event('delta', { t: '늦은 답' }) + event('done', {})))
  const result = await sendMessage('3', '질문', { onDelta: () => deltas++, onSaved: () => c.abort() }, c.signal)
  assert.equal(deltas, 1); assert.deepEqual(result.saved, saved); assert.equal(result.text, '답')
})
test('answer plus done without saved is returned unconfirmed for caller decision', async () => {
  serve(() => sse(event('delta', { t: '답' }) + event('done', {})))
  const result = await sendMessage('3', '질문')
  assert.equal(result.saved, null)
})

test('controller and real API client retry the same body snapshot after lost saved receipt', async () => {
  let first = true, summary = '첫 화면'; const confirmations = []
  serve(url => {
    if (url === '/api/conversations') return Response.json({ id: '31' })
    if (first) { first = false; return sse(event('delta', { t: '화면에만 보인 답' }) + event('done', {})) }
    return ok()
  })
  const manager = createStoredWidgetChat({
    getContext: async () => ({ userId: 1, role: 'USER', topic: '수학', windowId: 'window:1' }),
    getSummary: async () => summary, createConversation, sendMessage,
    onSaved: value => confirmations.push(value),
  })
  assert.equal(await manager.ask('질문'), false)
  assert.equal(confirmations.length, 0)
  summary = '다음 요약'
  assert.equal(await manager.retry(), true)
  assert.equal(confirmations.length, 1)
  assert.equal(calls.filter(x => x.url === '/api/conversations').length, 1)
  const posts = calls.filter(x => x.url.endsWith('/messages')).map(x => JSON.parse(x.init.body))
  assert.deepEqual(posts[0], posts[1])
  assert.equal(posts[0].screenSummary, '첫 화면')
})
