import { test, expect, _electron } from '@playwright/test'
import electronPath from 'electron'
import { mkdtemp, writeFile } from 'node:fs/promises'
import path from 'node:path'
import os from 'node:os'
import { fileURLToPath } from 'node:url'
import { login, createRoom, joinRoom } from '../e2e/fixtures.js'
import { cleanupElectronItems } from '../helpers/electronCleanup.mjs'
const front = fileURLToPath(new URL('../../', import.meta.url))
const opened = []
async function launch() {
  const item = { profile: await mkdtemp(path.join(os.tmpdir(), 'tutipal-e2e-profile-')), application: null, page: null }
  opened.push(item)
  item.application = await _electron.launch({ executablePath: electronPath, cwd: front, chromiumSandbox: true,
    args: ['--allow-loopback-in-peer-connection', '--disable-renderer-backgrounding', path.join(front, 'tests/e2e/entry.cjs')],
    env: { ...process.env, TUTIPAL_E2E_PROFILE: item.profile, TUTIPAL_SPRING_URL: 'http://127.0.0.1:28080' } })
  await expect.poll(() => {
    item.page = item.application.windows().find(p => new URL(p.url()).protocol === 'http:'
      && !['/widget', '/overlay'].includes(new URL(p.url()).pathname))
    return !!item.page
  }).toBe(true)
  await expect(item.page.getByRole('button', { name: '개발용 로그인 (내 PC 전용)', exact: true })).toBeVisible()
  return item
}
test.afterEach(async ({}, info) => {
  const observations = []
  try {
    for (const item of opened) if (item.page && !item.page.isClosed()) await item.page.evaluate(() => {
      for (const c of window.pt120Captures ?? []) { clearInterval(c.timer); c.track.stop() }
    })
  } finally {
    try { await cleanupElectronItems(opened.splice(0).reverse(), { onStage: result => observations.push(result) }) }
    finally {
      const file = info.outputPath('fixture-cleanup.json')
      await writeFile(file, JSON.stringify(observations))
      await info.attach('fixture-cleanup.json', { path: file, contentType: 'application/json' })
    }
  }
})
async function trayState(student) {
  return student.application.evaluate(() => ({
    label: global.pt120Menu?.getMenuItemById('help-share-target')?.label,
    enabled: global.pt120Menu?.getMenuItemById('help-share-stop')?.enabled === true,
  }))
}
async function frames(teacher) {
  return teacher.page.locator('.help-viewer .screen-frame video').evaluateAll(vs => vs.reduce((n, v) => n + v.getVideoPlaybackQuality().totalVideoFrames, 0))
}

test('PT120 the real tray stops a background student publisher and requires fresh selection/consent', async ({}, info) => {
  const teacher = await launch(), student = await launch()
  await student.application.evaluate(({ Menu, ipcMain, desktopCapturer, screen, nativeImage }) => {
    const build = Menu.buildFromTemplate.bind(Menu)
    Menu.buildFromTemplate = template => {
      const menu = build(template)
      if (template.some(item => item.id === 'help-share-stop')) global.pt120Menu = menu
      return menu
    }
    ipcMain.on('help-share-state', (_e, ticket, active) => { if (active === true) global.pt120Ticket = ticket })
    // Only generated metadata/thumbnail; never enumerate/capture the user's displays.
    desktopCapturer.getSources = async () => [{ id: 'screen:120:0', name: 'PT120 generated canvas',
      display_id: String(screen.getPrimaryDisplay().id), thumbnail: nativeImage.createFromBitmap(Buffer.alloc(16, 200), { width: 2, height: 2 }) }]
  })
  await login(teacher, 1); await login(student, 2)
  const room = await createRoom(teacher, 'PT120 tray stop')
  await joinRoom(student, room.code)
  await student.page.evaluate(() => {
    window.pt120Captures = []
    navigator.mediaDevices.getDisplayMedia = async () => {
      const canvas = document.createElement('canvas'); canvas.width = 320; canvas.height = 180
      const context = canvas.getContext('2d'); let frame = 0
      const paint = () => { context.fillStyle = frame++ % 2 ? '#215caa' : '#f4a340'; context.fillRect(0, 0, 320, 180) }
      paint()
      const stream = canvas.captureStream(10), track = stream.getVideoTracks()[0], timer = setInterval(paint, 100)
      window.pt120Captures.push({ track, timer })
      return stream
    }
  })
  await student.page.getByRole('button', { name: '✋ 도움 요청', exact: true }).click()
  const dialog = student.page.getByRole('dialog', { name: '선생님에게 도움 요청' })
  await dialog.getByRole('textbox').fill('PT120 generated video')
  await dialog.getByRole('checkbox').check()
  await dialog.getByRole('button', { name: '요청 보내기', exact: true }).click()
  await teacher.page.getByRole('tab', { name: /^도움 요청/ }).click()
  await teacher.page.getByRole('button', { name: '수락', exact: true }).click()
  const picker = student.page.getByRole('combobox'), consent = student.page.getByRole('checkbox')
  await picker.selectOption('screen:120:0')
  await expect(consent).toBeEnabled(); await consent.check()
  await student.page.getByRole('button', { name: '화면 공유 시작', exact: true }).click()
  await expect.poll(() => frames(teacher)).toBeGreaterThan(2)
  await expect.poll(() => trayState(student)).toEqual({ label: '공유 중: PT120 generated canvas', enabled: true })
  expect(await student.page.evaluate(async () => {
    try { await window.desktop.prepareHelpShare('screen:120:0'); return false }
    catch { return true }
  })).toBe(true)
  // Widget and foreign frame cannot clear even a current synthetic selection ticket.
  await student.application.evaluate(({ ipcMain, BrowserWindow }) => {
    const widget = BrowserWindow.getAllWindows().find(w => new URL(w.webContents.getURL()).pathname === '/widget')
    ipcMain.emit('help-share-state', { sender: widget.webContents, senderFrame: widget.webContents.mainFrame }, global.pt120Ticket, false)
    const main = BrowserWindow.getAllWindows().find(w => new URL(w.webContents.getURL()).pathname.startsWith('/sessions/'))
    ipcMain.emit('help-share-state', { sender: main.webContents, senderFrame: { url: 'https://foreign.invalid/sessions/1' } }, global.pt120Ticket, false)
  })
  expect((await trayState(student)).enabled).toBe(true)
  const background = await student.application.evaluate(({ BrowserWindow }) => {
    const main = BrowserWindow.getAllWindows().find(w => new URL(w.webContents.getURL()).pathname.startsWith('/sessions/'))
    main.minimize(); main.hide()
    return { minimized: main.isMinimized(), visible: main.isVisible() }
  })
  expect(background.visible).toBe(false)
  await student.application.evaluate(() => global.pt120Menu.getMenuItemById('help-share-stop').click())
  await expect.poll(() => student.page.evaluate(() => window.pt120Captures.every(c => c.track.readyState === 'ended'))).toBe(true)
  await expect(teacher.page.getByText('학생 화면을 기다리는 중…', { exact: true })).toBeVisible()
  await expect(teacher.page.locator('.help-viewer .screen-frame video')).toHaveCount(0)
  await expect.poll(() => trayState(student)).toEqual({ label: '개별 화면 공유 안 함', enabled: false })
  await expect(picker).toHaveValue(''); await expect(consent).not.toBeChecked()
  await expect(student.page.getByRole('button', { name: '화면 공유 시작', exact: true })).toBeDisabled()
  await expect(student.page.getByRole('region', { name: '개별 도움 채팅', exact: true })).toBeVisible()
  const oldTicket = await student.application.evaluate(() => global.pt120Ticket)
  await student.application.evaluate(({ BrowserWindow }) => {
    const main = BrowserWindow.getAllWindows().find(w => new URL(w.webContents.getURL()).pathname.startsWith('/sessions/'))
    main.restore(); main.showInactive()
  })
  await picker.selectOption('screen:120:0'); await consent.check()
  await student.page.getByRole('button', { name: '화면 공유 시작', exact: true }).click()
  await expect.poll(() => frames(teacher)).toBeGreaterThan(2)
  await student.application.evaluate(({ ipcMain, BrowserWindow }, previous) => {
    const main = BrowserWindow.getAllWindows().find(w => new URL(w.webContents.getURL()).pathname.startsWith('/sessions/'))
    ipcMain.emit('help-share-state', { sender: main.webContents, senderFrame: main.webContents.mainFrame }, previous, false)
    main.webContents.send('help-share-stop', previous)
  }, oldTicket)
  expect((await trayState(student)).enabled).toBe(true)
  expect(await student.page.evaluate(() => window.pt120Captures.length)).toBe(2)
  await expect(student.page.getByRole('button', { name: '화면 공유 중지', exact: true })).toBeVisible()
  await student.application.evaluate(() => global.pt120Menu.getMenuItemById('help-share-stop').click())
  await expect.poll(() => student.page.evaluate(() => window.pt120Captures.every(c => c.track.readyState === 'ended'))).toBe(true)
  const file = info.outputPath('tray-share-stop.json')
  await writeFile(file, JSON.stringify({ actualScreenCaptured: false, background, captureCount: 2, stopped: true, freshConsentRequired: true, staleTicketIgnored: true }))
  await info.attach('tray-share-stop.json', { path: file, contentType: 'application/json' })
})
