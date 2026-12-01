import { test, expect, login, createRoom, joinRoom } from './fixtures.js'
import { request, answerRows, blockAnswerInserts } from '../helpers/pt20QuizDb.mjs'

for (const type of ['CHOICE', 'TEXT']) {
  test(`PT-20 TUT-IT-04-07 ${type} 두 INSERT가 겹쳐도 학생 답안은 하나만 저장·집계된다`, async ({ apps }, testInfo) => {
    test.setTimeout(120_000)
    const teacher = await apps.launch(), student = await apps.launch()
    await login(teacher, 1); await login(student, 2)
    const room = await createRoom(teacher, `PT-20 동시 제출 ${type}`)
    await joinRoom(student, room.code)
    await expect(student.page.getByText('실시간', { exact: true })).toBeVisible()
    const rounds = []
    for (let round = 0; round < 3; round++) {
      const created = await request(teacher, `/api/sessions/${room.id}/quizzes`, {
        type, question: `PT20 ${type} ${round}`, timeLimitSec: 300,
        ...(type === 'CHOICE' ? { choices: ['정답', '오답'], answerIndex: 0 } : { modelAnswer: '합성 답안' }),
      })
      expect(created.status).toBe(201)
      const id = created.data.id
      const payloads = type === 'CHOICE' ? [{ choiceIndex: 0 }, { choiceIndex: 1 }] : [{ text: 'PT20 답안 A' }, { text: 'PT20 답안 B' }]
      if (round % 2) payloads.reverse()
      const csrf = await student.page.evaluate(async () => (await fetch('/api/auth/csrf')).json())
      const blocker = await blockAnswerInserts()
      let replies, waiting
      try {
        await expect.poll(blocker.ready).toBe(true)
        // Start both requests and return immediately, while PostgreSQL holds both INSERTs.
        await student.page.evaluate(({ id, payloads, csrf }) => {
          window.pt20Submission = Promise.all(payloads.map(async body => {
            const response = await fetch(`/api/quizzes/${id}/answers`, { method: 'POST', headers: {
              'Content-Type': 'application/json', [csrf.headerName]: csrf.token,
            }, body: JSON.stringify(body) })
            return { status: response.status, data: await response.json(), sent: body }
          }))
        }, { id, payloads, csrf })
        await expect.poll(async () => { waiting = await blocker.waiting(); return waiting }).toBe(2)
      } finally { await blocker.release() }
      replies = await student.page.evaluate(() => window.pt20Submission)
      expect(replies.map(r => r.status).sort()).toEqual([200, 409])
      const rows = await answerRows(id)
      expect(rows).toHaveLength(1)
      const winner = replies.find(r => r.status === 200)
      if (type === 'CHOICE') expect(rows[0].choice_index).toBe(winner.sent.choiceIndex)
      else expect(rows[0].text).toBe(winner.sent.text)
      const mine = await request(student, `/api/quizzes/${id}`)
      if (type === 'CHOICE') expect(mine.data.myAnswer.choiceIndex).toBe(winner.sent.choiceIndex)
      else expect(mine.data.myAnswer.text).toBe(winner.sent.text)
      const stats = await request(teacher, `/api/sessions/${room.id}/quizzes`)
      expect(stats.data.find(q => q.id === id)).toMatchObject({ answered: 1, studentCount: 1 })
      if (type === 'CHOICE') expect(stats.data.find(q => q.id === id).correct).toBe(winner.sent.choiceIndex === 0 ? 1 : 0)
      rounds.push({ round, waiting, statuses: replies.map(r => r.status), storedRows: rows.length })
      const closed = await request(teacher, `/api/quizzes/${id}/close`, undefined, 'POST')
      expect(closed.status).toBe(200)
      await expect.poll(() => Date.now() > Date.parse(closed.data.closesAt) + 3000).toBe(true)
    }
    await testInfo.attach('pt20-submit-race.json', { body: JSON.stringify({ type, rounds }), contentType: 'application/json' })
  })
}
