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
const opened = [], results = [], errors = [], findings = []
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
  const item = { application, profile, page: null, widget: null, posts: [] }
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
    if (match) item.posts.push({ id: match[1], body: request.postDataJSON() })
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

let first, firstId, secondId, firstUser, secondUser, classId
try {
  first = await launch()
  firstUser = await login(first, 1)
  await start(first)
  await check('widget duplicate submit persists exactly one pair through real Spring', async () => {
    await ask(first, 'DB_FIRST_QUESTION', true)
    await confirmed(first)
    expect(first.posts.length).toBe(1)
    firstId = first.posts[0].id
    expect(rows(firstId)).toBe(2)
    expect(Number(sql(`SELECT message_count FROM ai_conversations WHERE id=${numeric(firstId)}`))).toBe(2)
    expect((await control()).calls.filter(call => call.question === 'DB_FIRST_QUESTION').length).toBe(1)
    expect(first.posts[0].body.screenSummary).toBe(SCREEN)
  })
  await check('actual record IPC, API/SQL query, same-ID continuation and reload', async () => {
    await record(first).click()
    await expect(first.page).toHaveURL(new RegExp(`/conversations/${firstId}$`))
    await expect(first.page.locator('.chat-list')).toContainText('DB_FIRST_QUESTION')
    await expect(record(first)).toHaveCount(0)
    const list = await api(first.page, `/api/conversations/${firstId}/messages`)
    expect(list.status).toBe(200); expect(list.body.items.length).toBe(2)
    await first.page.getByPlaceholder(/이어서 질문하세요/).fill('DB_RECORD_FOLLOWUP')
    await first.page.getByRole('button', { name: '보내기', exact: true }).click()
    await expect.poll(() => rows(firstId)).toBe(4)
    const calls = (await control()).calls
    expect(JSON.stringify(calls.find(call => call.question === 'DB_RECORD_FOLLOWUP').body)).toContain('DB_FIRST_QUESTION')
    await first.page.reload()
    await expect(first.page.locator('.chat-list')).toContainText('DB_RECORD_FOLLOWUP')
    expect((await api(first.page, `/api/conversations/${firstId}/messages`)).body.items.length).toBe(4)
    await first.page.screenshot({ path: path.join(output, 'same-record.png') })
  })
  await check('lost saved receipt replays one real stored pair without another AI call', async () => {
    await personal(first)
    let lost = true
    const handler = async route => {
      if (route.request().method() !== 'POST' || route.request().headers()['x-pt124-forward']) return route.continue()
      if (!lost) return route.continue()
      lost = false
      const response = await first.widget.evaluate(async ({ url, body }) => {
        const csrf = await (await fetch('/api/auth/csrf')).json()
        const res = await fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token, 'X-PT124-Forward': '1' }, body })
        return { status: res.status, body: await res.text() }
      }, { url: route.request().url(), body: route.request().postData() })
      expect(response.status).toBe(200)
      return route.fulfill({ contentType: 'text/event-stream', body: response.body.split(/event:\s*saved/)[0] })
    }
    await first.widget.route('**/api/conversations/*/messages', handler)
    await ask(first, 'DB_LOST_SAVED')
    await expect(retry(first)).toBeEnabled()
    secondId = first.posts.at(-1).id
    expect(secondId).not.toBe(firstId); expect(rows(secondId)).toBe(2)
    const before = first.posts.at(-1), callCount = (await control()).calls.length
    await retry(first).click(); await confirmed(first)
    expect(first.posts.at(-1)).toEqual(before)
    expect(rows(secondId)).toBe(2); expect((await control()).calls.length).toBe(callCount)
    await first.widget.unroute('**/api/conversations/*/messages', handler)
  })
  await check('real provider failure then explicit retry stores once under the same key', async () => {
    await ask(first, 'DB_FAIL_ONCE_RETRY')
    await expect(retry(first)).toBeEnabled()
    expect(rows(secondId)).toBe(2)
    const before = first.posts.at(-1)
    await retry(first).click(); await confirmed(first)
    expect(first.posts.at(-1)).toEqual(before)
    expect(rows(secondId)).toBe(4)
  })
  await check('stop before saved drops late completion; same-key retry persists one new pair', async () => {
    await ask(first, 'DB_HOLD_STOP')
    await expect(first.widget.getByText(/DB_PARTIAL_/)).toBeVisible()
    const before = first.posts.at(-1)
    await first.widget.getByRole('button', { name: '답변 중지', exact: true }).click()
    await release('DB_HOLD_STOP')
    await expect.poll(async () => (await control()).calls.find(call => call.question === 'DB_HOLD_STOP')?.completed).toBe(true)
    await new Promise(resolve => setTimeout(resolve, 300))
    const stoppedRows = rows(secondId)
    expect([4, 6]).toContain(stoppedRows)
    if (stoppedRows === 6) findings.push({ scenario: current, issue: 'Client stop raced with server completion: one pair committed before disconnect was detected', expectedRows: 4, actualRows: 6 })
    const callsBeforeRetry = (await control()).calls.length
    await expect(retry(first)).toBeEnabled()
    await retry(first).click()
    // A retry is another controlled provider call: release it explicitly after its partial output.
    if (stoppedRows === 4) {
      await expect(first.widget.getByText(/DB_PARTIAL_/)).toBeVisible()
      await release('DB_HOLD_STOP')
    }
    await confirmed(first)
    expect((await control()).calls.length).toBe(callsBeforeRetry + (stoppedRows === 4 ? 1 : 0))
    expect(first.posts.at(-1)).toEqual(before); expect(rows(secondId)).toBe(6)
  })
  await check('stop after actual DB commit preserves saved confirmation without resend', async () => {
    await first.widget.evaluate(() => {
      const original = window.fetch
      window.fetch = async (...args) => {
        const response = await original(...args)
        const input = args[1]?.body
        if (typeof input !== 'string' || !input.includes('DB_AFTER_SAVED')) return response
        const text = await response.text()
        return new Response(new ReadableStream({ start(controller) {
          controller.enqueue(new TextEncoder().encode(text.split(/event:\s*done/)[0]))
          window.releaseAfterSaved = () => controller.close()
        } }), { status: response.status, headers: response.headers })
      }
      window.restoreFetch = () => { window.fetch = original }
    })
    await ask(first, 'DB_AFTER_SAVED')
    await expect.poll(() => first.posts.at(-1).body.content).toBe('DB_AFTER_SAVED')
    await expect(first.widget.getByText('대화 저장 확인됨', { exact: true })).toBeVisible()
    expect(rows(secondId)).toBe(8)
    const posts = first.posts.length
    await first.widget.getByRole('button', { name: '답변 중지', exact: true }).click()
    await first.widget.evaluate(() => { window.releaseAfterSaved(); window.restoreFetch() })
    await expect(record(first)).toBeEnabled(); await expect(retry(first)).toHaveCount(0)
    expect(rows(secondId)).toBe(8); expect(first.posts.length).toBe(posts)
  })
  await check('logout/account transition aborts old widget and does not delete existing owner records', async () => {
    await ask(first, 'DB_HOLD_ACCOUNT')
    await expect(first.widget.getByText(/DB_PARTIAL_/)).toBeVisible()
    await api(first.page, '/logout', 'POST')
    await expect.poll(async () => (await first.page.evaluate(() => window.desktop.getScreenSettings())).enabled).toBe(false)
    secondUser = await login(first, 2)
    await release('DB_HOLD_ACCOUNT')
    await expect.poll(async () => (await control()).calls.find(call => call.question === 'DB_HOLD_ACCOUNT')?.completed).toBe(true)
    await new Promise(resolve => setTimeout(resolve, 300))
    await expect(record(first)).toHaveCount(0); await expect(retry(first)).toHaveCount(0)
    expect(rows(firstId)).toBe(4)
    const detachedRows = rows(secondId)
    expect([8, 10]).toContain(detachedRows)
    if (detachedRows === 10) findings.push({ scenario: current, issue: 'Account detach raced with completion: previous owner retained one extra completed pair', expectedRows: 8, actualRows: 10 })
    expect((await api(first.page, `/api/conversations/${firstId}`)).status).toBe(404)
    expect(sql(`SELECT user_id FROM ai_conversations WHERE id=${numeric(firstId)}`)).toBe(String(firstUser))
  })
  await check('new account requires preview, creates its own ID and sees only its saved conversation', async () => {
    await expect(first.widget.getByText('꺼짐', { exact: true })).toBeVisible()
    await start(first)
    await ask(first, 'DB_SECOND_ACCOUNT'); await confirmed(first)
    const id = first.posts.at(-1).id
    expect(id).not.toBe(firstId); expect(id).not.toBe(secondId)
    expect(rows(id)).toBe(2)
    expect(sql(`SELECT user_id FROM ai_conversations WHERE id=${numeric(id)}`)).toBe(String(secondUser))
    const list = await api(first.page, '/api/conversations')
    expect(list.body.items.map(item => String(item.id))).toContain(id)
    expect(list.body.items.map(item => String(item.id))).not.toContain(firstId)
  })
  await check('student widget and record continuation stay in the same real class conversation', async () => {
    const teacher = await launch(); await login(teacher, 3)
    const room = await createRoom(teacher, 'PT124 isolated DB class')
    classId = room.id
    await first.page.goto(new URL('/', first.page.url()).href)
    await joinRoom(first, room.code)
    await expect(first.page).toHaveURL(new RegExp(`/sessions/${classId}$`))
    await expect(record(first)).toHaveCount(0)
    await expect(first.widget.getByText(SCREEN, { exact: true })).toBeVisible()
    await ask(first, 'DB_STUDENT_QUESTION'); await confirmed(first)
    const id = first.posts.at(-1).id
    expect(sql(`SELECT session_id FROM ai_conversations WHERE id=${numeric(id)}`)).toBe(String(classId))
    expect(rows(id)).toBe(2)
    await record(first).click(); await expect(first.page).toHaveURL(new RegExp(`/conversations/${id}$`))
    await expect(first.page.locator('.chat-list')).toContainText('DB_STUDENT_QUESTION')
    await first.page.getByPlaceholder(/이어서 질문하세요/).fill('DB_STUDENT_FOLLOWUP')
    await first.page.getByRole('button', { name: '보내기', exact: true }).click()
    await expect.poll(() => rows(id)).toBe(4)
    expect((await api(first.page, `/api/conversations/${id}/messages`)).body.items.length).toBe(4)
  })
  await check('raw screen snapshot is sent to Agent but absent from conversation/memory/summary SQL rows', async () => {
    const calls = (await control()).calls
    expect(JSON.stringify(calls[0].body.context)).toContain(SCREEN)
    for (const table of ['ai_conversations', 'ai_conversation_messages', 'ai_memories', 'ai_conversation_summaries']) {
      expect(Number(sql(`SELECT count(*) FROM ${table} r WHERE row_to_json(r)::text LIKE '%${SCREEN}%'`))).toBe(0)
    }
    expect(errors).toEqual([])
  })
} catch (error) {
  failure = { scenario: current, message: String(error), stack: error.stack }
  console.error('FAIL', current, error)
  for (const [index, item] of opened.entries()) {
    await item.page?.screenshot({ path: path.join(output, `failure-main-${index}.png`), timeout: 5000 }).catch(() => {})
    await item.widget?.screenshot({ path: path.join(output, `failure-widget-${index}.png`), timeout: 5000 }).catch(() => {})
  }
} finally {
  const cleanup = []
  try {
    for (const question of (await control()).held) await release(question)
    await cleanupElectronItems(opened.reverse(), { onStage: result => { cleanup.push(result); console.log('cleanup ' + JSON.stringify(result)) } })
  } catch (error) { failure ??= { scenario: 'cleanup', message: String(error) } }
  const report = { startedUTC: started, endedUTC: new Date().toISOString(), sourceSha: 'a567a13cd760fcfaeef05d0d8a5404ea47d7e7a7',
    collected: 10, executed: results.length + (failure && current !== 'setup' && results.length < 10 ? 1 : 0), passed: results.filter(result => result.passed).length,
    failed: results.filter(result => !result.passed).length + (failure ? 1 : 0), unexecuted: 10 - results.length - (failure && current !== 'setup' && results.length < 10 ? 1 : 0),
    results, findings, failure, cleanup, rendererErrors: errors }
  await writeFile(path.join(output, 'ui-result.json'), JSON.stringify(report, null, 2))
  console.log(JSON.stringify({ passed: report.passed, failed: report.failed, unexecuted: report.unexecuted }))
  if (failure || findings.length) process.exitCode = 1
}
