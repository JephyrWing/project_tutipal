// Real WidgetPage and stored SSE client in sandboxed Electron; API/OS/IPC inputs are synthetic.
import { createServer } from 'vite'
import react from '@vitejs/plugin-react'
import { _electron } from 'playwright'
import { expect } from '@playwright/test'
import electronPath from 'electron'
import { mkdtemp, writeFile, rm } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import os from 'node:os'
import path from 'node:path'

const root = fileURLToPath(new URL('../', import.meta.url))
const temp = await mkdtemp(path.join(os.tmpdir(), 'tutipal-widget-storage-'))
const control = { user: 1, summary: '요약 A', creates: [], turns: [], legacy: [], held: [], authHeld: [], meCalls: 0, action: 'ok', role: 'STUDENT', ended: false }
const entry = `
import React from 'react';import{createRoot}from'react-dom/client';import{MemoryRouter}from'react-router-dom';import Widget from '/src/pages/WidgetPage.jsx';
import '/src/styles/global.css';import '/src/styles/app.css';
window.navigation={mode:'personal',topic:'수학'};window.selection={enabled:true,sourceId:'window:A'};window.target='ok';window.opens=[];
window.desktop={getWidgetChatContext:async()=>{if(window.contextGate)await window.contextGate;return {...window.navigation}},
onWidgetChatContextChanged:cb=>{window.fireContext=cb;return()=>{}},
getScreenSettings:async()=>({...window.selection}),onScreenSettingsChanged:cb=>{window.fireSettings=cb;return()=>{}},
getReviewDeletionState:async()=>false,onReviewDeletionChanged:()=>()=>{},cancelScreenCapture:async()=>{},
captureScreen:async()=>({status:window.target,image:'SYNTHETIC_IMAGE',changed:true,sourceId:window.selection.sourceId}),
getScreenTargetStatus:async()=>({status:window.target}),openChat:()=>{window.legacyOpened=true},
openConversation:async id=>{window.opens.push(id);if(window.openGate)await window.openGate;if(window.openFail)throw Error('모의 기록 열기 실패');return{opened:true}}};
createRoot(document.getElementById('root')).render(React.createElement(MemoryRouter,null,React.createElement(Widget)));
`
const server = await createServer({ root, configFile: false, plugins: [react(), {
  name: 'widget-storage-fixture',
  resolveId: id => id === '/storage-entry.js' ? '\0storage-entry' : null,
  load: id => id === '\0storage-entry' ? entry : null,
  configureServer(vite) { vite.middlewares.use(async (req, res, next) => {
    const url = new URL(req.url, 'http://127.0.0.1')
    const p = url.pathname
    if (p === '/storage.html') {
      res.setHeader('Content-Type', 'text/html')
      res.end(await vite.transformIndexHtml(p, '<div id="root"></div><script type="module" src="/storage-entry.js"></script>'))
      return
    }
    if (!p.startsWith('/api/')) return next()
    const json = (value, status = 200) => { res.writeHead(status, { 'Content-Type': 'application/json' }); res.end(JSON.stringify(value)) }
    if (p === '/api/auth/csrf') return json({ headerName: 'X-CSRF', token: 'synthetic' })
    if (p === '/api/users/me') {
      control.meCalls++
      if (control.meCalls === control.holdMeAt) { control.authHeld.push(() => { if (!res.destroyed) json({ message: 'OLD AUTH FAILURE' }, 503) }); return }
      return json({ id: control.user, role: 'USER', name: 'synthetic' })
    }
    if (p.startsWith('/api/sessions/')) return json({ id: Number(p.split('/').at(-1)), myRole: control.role, topic: '수학', ended: control.ended, hideAnswers: false })
    if (p === '/api/review/observe') return json({})
    if (p === '/api/screen') return json({ schemaVersion: 1, status: 'ready', summary: control.summary, detail: 'PRIVATE_DETAIL', warnings: [], text: control.summary })
    let raw = ''
    for await (const chunk of req) raw += chunk
    const body = raw ? JSON.parse(raw) : {}
    if (p === '/api/conversations') {
      const id = String(30 + control.creates.length)
      control.creates.push({ id, body, user: control.user })
      return json({ id })
    }
    if (p === '/api/tutor/chat') {
      control.legacy.push(body)
      res.writeHead(200, { 'Content-Type': 'text/event-stream' })
      return res.end('event: delta\ndata: {"t":"교사 일반 답변"}\n\nevent: done\ndata: {}\n\n')
    }
    if (/^\/api\/conversations\/[1-9]\d*\/messages$/.test(p)) {
      const own = { path: p, body, user: control.user, action: control.action }
      control.turns.push(own)
      if (own.action === 'error') return json({ message: '모의 저장 연결 실패' }, 503)
      res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-store' })
      const delta = () => res.write('event: delta\ndata: ' + JSON.stringify({ t: '답변 ' + control.turns.indexOf(own) }) + '\n\n')
      const saved = () => res.write('event: saved\ndata: {"userMessageId":"11","assistantMessageId":"12"}\n\n')
      const end = () => res.end('event: done\ndata: {}\n\n')
      if (own.action === 'hold') { control.held.push(() => { if (!res.destroyed) { delta(); saved(); end() } }); return }
      delta()
      if (own.action !== 'unsaved') saved()
      if (own.action === 'saved_hold') { control.held.push(() => { if (!res.destroyed) end() }); return }
      return end()
    }
    return json({ message: 'Unexpected fixture API' }, 404)
  }) },
}], server: { host: '127.0.0.1', port: 0 }, optimizeDeps: { noDiscovery: true, include: ['react', 'react-dom/client', 'react/jsx-dev-runtime', 'react-router-dom'] } })

let application, testPage, passed = 0
const started = new Date().toISOString()
const release = () => control.held.splice(0).forEach(fn => fn())
try {
  await server.listen()
  const main = path.join(temp, 'main.cjs')
  await writeFile(main, `const{app,BrowserWindow}=require('electron');app.setPath('userData',${JSON.stringify(path.join(temp, 'profile'))});app.whenReady().then(()=>new BrowserWindow({show:false,width:380,height:340,useContentSize:true,webPreferences:{sandbox:true,contextIsolation:true,nodeIntegration:false}}).loadURL('about:blank'));`)
  const env = { ...process.env }; delete env.ELECTRON_RUN_AS_NODE
  application = await _electron.launch({ executablePath: electronPath, args: [main], env, chromiumSandbox: true })
  const page = await application.firstWindow(), errors = []
  testPage = page
  page.on('pageerror', value => errors.push(value.message))
  await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/storage.html`)
  await expect(page.getByText('요약 A', { exact: true })).toBeVisible()
  const record = () => page.getByRole('button', { name: '이 대화 기록 열기', exact: true })
  const ask = async question => {
    await page.getByRole('button', { name: '질문하기', exact: true }).click()
    await page.getByRole('textbox', { name: '화면 질문' }).fill(question)
    await page.getByRole('button', { name: '보내기', exact: true }).click()
  }
  const context = async change => {
    await page.evaluate(change => { Object.assign(window.navigation, change); window.fireContext() }, change)
    await expect(page.getByText(control.summary, { exact: true })).toBeVisible()
  }
  await page.getByRole('button', { name: '질문하기', exact: true }).click()
  await page.getByRole('textbox', { name: '화면 질문' }).fill('첫 질문')
  await page.evaluate(() => {
    window.contextGate = new Promise(r => { window.releaseContext = r })
    const form = document.querySelector('form')
    for (let i = 0; i < 2; i++) form.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }))
  })
  await expect(page.getByRole('button', { name: '질문하기', exact: true })).toBeDisabled()
  await expect(record()).toHaveCount(0)
  await page.evaluate(() => { window.releaseContext(); window.contextGate = null })
  await expect(page.getByText('대화 저장 확인됨', { exact: true })).toBeVisible()
  await expect(record()).toBeEnabled()
  await expect(record()).toBeInViewport()
  await page.screenshot({ path: process.env.PT124_UI_SCREENSHOT || path.join(root, 'test-results/widget-storage-saved.png') })
  expect(control.creates.length).toBe(1); expect(control.turns.length).toBe(1)
  expect(Object.keys(control.turns[0].body).sort()).toEqual(['clientMessageId', 'content', 'screenSummary'])
  expect(control.turns[0].body.screenSummary).toBe('요약 A')
  expect(JSON.stringify(control.turns)).not.toContain('PRIVATE_DETAIL'); expect(JSON.stringify(control.turns)).not.toContain('SYNTHETIC_IMAGE')
  passed++; console.log('PASS saved receipt, one create/send, summary-only payload and duplicate preflight lock')

  control.action = 'unsaved'
  await page.getByRole('button', { name: '질문하기', exact: true }).click()
  await page.getByRole('textbox', { name: '화면 질문' }).fill('저장 미확인 질문')
  await page.evaluate(() => {
    window.contextGate = new Promise(r => { window.releaseContext = r })
    document.querySelector('form').dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }))
  })
  await expect(record()).toBeDisabled()
  await page.evaluate(() => {
    [...document.querySelectorAll('button')].find(b => b.textContent === '이 대화 기록 열기').click()
    window.releaseContext(); window.contextGate = null
  })
  expect(await page.evaluate(() => window.opens.length)).toBe(0)
  await expect(page.getByText('답변 저장을 확인하지 못했어요.', { exact: true })).toBeVisible()
  await expect(record()).toHaveCount(0)
  const retry = page.getByRole('button', { name: '질문 다시 시도', exact: true })
  await expect(retry).toBeEnabled()
  const unsaved = control.turns.at(-1)
  control.summary = '요약 B'; control.action = 'ok'
  await retry.click(); await expect(record()).toBeEnabled()
  expect(control.turns.at(-1).body).toEqual(unsaved.body)
  expect(control.creates.length).toBe(1)
  passed++; console.log('PASS saved missing is unconfirmed; same conversation/key/summary on explicit retry')

  control.action = 'hold'
  await ask('중지 질문'); await expect.poll(() => control.turns.length).toBe(4)
  await page.getByRole('button', { name: '답변 중지', exact: true }).click()
  release(); await expect(page.getByText('답변을 중지했어요.', { exact: true })).toBeVisible()
  await expect(retry).toBeEnabled(); await expect(record()).toHaveCount(0)
  const stopped = control.turns.at(-1)
  control.action = 'ok'; await retry.click(); await expect(record()).toBeEnabled()
  expect(control.turns.at(-1).body).toEqual(stopped.body)
  passed++; console.log('PASS stop before saved, late response discarded, same-key retry')

  control.action = 'saved_hold'
  await ask('저장 후 중지')
  await expect.poll(() => control.turns.length).toBe(6)
  expect(control.turns.at(-1).action).toBe('saved_hold')
  await expect(page.getByText('대화 저장 확인됨', { exact: true })).toBeVisible()
  await expect(record()).toBeDisabled()
  await page.getByRole('button', { name: '답변 중지', exact: true }).click()
  release(); await expect(record()).toBeEnabled(); await expect(retry).toHaveCount(0)
  passed++; console.log('PASS saved before stop stays confirmed without retry')

  await page.evaluate(() => { window.openFail = true })
  await record().click()
  await expect(page.getByText('모의 기록 열기 실패', { exact: true })).toBeVisible()
  await expect(record()).toBeEnabled()
  await page.evaluate(() => { window.openFail = false; window.openGate = new Promise(r => { window.releaseOpen = r }) })
  await record().click()
  await page.evaluate(() => { for (let i = 0; i < 2; i++) [...document.querySelectorAll('button')].find(b => b.textContent === '이 대화 기록 열기').click() })
  expect(await page.evaluate(() => window.opens)).toEqual(['30', '30'])
  await expect(record()).toBeDisabled()
  await page.evaluate(() => { window.releaseOpen(); window.openGate = null; window.navigation = { mode: 'record', topic: '수학' }; window.fireContext() })
  await expect(record()).toHaveCount(0)
  const turnCount = control.turns.length
  await ask('기록 화면의 새 질문')
  await expect(page.getByText('메인 창에서 개인 학습이나 참여 수업을 열어 주세요.', { exact: true })).toBeVisible()
  expect(control.turns.length).toBe(turnCount)
  passed++; console.log('PASS same-ID record IPC, failure/retry, opening double lock, record page never becomes personal')

  control.action = 'ok'; control.summary = '새 계정 요약'; control.user = 2
  await context({ mode: 'personal', topic: '수학' })
  await ask('새 계정 질문'); await expect(record()).toBeEnabled()
  expect(control.creates.at(-1).user).toBe(2); expect(control.creates.length).toBe(2)
  passed++; console.log('PASS account change creates an independent conversation')

  control.action = 'hold'
  await ask('옛 창 질문'); await expect.poll(() => control.held.length).toBe(1)
  await page.evaluate(() => { window.selection = { enabled: true, sourceId: 'window:B' }; window.fireSettings() })
  release(); await expect(record()).toHaveCount(0); await expect(retry).toHaveCount(0)
  await expect(page.getByText('새 계정 요약', { exact: true })).toBeVisible()
  control.action = 'ok'; await ask('새 창 질문'); await expect(record()).toBeEnabled()
  expect(control.creates.length).toBe(3)
  passed++; console.log('PASS selected-window boundary detaches and drops old request')

  await page.getByRole('button', { name: '일시정지', exact: true }).click()
  await expect(record()).toHaveCount(0); await expect(retry).toHaveCount(0)
  await page.getByRole('button', { name: '다시 시작', exact: true }).click()
  await expect(page.getByText(control.summary, { exact: true })).toBeVisible()
  await ask('다시 분석한 질문'); await expect(record()).toBeEnabled()
  expect(control.creates.length).toBe(4)
  passed++; console.log('PASS analysis pause detaches, restart never restores an old conversation')

  control.holdMeAt = control.meCalls + 2
  await ask('옛 맥락 조회 오류')
  await expect.poll(() => control.authHeld.length).toBe(1)
  await page.evaluate(() => { window.selection = { enabled: true, sourceId: 'window:C' }; window.fireSettings() })
  control.authHeld.splice(0).forEach(fn => fn())
  await expect(page.getByText(control.summary, { exact: true })).toBeVisible()
  await expect(page.getByText('OLD AUTH FAILURE', { exact: true })).toHaveCount(0)
  await expect(record()).toHaveCount(0)
  passed++; console.log('PASS stale context lookup failure never replaces a new selected-window result')

  await context({ mode: 'session', sessionId: 7 })
  await ask('수업 질문'); await expect(record()).toBeEnabled()
  expect(control.creates.at(-1).body).toEqual({ sessionId: 7 })
  passed++; console.log('PASS student session scope comes from navigation and membership')

  control.ended = true
  await ask('종료 후 질문')
  await expect(page.getByText('종료된 수업에서는 새 질문을 보낼 수 없어요.', { exact: true })).toBeVisible()
  await expect(record()).toHaveCount(0)
  control.ended = false; control.role = 'TEACHER'
  await page.evaluate(() => { window.selection.enabled = true; window.fireSettings() })
  await expect(page.getByText(control.summary, { exact: true })).toBeVisible()
  await ask('교사 일반 질문')
  await expect(page.getByText('교사 일반 답변', { exact: true })).toBeVisible()
  await expect(record()).toHaveCount(0); expect(control.legacy.length).toBe(1)
  passed++; console.log('PASS ended session denied; teacher keeps legacy chat without personal storage')

  expect(errors).toEqual([])
  console.log(JSON.stringify({ started, ended: new Date().toISOString(), collected: 11, ran: passed, passed, failed: 0, skipped: 0, rendererErrors: errors }))
} catch (error) {
  console.error('FIRST FAILURE', error)
  await testPage?.screenshot({ path: path.join(root, 'test-results/widget-storage-failure.png') }).catch(() => {})
  throw error
} finally {
  release()
  control.authHeld.splice(0).forEach(fn => fn())
  await application?.close()
  await server.close()
  const resolved = path.resolve(temp)
  if (path.dirname(resolved) !== path.resolve(os.tmpdir()) || !path.basename(resolved).startsWith('tutipal-widget-storage-')) throw Error('Unexpected temporary profile path')
  await rm(resolved, { recursive: true, force: true })
}
