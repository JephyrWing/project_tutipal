import { test, expect, _electron } from '@playwright/test'
import electronPath from 'electron'
import { mkdtemp, writeFile } from 'node:fs/promises'
import os from 'node:os'
import path from 'node:path'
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
  // Only this fixture's generated canvases; real display capture is never requested.
  const observations = []
  try {
    for (const item of opened) {
      if (item.page && !item.page.isClosed()) await item.page.evaluate(() => {
        for (const c of window.pt116Captures ?? []) { clearInterval(c.timer); c.track.stop() }
      })
    }
  } finally {
    try { await cleanupElectronItems(opened.splice(0).reverse(), { onStage: stage => observations.push(stage) }) }
    finally {
      const file = info.outputPath('fixture-cleanup.json')
      await writeFile(file, JSON.stringify(observations))
      await info.attach('fixture-cleanup.json', { path: file, contentType: 'application/json' })
    }
  }
})

async function pair() {
  const teacher = await launch(), student = await launch()
  // Replace only the source catalog in this disposable Main process. All app/SDK,
  // bridge, Spring approval and LiveKit transport code stays real.
  await teacher.application.evaluate(({ ipcMain }) => {
    ipcMain.removeHandler('screen-sources')
    ipcMain.handle('screen-sources', () => [{ id: 'window:116:0', name: 'PT116 generated canvas' }])
  })
  await login(teacher, 1); await login(student, 2)
  const room = await createRoom(teacher, 'PT116 class sharing')
  await joinRoom(student, room.code)
  await student.page.getByRole('tab', { name: '라이브', exact: true }).click()
  await teacher.page.evaluate(() => {
    window.pt116Captures = []
    navigator.mediaDevices.getDisplayMedia = async () => {
      const canvas = document.createElement('canvas')
      canvas.width = 320; canvas.height = 180
      const ctx = canvas.getContext('2d')
      let frame = 0
      const paint = () => { ctx.fillStyle = frame++ % 2 ? '#215caa' : '#f4a340'; ctx.fillRect(0, 0, 320, 180) }
      paint()
      const stream = canvas.captureStream(10), track = stream.getVideoTracks()[0]
      const timer = setInterval(paint, 100)
      window.pt116Captures.push({ track, timer })
      return stream
    }
  })
  return { teacher, student, room }
}
const panel = app => app.page.getByRole('region', { name: '수업 화면 공유', exact: true })
async function start(teacher) {
  await teacher.page.getByRole('tab', { name: '화면 공유', exact: true }).click()
  await panel(teacher).getByRole('combobox').selectOption('window:116:0')
  await expect(panel(teacher).getByRole('button', { name: '공유 시작', exact: true })).toBeEnabled()
  await panel(teacher).getByRole('button', { name: '공유 시작', exact: true }).click()
  await expect(panel(teacher).getByRole('button', { name: '공유 중지', exact: true })).toBeVisible()
}
async function frames(student) {
  return student.page.locator('.screen-frame video').evaluateAll(videos => videos.reduce((n, v) => n + v.getVideoPlaybackQuality().totalVideoFrames, 0))
}
async function allStopped(teacher) {
  await expect.poll(() => teacher.page.evaluate(() => window.pt116Captures.every(c => c.track.readyState === 'ended'))).toBe(true)
}

test('PT152 resizes the received video while preserving its ratio and playback', async () => {
  const { teacher, student } = await pair()
  const slider = student.page.getByRole('slider', { name: '화면 크기', exact: true })
  await expect(slider).toHaveCount(0)
  await start(teacher)
  await expect.poll(() => frames(student)).toBeGreaterThan(2)
  const viewport = student.page.getByRole('region', { name: '공유 화면', exact: true })
  const geometry = () => viewport.evaluate((region) => {
    const frame = region.querySelector('.screen-frame').getBoundingClientRect()
    const video = region.querySelector('video')
    return {
      scale: Math.round(100 * frame.width / region.clientWidth),
      aspectRatio: frame.width / frame.height,
      videoAspectRatio: video.videoWidth / video.videoHeight,
      horizontalScroll: region.scrollWidth > region.clientWidth,
    }
  })
  await expect(slider).toHaveValue('100')
  await expect.poll(async () => (await geometry()).scale).toBe(100)

  await slider.press('Home')
  await expect(slider).toHaveAttribute('aria-valuetext', '50%')
  await expect.poll(async () => (await geometry()).scale).toBe(50)
  await slider.press('End')
  await expect(slider).toHaveAttribute('aria-valuetext', '150%')
  await expect.poll(async () => (await geometry()).scale).toBe(150)
  const enlarged = await geometry()
  expect(enlarged.horizontalScroll).toBe(true)
  expect(enlarged.aspectRatio).toBeCloseTo(enlarged.videoAspectRatio, 2)
  const before = await frames(student)
  await expect.poll(() => frames(student)).toBeGreaterThan(before + 2)

  await panel(teacher).getByRole('button', { name: '공유 중지', exact: true }).click()
  await expect(student.page.getByText('대기 중', { exact: true })).toBeVisible()
  await expect(slider).toHaveCount(0)
})

test('student watches the live screen in fullscreen and leaves it by button, Esc or share end', async () => {
  const { teacher, student } = await pair()
  const enter = student.page.getByRole('button', { name: '전체화면', exact: true })
  await expect(enter).toHaveCount(0)
  await start(teacher)
  await expect.poll(() => frames(student)).toBeGreaterThan(2)
  const viewport = student.page.getByRole('region', { name: '공유 화면', exact: true })
  const exit = student.page.getByRole('button', { name: '전체화면 끝내기 (Esc)', exact: true })
  const state = () => viewport.evaluate((region) => {
    const frame = region.querySelector('.screen-frame').getBoundingClientRect()
    return {
      isFullscreen: document.fullscreenElement === region,
      fillsWidth: Math.abs(frame.width - window.innerWidth) <= 2,
      fillsHeight: Math.abs(frame.height - window.innerHeight) <= 2,
    }
  })

  // 슬라이더를 줄여 둬도 전체화면에서는 화면을 꽉 채운다
  await student.page.getByRole('slider', { name: '화면 크기', exact: true }).press('Home')
  await enter.click()
  await expect.poll(async () => (await state()).isFullscreen).toBe(true)
  await expect.poll(async () => { const s = await state(); return s.fillsWidth && s.fillsHeight }).toBe(true)
  const before = await frames(student)
  await expect.poll(() => frames(student)).toBeGreaterThan(before + 2)
  await exit.click()
  await expect.poll(async () => (await state()).isFullscreen).toBe(false)
  await expect(exit).toHaveCount(0)

  await viewport.dblclick()
  await expect.poll(async () => (await state()).isFullscreen).toBe(true)
  await student.page.keyboard.press('Escape')
  await expect.poll(async () => (await state()).isFullscreen).toBe(false)

  await enter.click()
  await expect.poll(async () => (await state()).isFullscreen).toBe(true)
  await panel(teacher).getByRole('button', { name: '공유 중지', exact: true }).click()
  await expect(student.page.getByText('대기 중', { exact: true })).toBeVisible()
  await expect.poll(() => student.page.evaluate(() => document.fullscreenElement === null)).toBe(true)
  await expect(enter).toHaveCount(0)
})

test('PT116 teacher shares across quiz/help tabs and stops from either tab', async ({}, info) => {
  const { teacher, student } = await pair()
  await start(teacher)
  await expect.poll(() => frames(student)).toBeGreaterThan(2)
  const evidence = []
  for (const tab of ['이해도 질문', '도움 요청']) {
    const before = await frames(student)
    await teacher.page.getByRole('tab', { name: tab, exact: true }).click()
    await expect(panel(teacher).getByRole('button', { name: '공유 중지', exact: true })).toBeVisible()
    await expect(panel(teacher).getByRole('combobox')).toBeHidden()
    await expect.poll(() => frames(student)).toBeGreaterThan(before + 2)
    expect(await teacher.page.evaluate(() => window.pt116Captures.length)).toBe(1)
    evidence.push({ tab, framesBefore: before, framesAfter: await frames(student), captures: 1 })
  }
  await panel(teacher).getByRole('button', { name: '공유 중지', exact: true }).click()
  await allStopped(teacher)
  await expect(student.page.getByText('대기 중', { exact: true })).toBeVisible()
  // Returning to the settings tab must not capture again without a new Start.
  await teacher.page.getByRole('tab', { name: '화면 공유', exact: true }).click()
  await expect(panel(teacher).getByText('공유 안 함', { exact: true })).toBeVisible()
  expect(await teacher.page.evaluate(() => window.pt116Captures.length)).toBe(1)
  await start(teacher)
  await expect.poll(() => frames(student)).toBeGreaterThan(2)
  await teacher.page.getByRole('tab', { name: '이해도 질문', exact: true }).click()
  await panel(teacher).getByRole('button', { name: '공유 중지', exact: true }).click()
  await allStopped(teacher)
  await expect(student.page.getByText('대기 중', { exact: true })).toBeVisible()
  // Class end unmounts the persistent host and stops its latest capture.
  await start(teacher)
  await teacher.page.getByRole('tab', { name: '도움 요청', exact: true }).click()
  await teacher.page.getByRole('button', { name: '방 닫기…', exact: true }).click()
  await teacher.page.getByRole('button', { name: '방 닫기', exact: true }).click()
  await expect(teacher.page).toHaveURL(/\/$/)
  await allStopped(teacher)
  await expect(student.page.getByText(/방은 닫혔어요/)).toBeVisible()
  const file = info.outputPath('class-share-tabs.json')
  await writeFile(file, JSON.stringify({ actualScreenCaptured: false, evidence, stopped: true, classEnded: true }))
  await info.attach('class-share-tabs.json', { path: file, contentType: 'application/json' })
})

test('PT116 logout from another tab stops class capture and does not resume on login', async () => {
  const { teacher, student } = await pair()
  await start(teacher)
  await expect.poll(() => frames(student)).toBeGreaterThan(2)
  await teacher.page.getByRole('tab', { name: '도움 요청', exact: true }).click()
  await teacher.page.getByRole('button', { name: '로그아웃', exact: true }).click()
  await expect(teacher.page).toHaveURL(/\/login$/)
  await allStopped(teacher)
  await expect(student.page.getByText('대기 중', { exact: true })).toBeVisible()
  // Use the displayed login screen so the fixture's capture counter survives.
  await teacher.page.getByRole('button', { name: '개발용 로그인 (내 PC 전용)', exact: true }).click()
  await expect(teacher.page.getByRole('heading', { name: '오늘은 무엇을 공부할까요?' })).toBeVisible()
  expect(await teacher.page.evaluate(() => window.pt116Captures.length)).toBe(1)
  await expect(panel(teacher)).toHaveCount(0)
})
