import { test, expect, login, createRoom, joinRoom } from './fixtures.js'
import { installSyntheticAnalysis, startSyntheticAnalysis } from './synthetic-analysis.js'

async function resize(app, page, minimum) {
  const pathname = new URL(page.url()).pathname
  const inner = await app.application.evaluate(({ BrowserWindow }, { pathname, minimum }) => {
    const win = BrowserWindow.getAllWindows().find(item => new URL(item.webContents.getURL()).pathname === pathname)
    const [minWidth, minHeight] = win.getMinimumSize()
    const widget = pathname === '/widget'
    // The widget is fixed for users. Exercise its renderer at two synthetic sizes
    // without changing the production BrowserWindow policy.
    if (widget) win.setResizable(true)
    const width = widget ? (minimum ? 300 : 440) : (minimum ? minWidth : 1170)
    const height = widget ? (minimum ? 330 : 520) : (minimum ? minHeight : 740)
    win.setSize(width, height)
    return win.getContentSize()
  }, { pathname, minimum })
  await expect.poll(() => page.evaluate(() => [innerWidth, innerHeight])).toEqual(inner)
  return inner
}

async function checkLayout(app, page, modal, controls, { overflow = false, widget = false } = {}) {
  await expect(modal).toBeVisible()
  const initial = await resize(app, page, false)
  const small = await resize(app, page, true)
  expect(small[1]).toBeLessThan(initial[1])
  const panel = widget ? modal : modal.locator('.modal-resize').or(modal.and(page.locator('.modal-resize')))
  const content = modal.locator(widget ? '.screen-analysis-body' : '.modal-scroll')
  for (const minimum of [true, false]) {
    if (!minimum) await resize(app, page, false)
    const bounds = await panel.evaluate(el => {
      const rect = el.getBoundingClientRect()
      return { fits: rect.top >= 0 && rect.left >= 0 && rect.bottom <= innerHeight + 1 && rect.right <= innerWidth + 1,
        scroll: el.scrollHeight - el.clientHeight }
    })
    expect(bounds.fits).toBe(true)
    expect(bounds.scroll).toBeLessThanOrEqual(1)
    if (minimum && overflow) {
      await expect.poll(() => content.evaluate(el => el.scrollHeight > el.clientHeight)).toBe(true)
      await content.evaluate(el => { el.scrollTop = el.scrollHeight })
      await expect.poll(() => content.evaluate(el => el.scrollTop)).toBeGreaterThan(0)
    }
    for (const control of controls) await expect(control).toBeInViewport({ ratio: 1 })
  }
}

test('PT131 teacher quiz, student answer and help controls survive native window resize', async ({ apps }) => {
  const teacher = await apps.launch(), student = await apps.launch()
  await login(teacher, 1); await login(student, 2)
  const room = await createRoom(teacher, 'PT131 창 크기')
  await joinRoom(student, room.code)
  await teacher.page.getByRole('tab', { name: '이해도 질문' }).click()
  await teacher.page.getByRole('button', { name: '직접 문제 출제', exact: true }).click()
  const quiz = teacher.page.getByRole('dialog', { name: '직접 문제 출제' })
  const question = ('긴 질문에서 학생이 확인하는 본문입니다.\n').repeat(27)
  await quiz.getByRole('textbox', { name: '질문', exact: true }).fill(question)
  await quiz.getByPlaceholder('보기 1').fill('첫째')
  await quiz.getByPlaceholder('보기 2').fill('둘째')
  await quiz.getByRole('radio', { name: '1번을 정답으로' }).check()
  const send = quiz.getByRole('button', { name: '전체 학생에게 보내기' })
  await checkLayout(teacher, teacher.page, quiz, [quiz.getByRole('button', { name: '닫기' }), send], { overflow: true })
  await expect(quiz.getByRole('textbox', { name: '질문', exact: true })).toHaveValue(question)
  await send.click()

  const answer = student.page.getByRole('dialog', { name: '선생님 질문' })
  const submit = answer.getByRole('button', { name: '제출', exact: true })
  await checkLayout(student, student.page, answer, [submit], { overflow: true })
  await answer.getByRole('radio', { name: '첫째' }).check()
  await submit.click()
  await answer.getByRole('button', { name: '닫기' }).click()

  await teacher.page.getByRole('button', { name: '1번 답안 보기' }).click()
  const review = teacher.page.getByRole('dialog', { name: '학생별 답안 관리' })
  await checkLayout(teacher, teacher.page, review, [review.getByRole('button', { name: '닫기' })], { overflow: true })
  await review.getByRole('button', { name: '닫기' }).click()
  await student.page.getByRole('button', { name: '✋ 도움 요청', exact: true }).click()
  const help = student.page.getByRole('dialog', { name: '선생님에게 도움 요청' })
  await help.getByRole('textbox').fill('창 크기를 바꿔도 남아 있어야 하는 도움 요청')
  await checkLayout(student, student.page, help, [
    help.getByRole('button', { name: '닫기' }), help.getByRole('button', { name: '요청 보내기' }),
  ])
  await expect(help.getByRole('textbox')).toHaveValue('창 크기를 바꿔도 남아 있어야 하는 도움 요청')
  await help.getByRole('button', { name: '요청 보내기' }).click()
  await expect(student.page.getByText('도움 요청 대기 중', { exact: true })).toBeVisible()
})

test('PT131 long synthetic screen analysis scrolls below the close button', async ({ apps }) => {
  const app = await apps.launch()
  await login(app, 8)
  await expect.poll(() => app.application.windows().some(page => page.url().endsWith('/widget'))).toBe(true)
  const widget = app.application.windows().find(page => page.url().endsWith('/widget'))
  await installSyntheticAnalysis(app)
  await app.application.evaluate(({ ipcMain }) => {
    ipcMain.removeHandler('screen-capture')
    ipcMain.handle('screen-capture', () => ({ status: 'ok', changed: false, image: 'SYNTHETIC_IMAGE', sourceId: 'window:synthetic' }))
    ipcMain.removeHandler('screen-target-status')
    ipcMain.handle('screen-target-status', () => ({ status: 'ok' }))
  })
  const summary = 'PT131 합성 화면 요약'
  await widget.route('**/api/screen', route => route.fulfill({ json: {
    schemaVersion: 1, status: 'ready', summary, detail: '합성 분석 상세 내용입니다.\n'.repeat(60), warnings: [], text: summary,
  } }))
  await widget.route('**/api/review/observe', route => route.fulfill({ json: {} }))
  await startSyntheticAnalysis(app)
  await widget.getByRole('button', { name: '자세히 보기', exact: true }).click()
  const dialog = widget.getByRole('dialog', { name: '화면 분석 상세' })
  const close = dialog.getByRole('button', { name: '상세 닫기' })
  await checkLayout(app, widget, dialog, [close], { widget: true, overflow: true })
  await close.click()
  await expect(dialog).toBeHidden()
})
