import { test, afterEach } from 'node:test'
import assert from 'node:assert/strict'
import { advanceAuthGeneration } from '../src/api/client.js'
import { requestConversationSummary } from '../src/api/conversations.js'

const original = globalThis.fetch
afterEach(() => { globalThis.fetch = original; advanceAuthGeneration() })
function install(body, status = 200, onPost = () => {}) {
  advanceAuthGeneration()
  globalThis.fetch = async (url, init) => {
    if (url === '/api/auth/csrf') return Response.json({ headerName: 'X-CSRF', token: 'test-token' })
    onPost(url, init)
    return new Response(body, { status, headers: { 'Content-Type': status === 200 ? 'text/event-stream' : 'application/json' } })
  }
}
const sse = text => `event: delta\ndata: ${JSON.stringify({ t: text })}\n\nevent: done\ndata: {}\n\n`
test('explicit summary posts with CSRF and returns text without storing anything', async () => {
  let posts = 0
  install(sse('요약'), 200, (url, init) => {
    posts++
    assert.equal(url, '/api/conversations/17/requested-summary')
    assert.equal(init.method, 'POST')
    assert.equal(init.headers['X-CSRF'], 'test-token')
  })
  assert.equal(await requestConversationSummary('17'), '요약')
  assert.equal(posts, 1)
})
test('input-limit error preserves the server message and status', async () => {
  install(JSON.stringify({ message: '최대 40메시지' }), 400)
  await assert.rejects(requestConversationSummary('17'), e => e.status === 400 && e.message === '최대 40메시지')
})
test('truncated summary response is never shown as success', async () => {
  install('event: delta\ndata: {"t":"partial"}\n\n')
  await assert.rejects(requestConversationSummary('17'), /연결이 끊겨/)
})
for (const text of ['', 'x'.repeat(1001), undefined]) {
  test(`invalid complete summary is rejected (${text === undefined ? 'missing' : text.length})`, async () => {
    install(sse(text))
    await assert.rejects(requestConversationSummary('17'), /요약 응답/)
  })
}
test('aborted action makes no request', async () => {
  let posts = 0; install(sse('late'), 200, () => posts++)
  const controller = new AbortController(); controller.abort()
  await assert.rejects(requestConversationSummary('17', controller.signal), { name: 'AbortError' })
  assert.equal(posts, 0)
})
