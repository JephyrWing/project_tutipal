import { test, expect, login, createRoom, joinRoom } from './fixtures.js'

const invalidCode = 'ZZZZZZ'
const missingRoom = '코드에 맞는 방이 없어요'

test('PT149 clears an invalid code error after an edit and joins with the valid code', async ({ apps }) => {
  const teacher = await apps.launch()
  const student = await apps.launch()
  await login(teacher, 1)
  await login(student, 2)
  const room = await createRoom(teacher, 'PT149 코드 수정 후 참여')

  await joinRoom(student, invalidCode)
  const alert = student.page.getByRole('alert').filter({ hasText: missingRoom })
  const input = student.page.getByRole('textbox', { name: '초대 코드 6자리' })
  await expect(alert).toBeVisible()
  await input.fill(room.code)
  await expect(alert).toHaveCount(0)
  await student.page.getByRole('button', { name: '입장', exact: true }).click()
  await expect(student.page).toHaveURL(new RegExp(`/sessions/${room.id}$`))
  await expect(student.page.getByRole('heading', { name: /PT149 코드 수정 후 참여/ })).toBeVisible()
})

test('PT149 ignores a delayed failure for an earlier code', async ({ apps }) => {
  const student = await apps.launch()
  await login(student, 2)
  let release
  const responseGate = new Promise(resolve => { release = resolve })
  await student.page.route('**/api/sessions/join', async route => {
    await responseGate
    await route.fulfill({ status: 404, json: { status: 404, message: missingRoom } })
  }, { times: 1 })

  const input = student.page.getByRole('textbox', { name: '초대 코드 6자리' })
  try {
    await joinRoom(student, invalidCode)
    await expect(student.page.getByRole('button', { name: '들어가는 중…', exact: true })).toBeDisabled()
    await input.fill('A7K2Q9')
  } finally {
    release()
  }
  await expect(student.page.getByRole('button', { name: '입장', exact: true })).toBeEnabled()
  await expect(input).toHaveValue('A7K2Q9')
  await expect(student.page.getByRole('alert').filter({ hasText: missingRoom })).toHaveCount(0)
})
