import { execFile } from 'node:child_process'
import { promisify } from 'node:util'
import { expect, login, test } from './fixtures.js'

const exec = promisify(execFile)

async function db(sql) {
  const container = process.env.E2E_DB_CONTAINER ?? `tutipal-pt24-${process.env.GITHUB_RUN_ID}`
  if (!/^(tutipal-pt24-\d+|tutipal-pt137-org)$/.test(container)) {
    throw new Error('Disposable PT-137 database container required')
  }
  return exec('docker', ['exec', container, 'psql', '-U', 'tutipal_e2e', '-d', 'tutipal_e2e',
    '-At', '-v', 'ON_ERROR_STOP=1', '-c', sql], { windowsHide: true })
}

const pad = (n) => String(n).padStart(2, '0')
/** datetime-local 입력 값 (이 PC 시간대) */
const localInput = (date) =>
  `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`

async function readCode(app, name) {
  const code = (await app.page.getByLabel(`${name} 연결 코드`, { exact: true }).innerText()).trim()
  expect(code).toMatch(/^[A-Z0-9]{4}-[A-Z0-9]{4}-[A-Z0-9]{4}$/)
  return code
}

async function claim(app, code) {
  await app.page.getByRole('link', { name: '내 기관', exact: true }).click()
  await app.page.getByRole('textbox', { name: '기관 연결 코드' }).fill(code.replaceAll('-', '').toLowerCase())
  await expect(app.page.getByRole('textbox', { name: '기관 연결 코드' })).toHaveValue(code)
  await app.page.getByRole('button', { name: '연결하기', exact: true }).click()
  await expect(app.page.getByRole('status').filter({ hasText: '연결했어요' })).toBeVisible()
}

test('PT137 시스템 관리자가 기관과 관리자를 만들고, 기관 관리자가 명단 · 강좌 · 회차를 만들면 학생이 코드로 연결해 수업을 본다', async ({ apps }) => {
  test.setTimeout(180_000)
  const suffix = Date.now().toString(36)
  const orgName = `PT137 기관 ${suffix}`
  const adminName = 'PT137 관리자'
  const teacherName = 'PT137 선생님'
  const studentName = 'PT137 학생'
  const courseTitle = `PT137 수학 ${suffix}`

  await db(`INSERT INTO users(created_at, updated_at, name, provider, provider_id, role)
    VALUES (now(), now(), '기관 검사 관리자', 'dev', 'dev-9', 'ADMIN')
    ON CONFLICT (provider, provider_id) DO UPDATE SET role = 'ADMIN'`)
  let orgAdminCode
  try {
    const system = await apps.launch()
    await login(system, 9)
    await system.page.getByRole('link', { name: '기관 관리', exact: true }).click()
    await expect(system.page.getByRole('heading', { name: '기관 관리', exact: true })).toBeVisible()
    const createForm = system.page.getByRole('form', { name: '기관 만들기' })
    await createForm.getByLabel('기관 이름').fill(orgName)
    await createForm.getByRole('button', { name: '기관 만들기' }).click()
    const adminsPanel = system.page.getByRole('region', { name: `${orgName} 기관 관리자` })
    await expect(adminsPanel).toBeVisible()
    await adminsPanel.getByLabel('관리자 이름').fill(adminName)
    await adminsPanel.getByRole('button', { name: '관리자 임명', exact: true }).click()
    orgAdminCode = await readCode(system, adminName)
    await expect(adminsPanel.getByRole('cell', { name: '연결 전' })).toBeVisible()
  } finally {
    await db("UPDATE users SET role = 'USER' WHERE provider = 'dev' AND provider_id = 'dev-9'")
  }

  const orgAdmin = await apps.launch()
  await login(orgAdmin, 8)
  await expect(orgAdmin.page.getByRole('link', { name: '기관 관리', exact: true })).toHaveCount(0)
  await claim(orgAdmin, orgAdminCode)
  await orgAdmin.page.getByRole('link', { name: `${orgName} 기관 관리` }).click()
  await expect(orgAdmin.page.getByRole('heading', { name: `${orgName} 관리` })).toBeVisible()

  const invite = orgAdmin.page.getByRole('form', { name: '명단에 추가' })
  await invite.getByLabel('이름', { exact: true }).fill(teacherName)
  await invite.getByRole('combobox').selectOption('ORG_TEACHER')
  await invite.getByRole('button', { name: '초대하기' }).click()
  const teacherCode = await readCode(orgAdmin, teacherName)
  await invite.getByLabel('이름', { exact: true }).fill(studentName)
  await invite.getByRole('combobox').selectOption('ORG_STUDENT')
  await invite.getByLabel('기관 번호 (선택)').fill('S-137')
  await invite.getByRole('button', { name: '초대하기' }).click()
  const studentCode = await readCode(orgAdmin, studentName)
  const roster = orgAdmin.page.getByRole('table', { name: '기관 명단' })
  await expect(roster.getByRole('row').filter({ hasText: teacherName })).toContainText('연결 전')
  await expect(roster.getByRole('row').filter({ hasText: studentName })).toContainText('S-137')

  // 회차를 만들려면 담당 선생님이 계정과 연결(ACTIVE)되어 있어야 한다.
  const teacher = await apps.launch()
  await login(teacher, 7)
  await claim(teacher, teacherCode)

  await orgAdmin.page.getByRole('tab', { name: '강좌 · 회차' }).click()
  await orgAdmin.page.getByRole('button', { name: '새 강좌', exact: true }).click()
  const courseForm = orgAdmin.page.getByRole('form', { name: '새 강좌' })
  await courseForm.getByLabel('강좌 이름').fill(courseTitle)
  await courseForm.getByLabel('과목').fill('수학')
  await courseForm.getByRole('combobox', { name: /담당 선생님/ }).selectOption({ label: teacherName })
  await courseForm.getByRole('button', { name: '강좌 만들기' }).click()
  const course = orgAdmin.page.getByRole('region', { name: `${courseTitle} 강좌` })
  await expect(course).toBeVisible()

  await course.getByRole('combobox', { name: /학생 추가/ }).selectOption({ label: `${studentName} (S-137) · 연결 전` })
  await course.getByRole('button', { name: '추가', exact: true }).click()
  await expect(course.getByRole('button', { name: `${studentName} 강좌에서 빼기` })).toBeVisible()

  const startsAt = new Date(Date.now() + 60 * 60 * 1000)
  await course.getByLabel('시작 (내 PC 시간)').fill(localInput(startsAt))
  await course.getByRole('button', { name: '회차 만들기', exact: true }).click()
  await expect(course.getByText('회차를 만들었어요.', { exact: true })).toBeVisible()
  await expect(course.getByRole('table', { name: '회차 목록' }).getByText('예정', { exact: true })).toBeVisible()

  await expect(course.getByRole('table', { name: '회차별 출석률' }).getByText('예정', { exact: true })).toBeVisible()

  // PT-146: 담당 선생님을 비우면 경고 배너 · 메뉴 배지, 페이지를 다시 열면 경고 창 → 지정하면 사라진다.
  const banner = orgAdmin.page.getByRole('alert', { name: '담당 선생님 미지정 경고' })
  await expect(banner).toHaveCount(0)
  // 같은 dev 계정이 이전 실행의 다른 기관에서도 관리자일 수 있어서, 메뉴 배지는 시작 값과 비교한다.
  const badgeCount = async () => {
    const badge = orgAdmin.page.getByRole('link', { name: '내 기관', exact: true }).locator('.side-badge')
    // Read once: the badge may disappear between checking presence and reading text.
    const [text] = await badge.allTextContents()
    return Number(text ?? 0)
  }
  const badgeBefore = await badgeCount()
  const courseInfo = course.getByRole('form', { name: '강좌 정보' })
  await courseInfo.getByRole('combobox', { name: /담당 선생님/ }).selectOption('')
  await courseInfo.getByRole('button', { name: '저장', exact: true }).click()
  await expect(course.getByText('강좌 정보를 저장했어요.', { exact: true })).toBeVisible()
  await expect(banner).toContainText('담당 선생님이 없는 강좌 1개')
  await expect.poll(badgeCount).toBe(badgeBefore + 1)
  await orgAdmin.page.reload()
  const alertDialog = orgAdmin.page.getByRole('dialog', { name: '담당 선생님이 없는 강좌' })
  await expect(alertDialog).toContainText(courseTitle)
  await expect(alertDialog).toContainText('남음')
  await alertDialog.getByRole('button', { name: `${courseTitle} 담당 선생님 지정` }).click()
  await expect(alertDialog).toHaveCount(0)
  const reopened = orgAdmin.page.getByRole('region', { name: `${courseTitle} 강좌` })
  const teacherSelect = reopened.getByRole('form', { name: '강좌 정보' }).getByRole('combobox', { name: /담당 선생님/ })
  await expect(teacherSelect).toBeFocused()
  await teacherSelect.selectOption({ label: teacherName })
  await reopened.getByRole('form', { name: '강좌 정보' }).getByRole('button', { name: '저장', exact: true }).click()
  await expect(reopened.getByText('강좌 정보를 저장했어요.', { exact: true })).toBeVisible()
  await expect(banner).toHaveCount(0)
  await expect.poll(badgeCount, { timeout: 30_000 }).toBe(badgeBefore)

  await orgAdmin.page.getByRole('tab', { name: '감사 기록' }).click()
  await expect(orgAdmin.page.getByRole('table', { name: '감사 기록' }).getByText('회차 만듦')).toBeVisible()

  const student = await apps.launch()
  await login(student, 6)
  await student.page.getByRole('link', { name: /방 참여하기/ }).click()
  await student.page.getByRole('link', { name: /기관 코드 입력/ }).click()
  await student.page.getByRole('textbox', { name: '기관 연결 코드' }).fill('ZZZZ-ZZZZ-ZZZZ')
  await student.page.getByRole('button', { name: '연결하기', exact: true }).click()
  await expect(student.page.getByRole('alert')).toContainText('코드를 확인해 주세요')
  await claim(student, studentCode)
  const upcoming = student.page.getByRole('region', { name: '내 기관 수업' })
  const row = upcoming.getByRole('row').filter({ hasText: courseTitle })
  await expect(row).toBeVisible()
  await expect(row.getByText('예정', { exact: true })).toBeVisible()
  await expect(row.getByText(/에 열려요$/)).toBeVisible()
  await expect(row.getByRole('link', { name: /입장/ })).toHaveCount(0)
})
