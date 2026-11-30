import { test, expect, login, createRoom, joinRoom } from './fixtures.js'
import { writeFile } from 'node:fs/promises'

function mediaRequests(app) {
  const seen = { tokens: 0, sockets: 0 }
  app.page.on('request', request => {
    if (/^\/api\/help\/\d+\/token$/.test(new URL(request.url()).pathname)) seen.tokens++
  })
  app.page.on('websocket', socket => {
    if (new URL(socket.url()).pathname.startsWith('/livekit/')) seen.sockets++
  })
  return seen
}
async function pair(apps, title) {
  const teacher = await apps.launch(), student = await apps.launch()
  const teacherMedia = mediaRequests(teacher), studentMedia = mediaRequests(student)
  await login(teacher, 1); await login(student, 2)
  const room = await createRoom(teacher, title)
  await joinRoom(student, room.code)
  await teacher.page.getByRole('tab', { name: /^도움 요청/ }).click()
  for (const app of [teacher, student]) await app.page.evaluate(() => {
    window.pt117CaptureAttempts = 0
    navigator.mediaDevices.getDisplayMedia = async () => {
      window.pt117CaptureAttempts++
      throw new DOMException('Synthetic capture denied', 'NotAllowedError')
    }
  })
  return { teacher, student, teacherMedia, studentMedia }
}
async function request(student, shareScreen, message) {
  await student.page.getByRole('button', { name: '✋ 도움 요청', exact: true }).click()
  const dialog = student.page.getByRole('dialog', { name: '선생님에게 도움 요청' })
  await dialog.getByRole('textbox').fill(message)
  await dialog.getByRole('checkbox').setChecked(shareScreen)
  await dialog.getByRole('button', { name: '요청 보내기', exact: true }).click()
  await expect(student.page.getByText('도움 요청 대기 중', { exact: true })).toBeVisible()
}
const chat = app => app.page.getByRole('region', { name: '개별 도움 채팅', exact: true })
async function send(from, to, message) {
  await chat(from).getByRole('textbox').fill(message)
  await chat(from).getByRole('button', { name: '보내기', exact: true }).click()
  await expect(chat(to).getByRole('log')).toContainText(message)
}

test('PT117 chat-only acceptance enters immediately, uses no media and retries failed actions', async ({ apps }, info) => {
  const c = await pair(apps, 'PT117 채팅 전용 진입')
  const { teacher, student } = c
  await request(student, false, 'PT117 텍스트 도움')
  const row = teacher.page.locator('.help-row').filter({ hasText: 'PT117 텍스트 도움' })
  await expect(row).toBeVisible()
  await teacher.page.route('**/api/help/*/accept', route => route.fulfill({ status: 503, json: { message: 'PT117 수락 오류' } }), { times: 1 })
  await row.getByRole('button', { name: '수락', exact: true }).click()
  await expect(teacher.page.getByText('PT117 수락 오류', { exact: true })).toBeVisible()
  await expect(student.page.getByText('도움 요청 대기 중', { exact: true })).toBeVisible()
  await expect(teacher.page.getByRole('region', { name: '개별 도움', exact: true })).toHaveCount(0)
  await row.getByRole('button', { name: '수락', exact: true }).click()
  const viewer = teacher.page.getByRole('region', { name: '개별 도움', exact: true })
  await expect(viewer.getByText('화면 공유 없이 채팅으로 돕고 있어요', { exact: true })).toBeVisible()
  await expect(student.page.getByText('채팅으로 도움받는 중', { exact: true })).toBeVisible()
  await expect(chat(student).getByText('연결됨', { exact: true })).toBeVisible()
  await expect(chat(teacher).getByText('연결됨', { exact: true })).toBeVisible()
  for (const app of [teacher, student]) {
    await expect(app.page.getByText(/선생님 화면 연결을 기다리는 중|학생 화면을 기다리는 중|도움 연결 중/)).toHaveCount(0)
    await expect(app.page.getByRole('toolbar', { name: '그림 도구' })).toHaveCount(0)
  }
  await send(student, teacher, 'PT117 학생 질문')
  await send(teacher, student, 'PT117 선생님 답변')
  // These assertions follow a real HTTP/STOMP round trip, not a timing sleep.
  expect(c.teacherMedia).toEqual({ tokens: 0, sockets: 0 })
  expect(c.studentMedia).toEqual({ tokens: 0, sockets: 0 })
  for (const app of [teacher, student]) expect(await app.page.evaluate(() => window.pt117CaptureAttempts)).toBe(0)
  await teacher.page.route('**/api/help/*/end', route => route.fulfill({ status: 503, json: { message: 'PT117 종료 오류' } }), { times: 1 })
  await viewer.getByRole('button', { name: '⏻ 종료', exact: true }).click()
  await expect(viewer.getByRole('alert')).toHaveText('PT117 종료 오류')
  await expect(chat(student)).toBeVisible()
  await send(student, teacher, '종료 실패 뒤 대화 유지')
  await viewer.getByRole('button', { name: '⏻ 종료', exact: true }).click()
  await expect(viewer).toHaveCount(0)
  await expect(chat(student)).toHaveCount(0)
  await expect(student.page.getByRole('button', { name: '✋ 도움 요청', exact: true })).toBeVisible()
  const file = info.outputPath('chat-only-media.json')
  await writeFile(file, JSON.stringify({ teacher: c.teacherMedia, student: c.studentMedia, roundTrip: true, endRetried: true }))
  await info.attach('chat-only-media.json', { path: file, contentType: 'application/json' })
})

test('PT117 screen request still enters the screen viewer and requests media approval', async ({ apps }) => {
  const c = await pair(apps, 'PT117 화면 도움 진입')
  await request(c.student, true, 'PT117 화면 도움')
  await c.teacher.page.locator('.help-row').filter({ hasText: 'PT117 화면 도움' })
    .getByRole('button', { name: '수락', exact: true }).click()
  await expect(c.teacher.page.getByText(/^학생 화면 ·/)).toBeVisible()
  await expect(c.teacher.page.getByRole('toolbar', { name: '그림 도구' })).toBeVisible()
  await expect.poll(() => c.teacherMedia.tokens).toBeGreaterThan(0)
  await expect.poll(() => c.studentMedia.tokens).toBeGreaterThan(0)
  await expect(c.student.page.getByRole('button', { name: '화면 공유 시작', exact: true })).toBeDisabled()
  for (const app of [c.teacher, c.student]) expect(await app.page.evaluate(() => window.pt117CaptureAttempts)).toBe(0)
})
