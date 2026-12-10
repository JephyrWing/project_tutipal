// Real WidgetPage + real app styles in sandboxed Electron at several window sizes.
// Checks that long screen summaries / answers wrap and scroll inside the bubble and
// that the bubble and its controls never leave the window. Synthetic inputs only.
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
const temp = await mkdtemp(path.join(os.tmpdir(), 'tutipal-widget-layout-'))
const entry = `
import React from 'react';import{createRoot}from'react-dom/client';import{MemoryRouter}from'react-router-dom';
import '/src/styles/global.css';import '/src/styles/app.css';import Widget from '/src/pages/WidgetPage.jsx';
window.desktop={getWidgetChatContext:async()=>({mode:'personal',topic:'수학'}),
 onWidgetChatContextChanged:()=>()=>{},captureScreen:async()=>({status:'ok',image:'SYNTHETIC_IMAGE',changed:false,sourceId:'window:A'}),
 getScreenTargetStatus:async()=>({status:'ok'}),getScreenSettings:async()=>({enabled:true,sourceId:'window:A'}),getReviewDeletionState:async()=>false,
 onReviewDeletionChanged:()=>()=>{},onScreenSettingsChanged:()=>()=>{},openChat:()=>{},openConversation:async()=>({status:'ok'})};
createRoot(document.getElementById('root')).render(React.createElement(MemoryRouter,null,React.createElement(Widget)));
`
const server = await createServer({ root, configFile: false, plugins: [react(), {
  name: 'widget-layout-fixture', enforce: 'pre',
  resolveId: id => id === '/widget-layout-entry.js' ? '\0entry' : null,
  load: id => id === '\0entry' ? entry : null,
  configureServer(s) {
    s.middlewares.use(async (req, res, next) => {
      if (!req.url.startsWith('/widget-layout.html')) return next()
      try {
        res.setHeader('Content-Type', 'text/html')
        res.end(await s.transformIndexHtml('/widget-layout.html', '<div id="root"></div><script type="module" src="/widget-layout-entry.js"></script>'))
      } catch (e) { next(e) }
    })
  },
}], server: { host: '127.0.0.1', port: 0 },
optimizeDeps: { noDiscovery: true, include: ['react', 'react-dom/client', 'react/jsx-dev-runtime', 'react-router-dom'] } })

// Long text with an unbroken token, a URL and code-like lines: the cases that used to overflow.
const longWord = 'ABCDEFGHIJ'.repeat(30)
const summary = ['합성 화면 요약 첫 줄', longWord, 'https://example.com/' + 'very-long-path-segment/'.repeat(8),
  ...Array.from({ length: 25 }, (_, i) => `줄 ${i + 1}: const value${i} = compute(${i}) // 설명이 길게 이어지는 코드 줄`)].join('\n')
const answer = ['합성 답변 첫 줄', longWord, ...Array.from({ length: 30 }, (_, i) => `${i + 1}. 답변 문단이 길게 이어집니다.`)].join('\n')
// Production window is 380x340 (electron/main.cjs); the others cover zoom / small screens.
const sizes = [[380, 340], [300, 330], [280, 400], [440, 520]]

let app, checks = 0
try {
  await server.listen()
  const port = server.httpServer.address().port
  const main = path.join(temp, 'main.cjs')
  await writeFile(main, `const {app,BrowserWindow}=require('electron');app.setPath('userData',${JSON.stringify(path.join(temp, 'profile'))});app.whenReady().then(()=>new BrowserWindow({show:false,useContentSize:true,width:380,height:340,webPreferences:{sandbox:true,contextIsolation:true,nodeIntegration:false}}).loadURL('about:blank'));`)
  const env = { ...process.env }; delete env.ELECTRON_RUN_AS_NODE
  app = await _electron.launch({ executablePath: electronPath, args: [main], env })
  const page = await app.firstWindow(), errors = []
  page.on('pageerror', e => errors.push(e.message))
  await page.route(url => url.pathname.startsWith('/api/'), route => {
    const pathname = new URL(route.request().url()).pathname
    const json = body => route.fulfill({ contentType: 'application/json', body: JSON.stringify(body) })
    if (pathname === '/api/users/me') return json({ id: 1, role: 'USER' })
    if (pathname === '/api/auth/csrf') return json({ headerName: 'X-CSRF', token: 'synthetic' })
    if (pathname === '/api/screen') return json({ summary, detail: 'DETAIL' })
    if (pathname === '/api/review/observe') return json({})
    if (pathname === '/api/conversations') return json({ id: '31' })
    if (/^\/api\/conversations\/[1-9]\d*\/messages$/.test(pathname)) return route.fulfill({ contentType: 'text/event-stream',
      body: `event: delta\ndata: ${JSON.stringify({ t: answer })}\n\nevent: saved\ndata: {"userMessageId":"11","assistantMessageId":"12"}\n\nevent: done\ndata: {}\n\n` }).catch(() => {})
    throw Error('unexpected request ' + pathname)
  })
  const resize = async (width, height) => {
    await app.evaluate(({ BrowserWindow }, [w, h]) => BrowserWindow.getAllWindows()[0].setContentSize(w, h), [width, height])
    await expect.poll(() => page.evaluate(() => [innerWidth, innerHeight])).toEqual([width, height])
  }
  const bubble = page.locator('.widget-bubble')
  /**
   * Bubble inside the window, no horizontal overflow anywhere, every listed control fully visible.
   * `scrolled` controls live in the bubble's scrolling body: they only have to be reachable by scrolling.
   */
  const checkFits = async (label, controls, scrolled = []) => {
    const box = await bubble.evaluate(el => {
      const r = el.getBoundingClientRect(), doc = document.documentElement
      const wide = [...el.querySelectorAll('*')].filter(n => n.scrollWidth > n.clientWidth + 1 && getComputedStyle(n).overflowX !== 'visible')
        .map(n => n.className || n.tagName)
      return { top: r.top, left: r.left, right: r.right, bottom: r.bottom, w: innerWidth, h: innerHeight,
        pageWide: doc.scrollWidth > innerWidth, wide,
        // .widget only scrolls as a last resort; at these sizes the bubble body must absorb the overflow.
        outerScroll: document.querySelector('.widget').scrollHeight - document.querySelector('.widget').clientHeight }
    })
    expect(box.top, label + ' bubble top clipped').toBeGreaterThanOrEqual(0)
    expect(box.left, label + ' bubble left clipped').toBeGreaterThanOrEqual(0)
    expect(box.right, label + ' bubble right clipped').toBeLessThanOrEqual(box.w + 0.5)
    expect(box.bottom, label + ' bubble bottom clipped').toBeLessThanOrEqual(box.h + 0.5)
    expect(box.pageWide, label + ' page scrolls horizontally').toBe(false)
    expect(box.wide, label + ' horizontal scroll inside bubble').toEqual([])
    expect(box.outerScroll, label + ' whole widget scrolls').toBeLessThanOrEqual(1)
    for (const control of controls) await expect(control, label).toBeInViewport({ ratio: 1 })
    for (const control of scrolled) {
      await control.evaluate(el => el.scrollIntoView({ block: 'nearest' }))
      // scrollTop is whole pixels while layout is fractional: allow a sub-pixel sliver.
      await expect(control, label).toBeInViewport({ ratio: 0.95 })
      await expect(page.getByRole('button', { name: '질문하기', exact: true }), label + ' row pushed out by scrolling').toBeInViewport({ ratio: 1 })
    }
  }
  const scrollsInside = async (label, locator) => {
    expect(await locator.evaluate(el => el.scrollHeight > el.clientHeight + 1), label + ' text is not a scroll box').toBe(true)
    // At least about two lines of text stay readable even in the shortest window.
    expect(await locator.evaluate(el => el.clientHeight), label + ' text squeezed away').toBeGreaterThanOrEqual(40)
    await locator.evaluate(el => { el.scrollTop = el.scrollHeight })
    expect(await locator.evaluate(el => el.scrollTop > 0 && Math.abs(el.scrollHeight - el.clientHeight - el.scrollTop) <= 2), label + ' cannot scroll to the end').toBe(true)
    await locator.evaluate(el => { el.scrollTop = 0 })
  }

  await page.goto(`http://127.0.0.1:${port}/widget-layout.html`)
  const text = page.locator('.widget-text')
  await expect(text).toHaveText(summary)
  const askButton = page.getByRole('button', { name: '질문하기', exact: true })
  const pause = page.getByRole('button', { name: '일시정지', exact: true })
  const detail = page.getByRole('button', { name: '자세히 보기', exact: true })

  for (const [w, h] of sizes) {
    await resize(w, h)
    const label = `summary ${w}x${h}`
    await checkFits(label, [askButton, pause, detail])
    await scrollsInside(label, text)
    checks++
  }

  await resize(380, 340)
  await askButton.click()
  const input = page.getByRole('textbox', { name: '화면 질문' })
  const send = page.getByRole('button', { name: '보내기', exact: true })
  for (const [w, h] of sizes) {
    await resize(w, h)
    await checkFits(`ask form ${w}x${h}`, [input, send, page.getByRole('button', { name: '취소' }), askButton])
    checks++
  }

  await resize(380, 340)
  await input.fill('긴 답변을 보여 줘')
  await send.click()
  await expect(text).toHaveText(answer)
  const record = page.getByRole('button', { name: '이 대화 기록 열기', exact: true })
  await expect(record).toBeVisible()
  for (const [w, h] of sizes) {
    await resize(w, h)
    const label = `saved answer ${w}x${h}`
    await checkFits(label, [askButton, pause], [record, page.getByText('대화 저장 확인됨', { exact: true }), detail])
    await scrollsInside(label, text)
    checks++
  }

  expect(errors).toEqual([])
  console.log(`widget layout: sizes=${sizes.length} passed=${checks} failed=0 rendererErrors=${errors.length}`)
} finally {
  await app?.close(); await server.close()
  const resolved = path.resolve(temp)
  if (path.dirname(resolved) !== path.resolve(os.tmpdir()) || !path.basename(resolved).startsWith('tutipal-widget-layout-')) throw Error('Unexpected temp path')
  await rm(resolved, { recursive: true, force: true })
}
