import { test, expect, login } from './fixtures.js'

async function createRoomForCopy(app) {
  await login(app, 1)
  const { page } = app
  await page.getByRole('link', { name: /방 만들기/ }).click()
  await page.getByPlaceholder('예: 자바 기초 3주차').fill('PT145 초대 코드 복사')
  await page.getByRole('combobox', { name: '공부할 과목' }).selectOption('수학')
  await page.getByRole('spinbutton', { name: 'AI 대화 보관 기간 (일)' }).fill('14')
  await page.getByRole('button', { name: '만들기', exact: true }).click()
  const invite = page.locator('.invite-code')
  await expect(invite).toBeVisible()
  return invite
}

test('PT145 waits for clipboard success and clears the failure notice after a successful retry', async ({ apps }) => {
  const app = await apps.launch()
  const invite = await createRoomForCopy(app)
  const { page } = app
  const code = await invite.innerText()
  await page.evaluate(() => {
    globalThis.pt145Writes = []
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: {
        writeText(value) {
          globalThis.pt145Writes.push(value)
          if (globalThis.pt145Writes.length === 1) {
            return Promise.reject(new DOMException('Clipboard access denied', 'NotAllowedError'))
          }
          return new Promise(resolve => { globalThis.pt145CompleteWrite = resolve })
        },
      },
    })
  })
  const copy = page.getByRole('button', { name: '복사', exact: true })
  const success = page.getByRole('button', { name: '복사됨', exact: true })
  const notice = page.getByRole('alert').filter({ hasText: '초대 코드를 복사하지 못했어요' })

  await copy.click()
  await expect(notice).toBeVisible()
  await expect(invite).toHaveText(code)
  await expect(success).toHaveCount(0)
  await expect(copy).toBeEnabled()

  await copy.click()
  await expect(page.getByRole('button', { name: '복사 중…', exact: true })).toBeDisabled()
  await expect(success).toHaveCount(0)
  expect(await page.evaluate(() => globalThis.pt145Writes)).toEqual([code, code])
  await page.evaluate(() => globalThis.pt145CompleteWrite())
  await expect(success).toBeEnabled()
  await expect(notice).toHaveCount(0)
  await expect(invite).toHaveText(code)
})

test('PT145 missing clipboard API keeps the invite code and retry available', async ({ apps }) => {
  const app = await apps.launch()
  const invite = await createRoomForCopy(app)
  const { page } = app
  const code = await invite.innerText()
  await page.evaluate(() => Object.defineProperty(navigator, 'clipboard', { configurable: true, value: undefined }))
  const copy = page.getByRole('button', { name: '복사', exact: true })
  await copy.click()
  await expect(page.getByRole('alert')).toContainText('초대 코드를 복사하지 못했어요')
  await expect(page.getByRole('button', { name: '복사됨', exact: true })).toHaveCount(0)
  await expect(copy).toBeEnabled()
  await expect(invite).toHaveText(code)
})
