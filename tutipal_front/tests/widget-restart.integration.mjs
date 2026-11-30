// Manual test: actual Main/Preload/Widget/HTTP/Spring/PostgreSQL; synthetic OS pixels and AI provider.
import { createRequire } from 'node:module'
import { execFileSync } from 'node:child_process'
import { mkdtemp, writeFile, readFile, stat } from 'node:fs/promises'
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
const { cleanupElectronItems, withDeadline } = await import(pathToFileURL(path.join(front, 'tests/helpers/electronCleanup.mjs')))
const { createRoom, joinRoom } = await import(pathToFileURL(path.join(front, 'tests/e2e/fixtures.js')))
const opened = [], results = [], errors = [], findings = [], observations = [], shutdowns = []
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
async function launch(reusedProfile) {
  const profile = reusedProfile ?? await mkdtemp(path.join(os.tmpdir(), 'tutipal-e2e-profile-'))
  const item = { application: null, profile, page: null, widget: null, posts: [], screenCalls: 0 }
  opened.push(item)
  const application = await _electron.launch({ executablePath: electronPath,
    args: [path.join(front, 'tests/desktop/analysis-session-entry.cjs')], cwd: front, chromiumSandbox: true,
    env: { ...process.env, TUTIPAL_E2E_PROFILE: profile, TUTIPAL_SPRING_URL: backend } })
  item.application = application
  await expect.poll(() => {
    item.page = application.windows().find(page => page.url().startsWith('http:') && !page.url().endsWith('/widget'))
    item.widget = application.windows().find(page => page.url().endsWith('/widget'))
    return !!item.page && !!item.widget
  }).toBe(true)
  for (const page of [item.page, item.widget]) page.on('pageerror', error => errors.push(error.message))
  await item.widget.route('**/api/screen', route => route.fulfill({ contentType: 'application/json',
    body: (item.screenCalls++, JSON.stringify({ schemaVersion: 1, status: 'ready', summary: SCREEN, detail: 'SYNTHETIC_DETAIL', warnings: [], text: SCREEN })) }))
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

// Close without renderer logout/reset or profile deletion. The next launch uses exactly this profile.
async function restart(item) {
  const child = item.application.process()
  const began = new Date().toISOString()
  await withDeadline(() => item.application.close(), 5000, 'restart-electron-close')
  await expect.poll(() => child.exitCode !== null || child.signalCode !== null).toBe(true)
  item.application = null; item.page = null; item.widget = null
  expect((await stat(item.profile)).isDirectory()).toBe(true)
  shutdowns.push({ startedUTC: began, endedUTC: new Date().toISOString(), exited: true,
    profilePreserved: true, rendererLogoutBeforeClose: false })
  const next = await launch(item.profile)
  expect(next.profile).toBe(item.profile)
  opened.splice(opened.indexOf(item), 1) // the relaunched fixture now owns the same retained profile
  return next
}

async function stoppedState(item) {
  expect((await item.page.evaluate(() => window.desktop.getScreenSettings())).enabled).toBe(false)
  expect((await item.page.evaluate(() => window.desktop.captureScreen())).status).toBe('off')
  expect(await item.application.evaluate(() => global.pt119.captures)).toBe(0)
  expect(item.screenCalls).toBe(0)
  await expect(item.widget.getByText(SCREEN, { exact: true })).toHaveCount(0)
  await expect(item.widget.getByText(/DB_REPLY_/)).toHaveCount(0)
  await expect(record(item)).toHaveCount(0)
  await expect(retry(item)).toHaveCount(0)
  expect(item.posts).toEqual([])
}

let item, user, id, unusedPreview, firstProfile
try {
  await check('saved real DB pair survives actual Electron exit and same-profile relaunch with no automatic widget restore', async () => {
    item = await launch()
    firstProfile = item.profile
    user = await login(item, 1)
    await start(item)
    await ask(item, 'DB_RESTART_ORIGINAL'); await confirmed(item)
    id = item.posts.at(-1).id
    expect(rows(id)).toBe(2)
    expect((await item.page.evaluate(() => window.desktop.getScreenSettings())).enabled).toBe(true)
    // start() asserted the analysis summary; the successful question now replaces it with the answer.
    await expect(item.widget.getByText(/DB_REPLY_/)).toBeVisible()
    const disk = JSON.parse(await readFile(path.join(firstProfile, 'screen.json'), 'utf8'))
    expect(disk.enabled).toBe(true)
    const calls = (await control()).calls.length
    item = await restart(item)
    await stoppedState(item)
    expect(rows(id)).toBe(2)
    expect((await control()).calls.length).toBe(calls)
    observations.push({ phase: 'active-analysis-restart', sameProfile: item.profile === firstProfile,
      priorDiskEnabled: disk.enabled, capturesAfterRestart: 0, automaticScreenCalls: 0,
      automaticWidgetMessages: 0, conversationId: id, storedMessages: rows(id) })
  })
  await check('actual logout and same-account relogin query and continue the same stored conversation ID', async () => {
    const logout = await api(item.page, '/logout', 'POST')
    expect(logout.status).toBe(204)
    expect((await api(item.page, '/api/users/me')).status).toBe(401)
    expect(await login(item, 1)).toBe(user)
    await stoppedState(item)
    const detail = await api(item.page, `/api/conversations/${id}`)
    expect(detail.status).toBe(200); expect(String(detail.body.id)).toBe(id)
    const messages = await api(item.page, `/api/conversations/${id}/messages`)
    expect(messages.body.items.length).toBe(2)
    const continuation = item.page.waitForRequest(request => request.method() === 'POST'
      && new URL(request.url()).pathname === `/api/conversations/${id}/messages`)
    await item.page.goto(new URL(`/conversations/${id}`, item.page.url()).href)
    await expect(item.page.locator('.chat-list')).toContainText('DB_RESTART_ORIGINAL')
    await item.page.getByPlaceholder(/이어서 질문하세요/).fill('DB_RESTART_FOLLOWUP')
    await item.page.getByRole('button', { name: '보내기', exact: true }).click()
    await continuation
    await expect.poll(() => rows(id)).toBe(4)
    expect((await api(item.page, `/api/conversations/${id}/messages`)).body.items.length).toBe(4)
    expect(sql('SELECT count(*) FROM ai_conversations')).toBe('1')
    const calls = (await control()).calls
    expect(JSON.stringify(calls.find(call => call.question === 'DB_RESTART_FOLLOWUP').body.context)).toContain('DB_RESTART_ORIGINAL')
    observations.push({ phase: 'same-account-relogin', logout: logout.status, unauthorizedAfterLogout: 401,
      sameUser: true, conversationId: id, resumedMessages: rows(id), conversationCount: 1 })
    await item.page.screenshot({ path: path.join(output, 'same-id-after-relogin.png') })
  })
  await check('unused preview token is lost across a second actual same-profile restart', async () => {
    unusedPreview = await item.page.evaluate(() => window.desktop.previewScreenSource('window:999999999'))
    expect(typeof unusedPreview.previewToken).toBe('string')
    // The token has never been consumed. Do not log/store it or send a start request before shutdown.
    const capturesBefore = await item.application.evaluate(() => global.pt119.captures)
    expect(capturesBefore).toBeGreaterThan(0)
    item = await restart(item)
    await stoppedState(item)
    const rejected = await item.page.evaluate(async preview => {
      try {
        await window.desktop.setScreenSettings({ enabled: true, sourceId: preview.sourceId,
          sourceName: 'PT124 synthetic', previewToken: preview.previewToken })
        return false
      } catch { return true }
    }, { sourceId: unusedPreview.sourceId, previewToken: unusedPreview.previewToken })
    expect(rejected).toBe(true)
    await stoppedState(item)
    observations.push({ phase: 'unused-preview-token-restart', sameProfile: item.profile === firstProfile,
      tokenNeverConsumedBeforeRestart: true, oldTokenRejected: rejected, capturesAfterRejectedStart: 0 })
  })
  await check('relogin alone never starts analysis; fresh preview and explicit start create a fresh widget conversation', async () => {
    await api(item.page, '/logout', 'POST')
    expect(await login(item, 1)).toBe(user)
    await stoppedState(item)
    const withoutPreview = await item.page.evaluate(async () => {
      try {
        await window.desktop.setScreenSettings({ enabled: true, sourceId: 'window:999999999', sourceName: 'PT124 synthetic' })
        return false
      } catch { return true }
    })
    expect(withoutPreview).toBe(true)
    await stoppedState(item)
    await start(item) // real preview IPC followed by an explicit analysis-start IPC
    expect(item.screenCalls).toBeGreaterThan(0)
    await expect(record(item)).toHaveCount(0)
    await ask(item, 'DB_RESTART_NEW_WIDGET'); await confirmed(item)
    const freshId = item.posts.at(-1).id
    expect(freshId).not.toBe(id)
    expect(rows(freshId)).toBe(2); expect(rows(id)).toBe(4)
    expect(sql('SELECT count(*) FROM ai_conversations')).toBe('2')
    observations.push({ phase: 'new-consent-and-widget', noPreviewRejected: true, freshPreviewRequired: true,
      previousConversationId: id, freshConversationId: freshId, previousMessages: 4, freshMessages: 2 })
    expect(errors).toEqual([])
  })
} catch (error) {
  failure = { scenario: current, message: String(error), stack: error.stack }
  console.error('FAIL', current, error)
  for (const [index, value] of opened.entries()) {
    await value.widget?.screenshot({ path: path.join(output, `failure-${index}.png`), timeout: 5000 }).catch(() => {})
  }
} finally {
  const cleanup = []
  try {
    await cleanupElectronItems(opened.reverse(), { onStage: result => { cleanup.push(result); console.log('cleanup ' + JSON.stringify(result)) } })
  } catch (error) { failure ??= { scenario: 'cleanup', message: String(error) } }
  const executed = results.length + (failure && current !== 'setup' && results.length < 4 ? 1 : 0)
  const report = { startedUTC: started, endedUTC: new Date().toISOString(),
    sourceSha: 'a567a13cd760fcfaeef05d0d8a5404ea47d7e7a7', collected: 4, executed,
    passed: results.filter(value => value.passed).length, failed: failure ? 1 : 0, unexecuted: 4 - executed,
    results, observations, shutdowns, failure, cleanup, rendererErrors: errors }
  await writeFile(path.join(output, 'ui-result.json'), JSON.stringify(report, null, 2))
  console.log(JSON.stringify({ passed: report.passed, failed: report.failed, unexecuted: report.unexecuted }))
  if (failure) process.exitCode = 1
}
