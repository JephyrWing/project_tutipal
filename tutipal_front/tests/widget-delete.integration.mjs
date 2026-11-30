// Manual test: actual Main/Preload/Widget/HTTP/Spring/PostgreSQL; synthetic OS pixels and AI provider.
import { createRequire } from 'node:module'
import { execFileSync } from 'node:child_process'
import { mkdtemp, writeFile } from 'node:fs/promises'
import { pathToFileURL } from 'node:url'
import path from 'node:path'
import os from 'node:os'

const source = process.env.PT124_SOURCE_ROOT
const backend = process.env.PT124_SPRING_URL
const controlUrl = process.env.PT124_CONTROL_URL
const database = process.env.PT124_DB_CONTAINER
const output = process.env.PT124_EVIDENCE
if (!source || !output || !/^tutipal-pt124-widget-db-[a-f0-9]{8}$/.test(database ?? '')
    || ![backend, controlUrl].every(value => /^http:\/\/127\.0\.0\.1:[1-9]\d*$/.test(value ?? ''))) throw Error('Dedicated isolated resources required')
const front = path.join(source, 'tutipal_front')
const require = createRequire(path.join(front, 'package.json'))
const { _electron } = require('playwright')
const { expect } = require('@playwright/test')
const electronPath = require('electron')
const { cleanupElectronItems } = await import(pathToFileURL(path.join(front, 'tests/helpers/electronCleanup.mjs')))
const { createRoom, joinRoom } = await import(pathToFileURL(path.join(front, 'tests/e2e/fixtures.js')))
const opened = [], results = [], errors = [], findings = [], observations = []
let current = 'setup', failure = null
const started = new Date().toISOString()
const SCREEN = 'PT124_PRIVATE_RAW_SCREEN'
const numeric = value => { const text = String(value); if (!/^[1-9]\d*$/.test(text)) throw Error('Invalid test ID'); return text }
const sql = query => execFileSync('docker', ['exec', '-i', database, 'psql', '-U', 'tutipal_e2e', '-d', 'tutipal_e2e', '-At', '-v', 'ON_ERROR_STOP=1'],
  { input: query, encoding: 'utf8', windowsHide: true }).trim()
const rows = id => Number(sql(`SELECT count(*) FROM ai_conversation_messages WHERE conversation_id=${numeric(id)}`))
const control = async (route = '/_test/state', body) => {
  const response = await fetch(controlUrl + route, { method: body ? 'POST' : 'GET',
    headers: { 'X-PT124-Control': process.env.PT124_CONTROL_TOKEN, ...(body ? { 'Content-Type': 'application/json' } : {}) },
    ...(body ? { body: JSON.stringify(body) } : {}) })
  if (!response.ok) throw Error('Control fixture failed')
  return response.json()
}
const release = question => control('/_test/release', { question })
async function check(name, action) {
  current = name
  const begin = new Date().toISOString()
  const previousFindings = findings.length
  await action()
  const passed = findings.length === previousFindings
  results.push({ name, startedUTC: begin, endedUTC: new Date().toISOString(), passed, findings: findings.slice(previousFindings) })
  console.log((passed ? 'PASS ' : 'FAIL ') + name)
}
async function api(page, route, method = 'GET', body) {
  return page.evaluate(async ({ route, method, body }) => {
    const headers = {}
    if (method !== 'GET') {
      const csrf = await (await fetch('/api/auth/csrf')).json()
      headers[csrf.headerName] = csrf.token
    }
    if (body !== undefined) headers['Content-Type'] = 'application/json'
    const response = await fetch(route, { method, headers, ...(body !== undefined ? { body: JSON.stringify(body) } : {}) })
    const text = await response.text()
    return { status: response.status, body: text ? JSON.parse(text) : null }
  }, { route, method, body })
}
async function launch() {
  const profile = await mkdtemp(path.join(os.tmpdir(), 'tutipal-e2e-profile-'))
  const application = await _electron.launch({ executablePath: electronPath,
    args: [path.join(front, 'tests/desktop/analysis-session-entry.cjs')], cwd: front, chromiumSandbox: true,
    env: { ...process.env, TUTIPAL_E2E_PROFILE: profile, TUTIPAL_SPRING_URL: backend } })
  const item = { application, profile, page: null, widget: null, posts: [], creates: [], replies: [] }
  opened.push(item)
  await expect.poll(() => {
    item.page = application.windows().find(page => page.url().startsWith('http:') && !page.url().endsWith('/widget'))
    item.widget = application.windows().find(page => page.url().endsWith('/widget'))
    return !!item.page && !!item.widget
  }).toBe(true)
  for (const page of [item.page, item.widget]) page.on('pageerror', error => errors.push(error.message))
  await item.widget.route('**/api/screen', route => route.fulfill({ contentType: 'application/json',
    body: JSON.stringify({ schemaVersion: 1, status: 'ready', summary: SCREEN, detail: 'SYNTHETIC_DETAIL', warnings: [], text: SCREEN }) }))
  await item.widget.route('**/api/review/observe', route => route.fulfill({ contentType: 'application/json', body: '{}' }))
  item.widget.on('request', request => {
    if (request.method() !== 'POST' || request.headers()['x-pt124-forward']) return
    const match = /^\/api\/conversations\/([1-9]\d*)\/messages$/.exec(new URL(request.url()).pathname)
    if (new URL(request.url()).pathname === '/api/conversations') item.creates.push(request.postDataJSON())
    if (match) item.posts.push({ id: match[1], body: request.postDataJSON() })
  })
  item.widget.on('response', response => {
    const route = new URL(response.url()).pathname
    if (route.startsWith('/api/conversations')) item.replies.push({ method: response.request().method(), route, status: response.status() })
  })
  return item
}
async function login(item, n) {
  await item.page.goto(new URL('/login?dev=' + n, item.page.url()).href)
  await item.page.getByRole('button', { name: '개발용 로그인 (내 PC 전용)', exact: true }).click()
  await expect(item.page.getByRole('heading', { name: '오늘은 무엇을 공부할까요?' })).toBeVisible()
  return (await api(item.page, '/api/users/me')).body.id
}
async function start(item) {
  await item.page.evaluate(async () => {
    const preview = await window.desktop.previewScreenSource('window:999999999')
    return window.desktop.setScreenSettings({ enabled: true, sourceId: preview.sourceId, sourceName: 'PT124 synthetic', previewToken: preview.previewToken })
  })
  await expect(item.widget.getByText(SCREEN, { exact: true })).toBeVisible()
}
const record = item => item.widget.getByRole('button', { name: '이 대화 기록 열기', exact: true })
const retry = item => item.widget.getByRole('button', { name: '질문 다시 시도', exact: true })
async function ask(item, question, duplicate = false) {
  await item.widget.getByRole('button', { name: '질문하기', exact: true }).click()
  await item.widget.getByRole('textbox', { name: '화면 질문' }).fill(question)
  if (duplicate) await item.widget.locator('form').evaluate(form => { form.requestSubmit(); form.requestSubmit() })
  else await item.widget.getByRole('button', { name: '보내기', exact: true }).click()
}
async function confirmed(item) {
  await expect(item.widget.getByText('대화 저장 확인됨', { exact: true })).toBeVisible()
  await expect(record(item)).toBeEnabled()
}
async function personal(item) {
  await item.page.goto(new URL('/chat', item.page.url()).href)
  await expect(record(item)).toHaveCount(0)
  await expect(item.widget.getByText(SCREEN, { exact: true })).toBeVisible()
}

const total = () => Number(sql('SELECT count(*) FROM ai_conversations'))
const personalCount = user => Number(sql(`SELECT count(*) FROM ai_conversations WHERE user_id=${numeric(user)} AND session_id IS NULL`))

async function deletionScenario({ item, user, sessionId = null, failed, label }) {
  const question = failed ? `DB_FAIL_ONCE_DELETE_${label}` : `DB_SAVED_DELETE_${label}`
  await ask(item, question)
  if (failed) await expect(retry(item)).toBeEnabled()
  else await confirmed(item)
  const sent = item.posts.at(-1)
  const id = sent.id
  const before = { conversations: total(), messages: rows(id), creates: item.creates.length,
    calls: (await control()).calls.length, personal: personalCount(user), posts: item.posts.length }
  expect(before.messages).toBe(failed ? 0 : 2)
  expect(sql(`SELECT coalesce(session_id::text, 'personal') FROM ai_conversations WHERE id=${numeric(id)}`))
    .toBe(sessionId ? String(sessionId) : 'personal')

  // Actual authenticated deletion, awaited before the subsequent widget request. No abort/commit race policy.
  const deleted = await api(item.page, `/api/conversations/${id}`, 'DELETE')
  expect(deleted.status).toBe(204)
  expect(sql(`SELECT deleted_at IS NOT NULL FROM ai_conversations WHERE id=${numeric(id)}`)).toBe('t')
  expect((await api(item.page, `/api/conversations/${id}`)).status).toBe(404)
  expect((await api(item.page, `/api/conversations/${id}/messages`)).status).toBe(404)
  const list = await api(item.page, `/api/conversations${sessionId ? '?sessionId=' + sessionId : ''}`)
  expect(list.status).toBe(200)
  expect(list.body.items.map(value => String(value.id))).not.toContain(id)

  const rejection = item.widget.waitForResponse(response => response.request().method() === 'POST'
    && new URL(response.url()).pathname === `/api/conversations/${id}/messages`)
  if (failed) await retry(item).click()
  else await ask(item, `DB_AFTER_DELETE_${label}`)
  expect((await rejection).status()).toBe(404)
  await expect(item.widget.getByText('대화를 찾을 수 없어요', { exact: false })).toBeVisible()
  await expect(retry(item)).toHaveCount(0)
  await expect(record(item)).toHaveCount(0)
  expect(item.posts.length).toBe(before.posts + 1)
  const last = item.posts.at(-1)
  expect(last.id).toBe(id)
  if (failed) expect(last).toEqual(sent) // key/content/snapshot must be identical on this rejected retry

  // Bounded observation for spontaneous fallback, followed by real API/SQL checks. Not an unlimited guarantee.
  await new Promise(resolve => setTimeout(resolve, 300))
  expect(item.creates.length).toBe(before.creates)
  expect(total()).toBe(before.conversations)
  expect(personalCount(user)).toBe(before.personal)
  expect(rows(id)).toBe(before.messages)
  expect(Number(sql(`SELECT message_count FROM ai_conversations WHERE id=${numeric(id)}`))).toBe(before.messages)
  expect((await control()).calls.length).toBe(before.calls)
  expect(item.posts.length).toBe(before.posts + 1)

  // Direct same-key replay also stays rejected: deletion cannot be bypassed by an already stored key.
  const replay = await api(item.page, `/api/conversations/${id}/messages`, 'POST', sent.body)
  expect(replay.status).toBe(404)
  expect((await control()).calls.length).toBe(before.calls)
  expect(rows(id)).toBe(before.messages)
  observations.push({ label, sessionId, conversationId: id, user, failedQuestion: failed,
    deleteStatus: deleted.status, widgetStatus: 404, directReplayStatus: replay.status,
    preservedPhysicalMessages: rows(id), messageCount: before.messages,
    extraConversations: total() - before.conversations, extraAI: (await control()).calls.length - before.calls,
    extraPersonalConversations: personalCount(user) - before.personal, automaticObservationMs: 300,
    requests: item.replies.filter(value => value.route === `/api/conversations/${id}/messages`) })
  await item.widget.screenshot({ path: path.join(output, `deleted-${label}.png`) })
}

try {
  for (const [index, failed] of [false, true].entries()) {
    await check(`personal deletion rejects ${failed ? 'same-key retry' : 'next question'} without recreation`, async () => {
      const item = await launch()
      const user = await login(item, index + 1)
      await start(item)
      await deletionScenario({ item, user, failed, label: `personal-${index}` })
    })
  }
  let room
  for (const [index, failed] of [false, true].entries()) {
    await check(`student deletion rejects ${failed ? 'same-key retry' : 'next question'} without personal fallback`, async () => {
      if (!room) {
        const teacher = await launch()
        await login(teacher, 9)
        room = await createRoom(teacher, 'PT124 isolated deletion class')
      }
      const item = await launch()
      const user = await login(item, index + 3)
      await joinRoom(item, room.code)
      await expect(item.page).toHaveURL(new RegExp(`/sessions/${room.id}$`))
      await start(item)
      await deletionScenario({ item, user, sessionId: room.id, failed, label: `student-${index}` })
    })
  }
  expect(errors).toEqual([])
} catch (error) {
  failure = { scenario: current, message: String(error), stack: error.stack }
  console.error('FAIL', current, error)
  for (const [index, item] of opened.entries()) {
    await item.widget?.screenshot({ path: path.join(output, `failure-${index}.png`), timeout: 5000 }).catch(() => {})
  }
} finally {
  const cleanup = []
  try {
    await cleanupElectronItems(opened.reverse(), { onStage: result => { cleanup.push(result); console.log('cleanup ' + JSON.stringify(result)) } })
  } catch (error) { failure ??= { scenario: 'cleanup', message: String(error) } }
  const executed = results.length + (failure && current !== 'setup' && results.length < 4 ? 1 : 0)
  const report = { startedUTC: started, endedUTC: new Date().toISOString(),
    sourceSha: 'a567a13cd760fcfaeef05d0d8a5404ea47d7e7a7',
    collected: 4, executed, passed: results.filter(value => value.passed).length,
    failed: failure ? 1 : 0, unexecuted: 4 - executed, results, observations, failure, cleanup, rendererErrors: errors }
  await writeFile(path.join(output, 'ui-result.json'), JSON.stringify(report, null, 2))
  console.log(JSON.stringify({ passed: report.passed, failed: report.failed, unexecuted: report.unexecuted }))
  if (failure) process.exitCode = 1
}

