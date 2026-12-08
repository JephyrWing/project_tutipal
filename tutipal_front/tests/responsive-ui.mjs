// Real React routes with synthetic API and media responses. No DB or OS capture.
import assert from 'node:assert/strict'
import { mkdir, writeFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import path from 'node:path'
import { createServer } from 'vite'
import react from '@vitejs/plugin-react'
import { chromium } from 'playwright'

const root = fileURLToPath(new URL('../', import.meta.url))
const startedAt = new Date().toISOString()
const output = path.join(root, 'test-results/responsive-ui')
await mkdir(output, { recursive: true })
const livekit = `
export const RoomEvent=Object.fromEntries(['TrackSubscribed','TrackUnsubscribed','SignalReconnecting','Reconnecting','Reconnected','Disconnected','ParticipantConnected','ParticipantDisconnected'].map(k=>[k,k]));
export class Room {
 constructor(){this.handlers=new Map();this.state='disconnected';this.remoteParticipants=new Map([['teacher',{identity:'teacher',trackPublications:new Map()}]]);this.localParticipant={trackPublications:new Map()};}
 on(e,fn){this.handlers.set(e,fn);return this} off(){return this}
 async connect(){this.state='connected'} async disconnect(){this.state='disconnected'}
}
`
const server = await createServer({
  root, configFile: false,
  plugins: [react(), {
    name: 'responsive-fixtures', enforce: 'pre',
    resolveId(id) {
      if (id === 'livekit-client') return '\0responsive-livekit'
      if (id.endsWith('/api/realtime') || id === './api/realtime') return '\0responsive-realtime'
    },
    load(id) {
      if (id === '\0responsive-livekit') return livekit
      if (id === '\0responsive-realtime') return 'export function useSessionEvents(){return true}; export function useHelpDrawing(){}'
    },
  }],
  server: { host: '127.0.0.1', port: 0 },
})
let browser
const observations = []
try {
  await server.listen()
  const address = 'http://127.0.0.1:' + server.httpServer.address().port
  browser = await chromium.launch({ channel: 'chrome', headless: true })
  for (const role of ['TEACHER', 'STUDENT']) {
    const page = await browser.newPage()
    const pageErrors = []
    page.on('pageerror', e => pageErrors.push(e.message))
    page.on('console', m => { if (m.type() === 'error') console.error(m.text()) })
    await page.addInitScript(() => {
      window.desktop = {
        helpShareSources: async () => [{ id: 'window:1:0', name: '매우 긴 이름의 학생 실습 메모장.txt', supported: true,
          thumbnail: 'data:image/svg+xml,' + encodeURIComponent('<svg xmlns="http://www.w3.org/2000/svg" width="480" height="270"><rect width="480" height="270" fill="white"/><text x="24" y="60" font-size="24">UI layout fixture</text></svg>') }],
        onHelpShareEnded: () => () => {}, showOverlay() {}, sendOverlayDraw() {},
      }
    })
    await page.route('**/api/**', route => {
      const url = new URL(route.request().url())
      if (!url.pathname.startsWith('/api/')) return route.continue()
      let body = []
      if (/\/(me|auth\/me)$/.test(url.pathname)) body = { id: 1, name: '레이아웃 검사', role: 'USER' }
      else if (url.pathname === '/api/sessions/7') body = {
        id: 7, title: '아주긴수업이름으로화면축소시레이아웃을확인합니다'.repeat(2),
        topic: '프로그래밍', myRole: role, participantCount: 2, inviteCode: 'ABC123', ended: false,
      }
      else if (url.pathname.endsWith('/csrf')) body = { headerName: 'X-CSRF', token: 'synthetic' }
      else if (url.pathname.endsWith('/help')) body = role === 'STUDENT'
        ? [{ id: 17, name: '검사 학생', status: 'ACCEPTED', shareScreen: true }] : []
      else if (url.pathname.endsWith('/token')) body = { url: '/livekit/synthetic', token: 'session-bound' }
      else if (url.pathname.includes('/messages')) body = { items: [], nextCursor: '0', hasMore: false, maxLength: 1000 }
      return route.fulfill({ contentType: 'application/json', body: JSON.stringify(body) })
    })
    await page.goto(address + '/sessions/7')
    await page.locator('.session-head').waitFor({ timeout: 15000 }).catch(async e => {
      console.error(await page.locator('body').innerText())
      await page.screenshot({ path: path.join(output, 'load-failure.png') })
      throw e
    })
    await page.evaluate(() => document.fonts.ready)
    if (role === 'STUDENT') {
      const picker = page.locator('.help-share-picker select')
      await picker.selectOption('window:1:0')
      await page.getByRole('checkbox').check()
      assert.equal(await page.getByRole('button', { name: '화면 공유 시작', exact: true }).isEnabled(), true)
    }
    for (const width of [600, 800, 900, 1000, 1280]) {
      await page.setViewportSize({ width, height: 900 })
      await page.getByRole('tab', { name: role === 'TEACHER' ? '참가자' : '챗봇', exact: true }).waitFor()
      if (role === 'STUDENT') {
        // Hit-test the control without publishing media or changing sharing state.
        await page.getByRole('button', { name: '화면 공유 시작', exact: true }).click({ trial: true })
        await page.locator('.shell-main').evaluate(el => { el.scrollTop = 0 })
      }
      const result = await page.evaluate(() => {
        const head = document.querySelector('.session-head')
        const heading = head.querySelector('h1')
        const tabs = document.querySelector('.tabs')
        const buttons = [...tabs.querySelectorAll('[role=tab]')]
        const rect = head.getBoundingClientRect()
        return {
          headWidth: rect.width, headOverflow: head.scrollWidth > head.clientWidth + 1,
          headingWidth: heading.getBoundingClientRect().width,
          headingHeight: heading.getBoundingClientRect().height,
          badgesSingleLine: [...heading.querySelectorAll('.badge')].every(x => x.clientHeight < 40),
          tabsSingleLine: buttons.every(x => x.getBoundingClientRect().height < 65),
          tabsScrollable: tabs.scrollWidth > tabs.clientWidth,
          bodyOverflow: document.documentElement.scrollWidth > innerWidth + 1,
          pickerOverflow: [...document.querySelectorAll('.help-share-picker')].some(x => x.scrollWidth > x.clientWidth + 1),
        }
      })
      observations.push({ role, width, ...result })
      await page.screenshot({ path: path.join(output, role.toLowerCase() + '-' + width + '.png') })
    }
    await page.setViewportSize({ width: 600, height: 900 })
    const lastTab = page.getByRole('tab').last()
    await lastTab.focus()
    const visible = await lastTab.evaluate(el => {
      const tab = el.getBoundingClientRect(), nav = el.closest('.tabs').getBoundingClientRect()
      return tab.left >= nav.left - 1 && tab.right <= nav.right + 1
    })
    assert.equal(visible, true, `${role}: focused tab must scroll into view`)
    await lastTab.press('Enter')
    assert.equal(await lastTab.getAttribute('aria-selected'), 'true')
    assert.deepEqual(pageErrors, [], `${role}: no rendering errors`)
    await page.close()
  }
  await writeFile(path.join(output, 'observations.json'), JSON.stringify({
    startedAt, finishedAt: new Date().toISOString(),
    environment: { node: process.version, browser: browser.version(), os: process.platform },
    observations,
  }, null, 2))
  console.log(JSON.stringify(observations, null, 2))
  if (process.env.RESPONSIVE_BASELINE !== 'true') {
    for (const row of observations) {
      assert.equal(row.headOverflow, false, JSON.stringify(row))
      assert.equal(row.bodyOverflow, false, JSON.stringify(row))
      assert.equal(row.tabsSingleLine, true, JSON.stringify(row))
      assert.equal(row.pickerOverflow, false, JSON.stringify(row))
      assert.equal(row.badgesSingleLine, true, JSON.stringify(row))
    }
  }
} finally {
  await browser?.close()
  await server.close()
}
