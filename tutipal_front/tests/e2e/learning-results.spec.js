import { execFile } from 'node:child_process'
import { promisify } from 'node:util'
import { test, expect, login } from './fixtures.js'

const exec = promisify(execFile)
async function sql(text) {
  const container = process.env.E2E_DB_CONTAINER ?? `tutipal-pt24-${process.env.GITHUB_RUN_ID}`
  if (!/^(tutipal-pt24-\d+|tutipal-pt101-results-check)$/.test(container)) throw new Error('Disposable container required')
  return exec('docker', ['exec', container, 'psql', '-U', 'tutipal_e2e', '-d', 'tutipal_e2e', '-v', 'ON_ERROR_STOP=1', '-c', text], { windowsHide: true })
}
async function seed(app) {
  const id = await app.page.evaluate(async () => (await (await fetch('/api/users/me')).json()).id)
  if (!Number.isSafeInteger(id) || id < 1) throw new Error('Invalid synthetic owner')
  // A unique ID range per developer account, only inside the disposable database.
  const b = 100000 + id * 1000
  await sql(`
    INSERT INTO study_sessions(id,created_at,updated_at,title,topic,invite_code,owner_id,ended_at,status)
    SELECT ${b}+n,now(),now(),'PT101 수업 '||n,'수학',lpad((${b}+n)::text,6,'0'),${id},
      CASE WHEN n IN (3,4) THEN now() ELSE NULL END,
      CASE WHEN n=4 THEN 'CANCELLED' ELSE 'OPEN' END FROM generate_series(1,7)n;
    INSERT INTO session_participants(created_at,updated_at,session_id,user_id,role)
    SELECT now(),now(),${b}+n,${id},CASE WHEN n=6 THEN 'TEACHER' ELSE 'STUDENT' END
      FROM generate_series(1,7)n WHERE n <> 5;
    INSERT INTO quizzes(id,created_at,updated_at,session_id,type,question,choices,answer_index,model_answer,closes_at)
    SELECT ${b}+100+n,now(),now(),${b}+CASE WHEN n<=23 THEN 1 WHEN n=24 THEN 2 ELSE n-22 END,
      CASE WHEN n=24 THEN 'TEXT' ELSE 'CHOICE' END,
      CASE WHEN n<=25 THEN '기록 '||lpad(n::text,3,'0') ELSE '제외 기록 '||n END,
      CASE WHEN n=24 THEN NULL ELSE ARRAY['첫 보기','둘째 보기'] END,
      CASE WHEN n=24 THEN NULL ELSE 1 END,'비공개 모범답안',now()+interval '1 hour'
      FROM generate_series(1,29)n;
    INSERT INTO quiz_answers(created_at,updated_at,quiz_id,user_id,choice_index,text,correct,graded_by,feedback)
    SELECT '2026-11-25T00:00:00Z'::timestamptz +
      CASE WHEN n=25 THEN interval '19.5 seconds' ELSE n*interval '1 second' END,now(),${b}+100+n,${id},
      CASE WHEN n=24 THEN NULL ELSE 0 END,CASE WHEN n=24 THEN '<script>내 서술 답</script>' ELSE NULL END,
      CASE WHEN n=23 THEN NULL ELSE n%2=0 END,
      CASE WHEN n=23 THEN NULL ELSE 'TEACHER' END,'비공개 피드백' FROM generate_series(1,28)n WHERE n<>27;
  `)
  return { id, b }
}
async function open(app) {
  await app.page.getByRole('link', { name: /내 제출 기록/ }).click()
}
async function get(app, query = '') {
  return app.page.evaluate(async query => {
    const r = await fetch('/api/learning-results' + query)
    return { status: r.status, body: await r.json() }
  }, query)
}

test('본인 제출만 페이지·필터로 조회하고 민감 필드·수업 경계를 격리', async ({ apps }, info) => {
  const owner = await apps.launch(), other = await apps.launch()
  await login(owner, 4); await login(other, 5)
  const { b } = await seed(owner)
  const foreign = await seed(other)
  await sql(`
    INSERT INTO session_participants(created_at,updated_at,session_id,user_id,role)
    VALUES (now(),now(),${b+3},${foreign.id},'STUDENT');
    INSERT INTO quiz_answers(created_at,updated_at,quiz_id,user_id,choice_index,correct,graded_by)
    VALUES (now(),now(),${b+125},${foreign.id},1,true,'TEACHER');
  `)
  await open(owner)
  await expect(owner.page.getByText('전체 25개 · 최근 제출 순', { exact: true })).toBeVisible()
  await expect(owner.page.locator('.result-row')).toHaveCount(20)
  await expect(owner.page.locator('.result-row h2').first()).toHaveText('기록 024')
  await expect(owner.page.getByText('<script>내 서술 답</script>', { exact: false })).toBeVisible()
  await owner.page.screenshot({ path: info.outputPath('learning-results.png') })
  await owner.page.getByRole('button', { name: '다음', exact: true }).click()
  await expect(owner.page.locator('.result-row')).toHaveCount(5)
  await expect(owner.page.locator('.result-row h2').last()).toHaveText('기록 001')
  await owner.page.getByRole('combobox', { name: '수업', exact: true }).selectOption(String(b + 2))
  await expect(owner.page.getByText('전체 1개 · 최근 제출 순', { exact: true })).toBeVisible()
  await expect(owner.page.locator('.result-row h2')).toHaveText('기록 024')
  await owner.page.getByRole('combobox', { name: '수업', exact: true }).selectOption('')
  await owner.page.getByRole('combobox', { name: '판정', exact: true }).selectOption('PENDING')
  await expect(owner.page.locator('.result-row h2')).toHaveText('기록 023')
  const all = await get(owner, '?size=100&userId=' + foreign.id)
  expect(all.status).toBe(200); expect(all.body.totalCount).toBe(25)
  expect((await get(owner, '?verdict=CORRECT')).body.totalCount).toBe(12)
  expect((await get(owner, '?verdict=INCORRECT')).body.totalCount).toBe(12)
  expect(all.body.sessions.map(s => s.id).sort()).toEqual([b + 1, b + 2, b + 3])
  const ended = await get(owner, '?sessionId=' + (b + 3))
  expect(ended.body.totalCount).toBe(1)
  expect(ended.body.items).toMatchObject([{ question: '기록 025', choiceIndex: 0, verdict: 'INCORRECT',
    practiceEligibility: { eligible: false, reason: 'SESSION_ENDED' } }])
  expect(await get(other, '?sessionId=' + (b + 3))).toMatchObject({ body: { totalCount: 1,
    items: [{ choiceIndex: 1, verdict: 'CORRECT' }] } })
  for (const row of all.body.items) {
    expect(Object.keys(row).sort()).toEqual(['answerId','quizId','sessionId','sessionTitle','topic','type','question','choices','choiceIndex','text','submittedAt','verdict','practiceEligibility'].sort())
    expect(row.practiceEligibility).toEqual({ eligible:false, reason: row.sessionId === b + 3 ? 'SESSION_ENDED' : 'OPEN' })
  }
  for (const session of [b + 4,b + 5,b + 6,b + 7,foreign.b + 1,foreign.b + 3,99999999]) {
    const response = await get(owner, '?sessionId=' + session)
    expect(response.body.totalCount).toBe(0); expect(response.body.items).toEqual([])
  }
})

test('목록 자격은 실제 마감·판정과 재판정을 반영하며 조회가 원답안을 바꾸지 않음', async ({ apps }) => {
  const app = await apps.launch(); await login(app, 8)
  const { id, b } = await seed(app)
  await sql(`UPDATE quizzes SET closes_at=now()-interval '1 minute' WHERE id IN (${b+101},${b+102},${b+123},${b+124});
    UPDATE quiz_answers SET correct=false WHERE quiz_id=${b+124};`)
  const snapshot=()=>sql(`SELECT id,quiz_id,choice_index,text,correct,graded_by,feedback FROM quiz_answers WHERE quiz_id BETWEEN ${b+101} AND ${b+129} ORDER BY id`)
  const before=(await snapshot()).stdout
  const all=await get(app,'?size=100')
  expect(all.status).toBe(200);expect(all.body.totalCount).toBe(25)
  const row=id=>all.body.items.find(item=>item.quizId===b+id)
  expect(row(101).practiceEligibility).toEqual({eligible:true,reason:null})
  expect(row(124).type).toBe('TEXT');expect(row(124).practiceEligibility).toEqual({eligible:true,reason:null})
  expect(row(102).practiceEligibility).toEqual({eligible:false,reason:'NOT_WRONG'})
  expect(row(123).practiceEligibility).toEqual({eligible:false,reason:'PENDING'})
  expect(row(103).practiceEligibility).toEqual({eligible:false,reason:'OPEN'})
  expect((await get(app,'?size=1&page=0')).body.items).toHaveLength(1)
  expect((await snapshot()).stdout).toBe(before)
  await sql(`UPDATE quiz_answers SET correct=true,graded_by='TEACHER' WHERE quiz_id=${b+101}`)
  const regraded=await get(app,'?size=100')
  expect(regraded.body.items.find(item=>item.quizId===b+101).practiceEligibility).toEqual({eligible:false,reason:'NOT_WRONG'})
  expect((await get(app,'?verdict=INCORRECT&size=100')).body.items.some(item=>item.quizId===b+101)).toBe(false)
  // Participant deletion retains owned history without calling active-class checks.
  await sql(`DELETE FROM session_participants WHERE user_id=${id} AND session_id=${b+1}`)
  const former = await get(app,'?sessionId='+(b+1)+'&size=100')
  expect(former.status).toBe(200)
  expect(former.body.totalCount).toBe(23)
  for (const item of former.body.items) expect(item.practiceEligibility).toEqual({eligible:false,reason:'SESSION_LEFT'})
})

test('재판정·자진퇴장·강제퇴장·수업 종료 후 새 조회에서 판정과 권한을 갱신', async ({ apps }) => {
  const app = await apps.launch(), teacher = await apps.launch()
  await login(app, 6); await login(teacher, 1)
  const { id, b } = await seed(app)
  const teacherId = await teacher.page.evaluate(async () => (await (await fetch('/api/users/me')).json()).id)
  if (!Number.isSafeInteger(teacherId) || teacherId < 1) throw new Error('Invalid synthetic teacher')
  await sql(`
    UPDATE study_sessions SET owner_id=${teacherId} WHERE id IN (${b+1},${b+2});
    INSERT INTO session_participants(created_at,updated_at,session_id,user_id,role)
    VALUES (now(),now(),${b+1},${teacherId},'TEACHER'), (now(),now(),${b+2},${teacherId},'TEACHER');
    UPDATE quizzes SET closes_at=now()-interval '1 minute' WHERE id IN (${b+101},${b+124});
    UPDATE quiz_answers SET correct=false WHERE quiz_id=${b+124};
  `)
  await open(app)
  await expect(app.page.getByText('전체 25개 · 최근 제출 순', { exact: true })).toBeVisible()
  await app.page.getByRole('combobox', { name: '판정', exact: true }).selectOption('PENDING')
  await expect(app.page.locator('.result-row h2')).toHaveText('기록 023')
  await sql(`UPDATE quiz_answers SET correct=true,graded_by='TEACHER',updated_at=now() WHERE quiz_id=${b + 123}`)
  await app.page.getByRole('button', { name: '새로고침', exact: true }).click()
  await expect(app.page.getByText('조회할 제출 기록이 없어요.', { exact: true })).toBeVisible()
  await app.page.getByRole('combobox', { name: '판정', exact: true }).selectOption('ALL')
  await expect(app.page.getByText('전체 25개 · 최근 제출 순', { exact: true })).toBeVisible()
  await app.page.getByRole('button', { name: '다음', exact: true }).click()
  await expect(app.page.getByText('2 / 2 페이지')).toBeVisible()
  const status = await app.page.evaluate(async id => {
    const csrf = await (await fetch('/api/auth/csrf')).json()
    return (await fetch(`/api/sessions/${id}/participants/me`, { method: 'DELETE', headers: { [csrf.headerName]: csrf.token } })).status
  }, b + 1)
  expect(status).toBe(204)
  await app.page.getByRole('button', { name: '새로고침', exact: true }).click()
  await expect(app.page.getByText('전체 25개 · 최근 제출 순', { exact: true })).toBeVisible()
  await expect(app.page.getByText('2 / 2 페이지')).toBeVisible()
  await expect(app.page.getByText('나가거나 내보내진 수업의 기록은 읽기 전용이에요.').first()).toBeVisible()
  const request = (actor, path, method, body) => actor.page.evaluate(async ({path,method,body}) => {
    const csrf=await (await fetch('/api/auth/csrf')).json()
    return (await fetch(path,{method,headers:{'Content-Type':'application/json',[csrf.headerName]:csrf.token},
      ...(body ? {body:JSON.stringify(body)} : {})})).status
  },{path,method,body})
  const variantRequest = (sessionId,variantQuizId) => ({topic:'수학',sessionId,variantQuizId,
    messages:[{role:'user',content:'변형 연습'}]})
  expect(await request(app,'/api/tutor/chat','POST',variantRequest(b+1,b+101))).toBe(404)
  expect(await request(app,`/api/quizzes/${b+101}/answers`,'POST',{choiceIndex:0})).toBe(404)
  expect(await request(teacher,`/api/sessions/${b+2}/participants/${id}`,'DELETE')).toBe(204)
  const kicked=await get(app,'?sessionId='+(b+2))
  expect(kicked.status).toBe(200)
  expect(kicked.body.items).toMatchObject([{text:'<script>내 서술 답</script>',
    practiceEligibility:{eligible:false,reason:'SESSION_LEFT'}}])
  expect(await request(app,'/api/tutor/chat','POST',variantRequest(b+2,b+124))).toBe(404)
  expect(await request(app,`/api/quizzes/${b+124}/answers`,'POST',{text:'새 서술 답'})).toBe(404)
  expect(await request(app,'/api/sessions/join','POST',{code:String(b+2).padStart(6,'0')})).toBe(403)
  expect((await get(app,'?sessionId='+(b+2))).body.items).toEqual(kicked.body.items)

  expect(await request(app,'/api/sessions/join','POST',{code:String(b+1).padStart(6,'0')})).toBe(200)
  const rejoined = (await get(app,'?sessionId='+(b+1)+'&size=100')).body.items
  expect(rejoined.find(item => item.quizId === b+101).practiceEligibility).toEqual({eligible:true,reason:null})
  const closed = await teacher.page.evaluate(async id => {
    const csrf = await (await fetch('/api/auth/csrf')).json()
    return (await fetch(`/api/sessions/${id}/end`, { method: 'POST', headers: { [csrf.headerName]: csrf.token } })).status
  }, b + 1)
  expect(closed).toBe(200)
  await app.page.getByRole('button', { name: '새로고침', exact: true }).click()
  await expect(app.page.getByText('전체 25개 · 최근 제출 순', { exact: true })).toBeVisible()
  const sessionFilter = app.page.getByRole('combobox', { name: '수업', exact: true })
  await sessionFilter.selectOption(String(b + 1))
  const ended = app.page.locator('.result-row').filter({ hasText: '기록 023' })
  await expect(ended.getByText('종료된 수업의 기록은 읽기 전용이에요.')).toBeVisible()
  await expect(ended.getByRole('button', { name: '변형 연습', exact: true })).toHaveCount(0)
  const denied = await app.page.evaluate(async ({ sessionId, variantQuizId }) => {
    const csrf = await (await fetch('/api/auth/csrf')).json()
    return (await fetch('/api/tutor/chat', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
      body: JSON.stringify({ topic: '수학', sessionId, variantQuizId, messages: [{ role: 'user', content: '변형 연습' }] }),
    })).status
  }, { sessionId: b + 1, variantQuizId: b + 101 })
  expect(denied).toBe(410)

  await sessionFilter.selectOption(String(b + 2))
  const kickedRow = app.page.locator('.result-row').filter({ hasText: '기록 024' })
  await expect(kickedRow.getByText('나가거나 내보내진 수업의 기록은 읽기 전용이에요.')).toBeVisible()
  await expect(kickedRow.getByText('<script>내 서술 답</script>', { exact: false })).toBeVisible()
  await expect(kickedRow.getByRole('button', { name: '변형 연습', exact: true })).toHaveCount(0)
})

test('로딩·실패 재시도와 늦은 이전 필터 응답 무시', async ({ apps }) => {
  const app = await apps.launch(); await login(app, 7); const { b } = await seed(app)
  await app.page.route('**/api/learning-results?*', route => route.fulfill({ status:503,contentType:'application/json',body:JSON.stringify({message:'임시 검사 오류'}) }), { times:1 })
  await open(app)
  await expect(app.page.getByRole('alert')).toContainText('임시 검사 오류')
  await expect(app.page.getByText('전체 0개 · 최근 제출 순')).toHaveCount(0)
  await app.page.getByRole('button', { name:'다시 불러오기',exact:true }).click()
  await expect(app.page.getByText('전체 25개 · 최근 제출 순')).toBeVisible()
  let release
  const gate = new Promise(resolve => { release = resolve })
  let held
  let fulfilled
  const completed = new Promise(resolve => { fulfilled = resolve })
  await app.page.route('**/api/learning-results?*', async route => { held = route; await gate; await route.fulfill({status:200,contentType:'application/json',body:JSON.stringify({items:[],sessions:[],totalCount:999,page:0,size:20,totalPages:50})}); fulfilled() }, {times:1})
  await app.page.getByRole('button', {name:'새로고침',exact:true}).click()
  await expect(app.page.getByRole('status')).toHaveText('제출 기록을 불러오는 중이에요…')
  await expect.poll(() => !!held).toBe(true)
  await app.page.getByRole('combobox', {name:'판정',exact:true}).selectOption('PENDING')
  await expect(app.page.locator('.result-row h2')).toHaveText('기록 023')
  release()
  await completed
  await expect(app.page.locator('.result-row h2')).toHaveText('기록 023')
  await expect.poll(() => app.page.getByText('전체 999개 · 최근 제출 순').count()).toBe(0)
  expect((await get(app,'?sessionId='+ (b+1)+'&verdict=PENDING')).body.totalCount).toBe(1)
})

const CAPABILITIES = '**/api/tutor/capabilities'
const CHAT = '**/api/tutor/chat'
const event = (name, data) => `event: ${name}\ndata: ${JSON.stringify(data)}\n\n`
const done = event('done', {})
const variant = (data) => event('agent', { route: 'variant', retryable: false, variant: null, ...data })

async function practiceSetup(app, account) {
  await login(app, account)
  const { b } = await seed(app)
  await sql(`UPDATE quizzes SET closes_at=now()-interval '1 minute' WHERE id IN (${b+101},${b+124});
    UPDATE quiz_answers SET correct=false WHERE quiz_id=${b+124};`)
  await app.page.route(CAPABILITIES, route => route.fulfill({ json: { agent: true, variant: true } }))
  await open(app)
  return { b, panel: app.page.getByRole('region', { name: '변형 연습' }) }
}

test('변형 성공은 전용 요청과 완료 이벤트가 필요하고 정답 공개 정책을 반영', async ({ apps }) => {
  const app = await apps.launch()
  const { b, panel } = await practiceSetup(app, 9)
  const bodies = []
  await app.page.route(CHAT, route => {
    const body = route.request().postDataJSON()
    bodies.push(body)
    const choice = body.variantQuizId === b + 101
    return route.fulfill({ contentType: 'text/event-stream', body: variant(choice
      ? { answerHidden: true, variant: { type: 'CHOICE', question: '<b>변형 객관식</b>', choices: ['보기 A', '보기 B'], answerIndex: 1, explanation: '정답 비공개 검사' } }
      : { answerHidden: false, variant: { type: 'TEXT', question: '변형 서술형', modelAnswer: '예시 답안', explanation: '예시 설명' } }) + done })
  })
  const before = (await sql(`SELECT quiz_id,text,correct FROM quiz_answers WHERE quiz_id IN (${b+101},${b+124}) ORDER BY quiz_id`)).stdout
  await app.page.getByRole('button', { name: '변형 연습', exact: true }).click()
  expect(bodies).toEqual([])
  await panel.getByRole('button', { name: '문제 만들기' }).click()
  await expect(panel.getByText('변형 서술형', { exact: true })).toBeVisible()
  await expect(panel.getByRole('note')).toContainText('AI가 만든 연습 문제라 정답이나 해설이 틀릴 수 있어요')
  await panel.getByRole('textbox', { name: '연습 답안' }).fill('로컬 연습 답안')
  await panel.getByText('정답과 해설 보기').click()
  await expect(panel.getByText('예시 답안', { exact: false })).toBeVisible()
  await panel.getByRole('button', { name: '연습 닫기' }).click()
  await app.page.getByRole('combobox', { name: '판정' }).selectOption('INCORRECT')
  await app.page.locator('.result-row').filter({ hasText: '기록 001' }).getByRole('button', { name: '변형 연습' }).click()
  await panel.getByRole('button', { name: '문제 만들기' }).click()
  await expect(panel.getByText('<b>변형 객관식</b>', { exact: true })).toBeVisible()
  await panel.getByRole('radio', { name: '보기 A' }).check()
  await expect(panel.locator('b')).toHaveCount(0)
  await expect(panel.getByText('정답 비공개 검사')).toHaveCount(0)
  await expect(panel.getByText('정답과 해설 보기')).toHaveCount(0)
  expect(bodies.map(body => [body.sessionId, body.variantQuizId])).toEqual([[b+2,b+124], [b+1,b+101]])
  for (const body of bodies) expect(Object.keys(body).sort()).toEqual(['messages','sessionId','topic','variantQuizId'])
  expect((await sql(`SELECT quiz_id,text,correct FROM quiz_answers WHERE quiz_id IN (${b+101},${b+124}) ORDER BY quiz_id`)).stdout).toBe(before)
})

test('일반 응답과 끊긴 응답은 실패하고, 서버가 허용한 경우만 명시적으로 재시도', async ({ apps }) => {
  const app = await apps.launch()
  const { panel } = await practiceSetup(app, 3)
  let calls = 0
  const question = variant({ answerHidden: true, variant: { type: 'TEXT', question: '완료 전 문항' } })
  const responses = [
    event('delta', { t: '일반 답변' }) + done,
    question,
    variant({ retryable: true }) + done,
    question + done,
  ]
  await app.page.route(CHAT, route => route.fulfill({ contentType: 'text/event-stream', body: responses[calls++] }))
  const start = async () => {
    await app.page.getByRole('button', { name: '변형 연습', exact: true }).click()
    await panel.getByRole('button', { name: '문제 만들기' }).click()
  }
  for (let i = 0; i < 2; i++) {
    await start()
    await expect(panel.getByRole('alert')).toBeVisible()
    await expect(panel.getByText('완료 전 문항')).toHaveCount(0)
    await expect(panel.getByRole('button', { name: '다시 만들기' })).toHaveCount(0)
    await panel.getByRole('button', { name: '연습 닫기' }).click()
  }
  await start()
  await expect(panel.getByRole('button', { name: '다시 만들기' })).toBeVisible()
  expect(calls).toBe(3)
  await panel.getByRole('button', { name: '다시 만들기' }).click()
  await expect(panel.getByText('완료 전 문항')).toBeVisible()
  expect(calls).toBe(4)
})

test('가용성 회수, 중지 후 늦은 완료, 재판정 거절과 새 목록을 처리', async ({ apps }) => {
  const app = await apps.launch()
  const { b, panel } = await practiceSetup(app, 2)
  const row = app.page.locator('.result-row').filter({ hasText: '기록 024' })
  await expect(row.getByRole('button', { name: '변형 연습' })).toBeEnabled()
  let posts = 0
  let release
  let responded
  const completed = new Promise(resolve => { responded = resolve })
  const gate = new Promise(resolve => { release = resolve })
  await app.page.route(CHAT, async route => {
    posts++
    if (posts === 1) {
      await gate
      await route.fulfill({ contentType: 'text/event-stream', body: variant({
        answerHidden: true, variant: { type: 'TEXT', question: '중지된 문항' },
      }) + done }).catch(() => {})
      responded()
    } else {
      await route.fulfill({ status: 409, json: { message: '판정 변경' } })
    }
  })
  await row.getByRole('button', { name: '변형 연습' }).click()
  await panel.getByRole('button', { name: '문제 만들기' }).click()
  try {
    await expect.poll(() => posts).toBe(1)
    await panel.getByRole('button', { name: '중지', exact: true }).click()
    await expect(panel.getByRole('status')).toHaveText('문제 만들기를 중지했어요.')
  } finally {
    release()
    if (posts > 0) await completed
  }
  await expect(panel.getByText('중지된 문항')).toHaveCount(0)
  await sql(`UPDATE quiz_answers SET correct=true WHERE quiz_id=${b+124}`)
  await panel.getByRole('button', { name: '문제 만들기' }).click()
  await expect(app.page.getByRole('alert')).toContainText('현재 연습할 수 없어요')
  await expect(row.getByRole('button', { name: '변형 연습' })).toHaveCount(0)
  await expect(row.getByText('정답', { exact: true })).toBeVisible()
  await app.page.route(CAPABILITIES, route => route.fulfill({ json: { agent: false, variant: false } }))
  await app.page.getByRole('button', { name: '새로고침' }).click()
  await expect(app.page.getByText('변형 연습 기능이 꺼져 있어요.')).toBeVisible()
  expect(posts).toBe(2)
})
