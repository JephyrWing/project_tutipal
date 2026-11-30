// Actual Electron Main/Preload/React; only API/model responses are synthetic. No user profile or DB is touched.
import { _electron } from 'playwright'
import electronPath from 'electron'
import { expect } from '@playwright/test'
import { mkdtemp, rm, realpath } from 'node:fs/promises'
import path from 'node:path'
import os from 'node:os'
import { fileURLToPath } from 'node:url'

const front = fileURLToPath(new URL('../', import.meta.url))
export async function runRequestedSummaryUi() {
const profile = await mkdtemp(path.join(os.tmpdir(), 'tutipal-e2e-profile-'))
const env = { ...process.env }; delete env.ELECTRON_RUN_AS_NODE
let app
let mode = 'success', posts = 0, memoryPosts = 0, release
const summary = '<img src=x onerror=alert(1)> 합성 요약'
try {
  app = await _electron.launch({ executablePath: electronPath, args: [path.join(front, 'tests/e2e/entry.cjs')],
    cwd: front, chromiumSandbox: true,
    env: { ...env, TUTIPAL_E2E_PROFILE: profile, TUTIPAL_SPRING_URL: 'http://127.0.0.1:28080' } })
  await app.context().route(url => url.pathname.startsWith('/api/'), async route => {
    const request = route.request(), p = new URL(request.url()).pathname
    let body = []
    if (p === '/api/users/me') body = { id: 1, name: 'PT153 synthetic student' }
    else if (p === '/api/auth/csrf') body = { headerName: 'X-CSRF', token: 'synthetic' }
    else if (p.endsWith('/requested-summary')) {
      posts++
      if (mode === 'reject') return route.fulfill({ status: 400, contentType: 'application/json',
        body: JSON.stringify({ message: '저장된 질문과 답변이 한 쌍 이상 있어야 요약할 수 있어요' }) })
      if (mode === 'hold') await new Promise(resolve => { release = resolve })
      return route.fulfill({ contentType: 'text/event-stream',
        body: `event: delta\ndata: ${JSON.stringify({ t: summary })}\n\nevent: done\ndata: {}\n\n` }).catch(() => {})
    } else if (p.endsWith('/memories') && request.method() === 'POST') {
      memoryPosts++
      body = { id: '1', text: JSON.parse(request.postData()).text, createdAt: '2026-11-30T00:00:00Z' }
    } else if (/\/conversations\/\d+\/messages$/.test(p)) body = { items: [
      { id: '1', role: 'user', content: '합성 질문' }, { id: '2', role: 'assistant', content: '합성 답변' }], hasMore: false }
    else if (/\/conversations\/\d+$/.test(p)) body = {
      id: p.split('/').at(-1), topic: '수학', title: '합성 대화', messageCount: 2,
      sessionId: null, summary: null, memories: [], saved: false, personalRetentionDays: 30,
    }
    await route.fulfill({ contentType: 'application/json', body: JSON.stringify(body) })
  })
  let page
  await expect.poll(() => { page = app.windows().find(p => p.url().startsWith('http:')
    && !['/widget', '/overlay'].includes(new URL(p.url()).pathname)); return !!page }).toBe(true)
  const errors = []; page.on('pageerror', e => errors.push(e.message))
  const open = async id => {
    await page.goto(new URL(`/conversations/${id}`, page.url()).href)
    await expect(page.getByRole('heading', { name: '합성 대화', exact: true })).toBeVisible()
  }
  await open('153')
  const panel = page.getByRole('region', { name: '요청한 대화 요약' })
  mode = 'reject'
  await panel.getByRole('button', { name: '지금 대화 요약', exact: true }).click()
  await expect(panel.getByRole('alert')).toContainText('한 쌍 이상')
  expect(memoryPosts).toBe(0)
  console.log('PASS 1: empty/range rejection is visible and never saves a memory')
  mode = 'success'
  await panel.getByRole('button', { name: '지금 대화 요약', exact: true }).click()
  await expect(panel.locator('.conversation-summary')).toHaveText(summary)
  await expect(panel.locator('img')).toHaveCount(0)
  expect(memoryPosts).toBe(0)
  await panel.getByRole('button', { name: '이 요약을 기억으로 저장' }).click()
  const draft = page.getByRole('textbox', { name: '저장할 기억' })
  await expect(draft).toHaveValue(summary)
  expect(memoryPosts).toBe(0)
  await page.locator('.conversation-memory-form').getByRole('button', { name: '저장', exact: true }).click()
  await expect.poll(() => memoryPosts).toBe(1)
  console.log('PASS 2: summary stays plain text; explicit review and save are separate')
  await open('153')
  await expect(panel.locator('.conversation-summary')).toHaveCount(0)
  console.log('PASS 3: reload does not restore an ephemeral summary')
  mode = 'hold'
  const before = posts
  await panel.getByRole('button', { name: '지금 대화 요약', exact: true }).click()
  await expect.poll(() => posts).toBe(before + 1)
  await expect(panel.getByRole('button', { name: '지금 대화 요약', exact: true })).toHaveCount(0)
  await panel.getByRole('button', { name: '요약 중지', exact: true }).click()
  release()
  await expect(panel.getByRole('alert')).toContainText('중지했어요')
  await expect(panel.locator('.conversation-summary')).toHaveCount(0)
  console.log('PASS 4: pending action prevents duplicate clicks and stop ignores its late response')
  await panel.getByRole('button', { name: '지금 대화 요약', exact: true }).click()
  await expect.poll(() => posts).toBe(before + 2)
  await open('154')
  release()
  await expect(page.getByRole('region', { name: '요청한 대화 요약' }).locator('.conversation-summary')).toHaveCount(0)
  expect(errors).toEqual([])
  console.log('PASS 5: navigation aborts the old request; no late result crosses conversation identity')
  console.log('PT153 Electron UI: executed=5 passed=5 failed=0 skipped=0; API/model mocked; rendererErrors=0')
} finally {
  release?.()
  await app?.close()
  const resolved = await realpath(profile), root = await realpath(os.tmpdir())
  if (path.dirname(resolved) !== root || !path.basename(resolved).startsWith('tutipal-e2e-profile-')) {
    throw new Error('Unexpected cleanup target')
  }
  await rm(resolved, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 })
}
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) await runRequestedSummaryUi()
