import { test, expect, login, createRoom, joinRoom } from './fixtures.js'
import { request, answerRows } from '../helpers/pt20QuizDb.mjs'

test('PT-20 TUT-IT-04-06 열린 교사 답안 창과 정답률은 학생 제출 이벤트로 갱신된다', async ({ apps }, testInfo) => {
  const teacher = await apps.launch()
  const events = []
  teacher.page.on('websocket', socket => socket.on('framereceived', ({ payload }) => {
    if (String(payload).includes('quizStats')) events.push({ at: Date.now() })
  }))
  const a = await apps.launch()
  const b = await apps.launch()
  await login(teacher, 1); await login(a, 2); await login(b, 3)
  const room = await createRoom(teacher, 'PT-20 열린 답안 창')
  for (const student of [a, b]) {
    await joinRoom(student, room.code)
    await expect(student.page.getByText('실시간', { exact: true })).toBeVisible()
  }
  await expect(teacher.page.getByText('실시간', { exact: true })).toBeVisible()
  await teacher.page.getByRole('tab', { name: '이해도 질문' }).click()
  const created = await request(teacher, `/api/sessions/${room.id}/quizzes`, {
    type: 'CHOICE', question: 'PT20 합성 문항 1+1', choices: ['2', '3'], answerIndex: 0, timeLimitSec: 300,
  })
  expect(created.status).toBe(201)
  const row = teacher.page.locator('.quiz-row').filter({ hasText: created.data.question })
  await row.getByRole('button', { name: /답안 보기/ }).click()
  const modal = teacher.page.getByRole('dialog', { name: '학생별 답안 관리' })
  await expect(modal.getByText('응답 0/2 · 정답 0 · 채점 대기 0', { exact: true })).toBeVisible()
  await expect(modal.getByText('아직 응답이 없어요', { exact: true })).toBeVisible()
  // Mark the actual DOM node: a remounted/reopened dialog must not satisfy this test.
  await modal.evaluate(element => { element.dataset.pt20Open = 'original' })
  const observations = []
  for (const [student, choice, count, pct] of [[a, '2', 1, '100%'], [b, '3', 2, '50%']]) {
    const summary = teacher.page.waitForResponse(r => new URL(r.url()).pathname === `/api/sessions/${room.id}/quizzes` && r.request().method() === 'GET')
    const answers = teacher.page.waitForResponse(r => new URL(r.url()).pathname === `/api/quizzes/${created.data.id}/answers` && r.request().method() === 'GET')
    const dialog = student.page.getByRole('dialog', { name: '선생님 질문' })
    await dialog.getByRole('radio', { name: choice, exact: true }).check()
    const started = Date.now()
    await dialog.getByRole('button', { name: '제출', exact: true }).click()
    await expect.poll(() => events.filter(e => e.at >= started).length).toBeGreaterThan(0)
    expect((await summary).status()).toBe(200); expect((await answers).status()).toBe(200)
    await expect(modal.getByText(`응답 ${count}/2 · 정답 1 · 채점 대기 0`, { exact: true })).toBeVisible()
    await expect(modal.locator('.answer-item')).toHaveCount(count)
    await expect(row.locator('.quiz-pct')).toHaveText(pct)
    await expect(modal).toHaveAttribute('data-pt20-open', 'original')
    expect(await modal.evaluate(element => element.open)).toBe(true)
    expect(await answerRows(created.data.id)).toHaveLength(count)
    observations.push({ count, correct: 1, percentage: pct, observedMs: Date.now() - started })
  }
  const final = await request(teacher, `/api/sessions/${room.id}/quizzes`)
  expect(final.data.find(q => q.id === created.data.id)).toMatchObject({ answered: 2, correct: 1, pending: 0, studentCount: 2 })
  await testInfo.attach('pt20-live-stats.json', { body: JSON.stringify({ observations, statsEvents: events.length }), contentType: 'application/json' })
})
