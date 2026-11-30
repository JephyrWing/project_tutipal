import { test, expect, login, joinRoom } from './fixtures.js'

// Synthetic SSE/history text exercises the real sandboxed renderer. It does not
// claim model quality or persistence of these substituted answers.
const MARKDOWN = '# 학습 안내\n\n**핵심 개념**\n\n- 첫 단계\n- 둘째 단계\n\n1. 확인\n2. 복습\n\n\x60\x60\x60js\nconst answer = 42\n\x60\x60\x60'
const evt = (name, value) => `event: ${name}\ndata: ${JSON.stringify(value)}\n\n`
function answer(text, saved = true) {
  return evt('delta', { t: text }) + (saved ? evt('saved', { userMessageId: '90001', assistantMessageId: '90002' }) : '') + evt('done', {})
}
async function open(app, path = '/chat') {
  await app.page.goto(new URL(path, app.page.url()).href)
  await expect(app.page.getByRole('heading', { name: '도우미 챗봇' })).toBeVisible()
}
async function ask(page, text = 'PT106 서식 질문') {
  await page.getByRole('textbox', { name: '질문', exact: true }).fill(text)
  await page.getByRole('button', { name: '보내기', exact: true }).click()
}
async function formatted(page) {
  const body = page.locator('.bubble-ai .answer-markdown').last()
  await expect(body.getByRole('heading', { name: '학습 안내' })).toBeVisible()
  await expect(body.locator('strong')).toHaveText('핵심 개념')
  await expect(body.locator('ul li')).toHaveCount(2)
  await expect(body.locator('ol li')).toHaveCount(2)
  await expect(body.locator('pre code')).toHaveText('const answer = 42\n')
}
async function mockAnswer(page, text = MARKDOWN) {
  await page.route('**/api/conversations/*/messages', route => route.request().method() === 'POST'
    ? route.fulfill({ contentType: 'text/event-stream', body: answer(text) }) : route.continue())
}

test('PT123 personal answer and saved detail render Markdown, user text stays plain', async ({ apps }) => {
  const app = await apps.launch(); await login(app, 1); await open(app)
  await mockAnswer(app.page)
  await ask(app.page, '**사용자 입력**')
  await formatted(app.page)
  await expect(app.page.locator('.bubble-user')).toHaveText('**사용자 입력**')
  await expect(app.page.locator('.bubble-user strong')).toHaveCount(0)
  await expect(app.page.getByRole('status')).toContainText('기록에 저장')
  // The conversation exists in Spring; substitute only history body for UI rendering.
  await app.page.route('**/api/conversations/*/messages*', route => route.fulfill({
    contentType: 'application/json', body: JSON.stringify({ items: [
      { id: '90001', role: 'user', content: '**사용자 입력**', createdAt: new Date().toISOString() },
      { id: '90002', role: 'assistant', content: MARKDOWN, createdAt: new Date().toISOString() },
    ], hasMore: false }),
  }))
  await app.page.getByRole('link', { name: '이 대화 기록 열기' }).click()
  await formatted(app.page)
})

test('PT123 HTML, remote images and unsafe links stay inert; fenced HTML stays text', async ({ apps }) => {
  const app = await apps.launch(); await login(app, 1); await open(app)
  let imageRequests = 0
  app.page.on('request', r => { if (r.url().includes('pt123-image.invalid')) imageRequests++ })
  const unsafe = '<script>globalThis.pt123Executed=true</script>\n\n<img src="https://pt123-image.invalid/raw" onerror="globalThis.pt123Executed=true">\n\n<iframe src="https://pt123-image.invalid/frame"></iframe>\n\n![image](https://pt123-image.invalid/markdown)\n\n[js](javascript:alert%281%29) [data](data:text/html,test) [file](file:///C:/test) [relative](/login) [safe](https://example.com/lesson)\n\n\x60\x60\x60html\n<script>literal code</script>\n\x60\x60\x60'
  await mockAnswer(app.page, unsafe); await ask(app.page)
  const body = app.page.locator('.answer-markdown').last()
  await expect(body.locator('pre code')).toContainText('<script>literal code</script>')
  await expect(body.locator('script,img,iframe')).toHaveCount(0)
  await expect(body.locator('a')).toHaveCount(1)
  await expect(body.getByRole('link', { name: 'safe', exact: true })).toHaveAttribute('href', 'https://example.com/lesson')
  await expect(body.locator('a')).toHaveAttribute('rel', 'noopener noreferrer')
  expect(await app.page.evaluate(() => globalThis.pt123Executed)).toBeUndefined()
  expect(imageRequests).toBe(0)
})

test('PT123 custom subject preserves real stored turn until Enter or blur, including IME', async ({ apps }) => {
  const app = await apps.launch(); await login(app, 1); await open(app)
  await ask(app.page, 'PT106 과목 변경 전 대화')
  await expect(app.page.getByRole('status')).toContainText('기록에 저장')
  const link = await app.page.getByRole('link', { name: '이 대화 기록 열기' }).getAttribute('href')
  const url = app.page.url()
  await app.page.getByRole('combobox', { name: '공부할 과목' }).selectOption('__custom__')
  const input = app.page.getByRole('textbox', { name: '과목 이름 직접 입력' })
  await input.fill('우주 과학')
  await input.dispatchEvent('keydown', { key: 'Enter', code: 'Enter', isComposing: true, keyCode: 229 })
  await expect(app.page).toHaveURL(url)
  await expect(app.page.getByRole('link', { name: '이 대화 기록 열기' })).toHaveAttribute('href', link)
  await expect(app.page.locator('.chat-list')).toContainText('PT106 과목 변경 전 대화')
  await input.press('Enter')
  await expect.poll(() => new URL(app.page.url()).searchParams.get('topic')).toBe('우주 과학')
  await expect(app.page.getByRole('link', { name: '이 대화 기록 열기' })).toHaveCount(0)
  const next = app.page.getByRole('textbox', { name: '과목 이름 직접 입력' })
  await next.fill('   '); await next.press('Tab')
  await expect.poll(() => new URL(app.page.url()).searchParams.get('topic')).toBe('우주 과학')
  await next.fill('  항공 과학  '); await next.press('Tab')
  await expect.poll(() => new URL(app.page.url()).searchParams.get('topic')).toBe('항공 과학')
  await app.page.getByRole('combobox', { name: '공부할 과목' }).selectOption('수학')
  await expect.poll(() => new URL(app.page.url()).searchParams.get('topic')).toBe('수학')
})

test('PT123 pending, failure and retry keep the answer display usable', async ({ apps }) => {
  const app = await apps.launch(); await login(app, 1); await open(app)
  let release, entered
  const waiting = new Promise(resolve => { entered = resolve })
  let calls = 0
  await app.page.route('**/api/conversations/*/messages', async route => {
    if (route.request().method() !== 'POST') return route.continue()
    calls++
    if (calls === 1) {
      entered(); await new Promise(resolve => { release = resolve })
      return route.fulfill({ status: 503, contentType: 'application/json', body: JSON.stringify({ message: '**PT123 임시 오류**' }) })
    }
    return route.fulfill({ contentType: 'text/event-stream', body: answer(MARKDOWN) })
  })
  await ask(app.page); await waiting
  await expect(app.page.locator('.bubble-ai')).toContainText('답변을 생각하는 중')
  await expect(app.page.getByRole('button', { name: '중지', exact: true })).toBeVisible()
  release()
  await expect(app.page.getByRole('alert')).toContainText('**PT123 임시 오류**')
  await expect(app.page.getByRole('alert').locator('strong')).toHaveCount(0)
  await app.page.getByRole('button', { name: '답변 다시 시도' }).click()
  await formatted(app.page)
  expect(calls).toBe(2)
})

test('PT123 custom room subject commits on Enter without submitting; session answer renders Markdown', async ({ apps }) => {
  const teacher = await apps.launch(), student = await apps.launch()
  await login(teacher, 1); await login(student, 2)
  await teacher.page.getByRole('link', { name: /방 만들기/ }).click()
  await teacher.page.getByPlaceholder('예: 자바 기초 3주차').fill('PT123 직접 입력 방')
  await teacher.page.getByRole('spinbutton', { name: 'AI 대화 보관 기간 (일)' }).fill('14')
  await teacher.page.getByRole('combobox', { name: '공부할 과목' }).selectOption('__custom__')
  await teacher.page.getByRole('textbox', { name: '과목 이름 직접 입력' }).fill('천문 관측')
  await teacher.page.getByRole('textbox', { name: '과목 이름 직접 입력' }).press('Enter')
  await expect(teacher.page.locator('.invite-code')).toHaveCount(0)
  await teacher.page.getByRole('button', { name: '만들기', exact: true }).click()
  const code = await teacher.page.locator('.invite-code').innerText()
  await joinRoom(student, code)
  await expect(student.page.getByRole('heading', { name: '도우미 챗봇' })).toBeVisible()
  await expect(student.page.getByText('천문 관측 · 선생님 설정 적용')).toBeVisible()
  await mockAnswer(student.page); await ask(student.page)
  await formatted(student.page)
})

test('PT123 explanation entry renders streamed answer Markdown', async ({ apps }) => {
  const app = await apps.launch(); await login(app, 1)
  await app.page.route('**/api/tutor/chat', route => route.fulfill({ contentType: 'text/event-stream', body: answer(MARKDOWN, false) }))
  await open(app, '/chat?ask=PT123%20explanation')
  await formatted(app.page)
})
