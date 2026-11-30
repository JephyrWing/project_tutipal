import { execFile } from 'node:child_process'
import { promisify } from 'node:util'
import { expect, login, test } from './fixtures.js'

const exec = promisify(execFile)
const listPath = '/api/admin/users'
const suspensionPath = (id) => `/api/admin/users/${id}/suspension`
const rolePath = (id) => `/api/admin/users/${id}/role`

async function db(sql) {
  const container = process.env.E2E_DB_CONTAINER ?? `tutipal-pt24-${process.env.GITHUB_RUN_ID}`
  if (!/^(tutipal-pt24-\d+|tutipal-pt104-users)$/.test(container)) {
    throw new Error('Disposable PT-104 database container required')
  }
  return exec('docker', ['exec', container, 'psql', '-U', 'tutipal_e2e', '-d', 'tutipal_e2e',
    '-At', '-v', 'ON_ERROR_STOP=1', '-c', sql], { windowsHide: true })
}

async function api(app, path, method = 'GET', payload, csrf = true) {
  return app.page.evaluate(async ({ path, method, payload, csrf }) => {
    const headers = {}
    if (csrf && method !== 'GET') {
      const value = await (await fetch('/api/auth/csrf')).json()
      headers[value.headerName] = value.token
    }
    if (payload !== undefined) headers['Content-Type'] = 'application/json'
    const response = await fetch(path, { method, headers, body: JSON.stringify(payload) })
    const text = await response.text()
    const body = response.headers.get('content-type')?.includes('json') && text ? JSON.parse(text) : text
    return { status: response.status, body }
  }, { path, method, payload, csrf })
}

const suspend = (app, id, suspended, version, reason, until = null, csrf = true) =>
  api(app, suspensionPath(id), 'PUT', { suspended, version, reason, until }, csrf)

/** STOMP over the same /ws the app uses; resolves once CONNECTED arrives and keeps the socket on window. */
async function openStomp(app) {
  return app.page.evaluate(() => new Promise((resolve, reject) => {
    const scheme = location.protocol === 'https:' ? 'wss' : 'ws'
    const socket = new WebSocket(`${scheme}://${location.host}/ws`, ['v12.stomp'])
    window.__pt104Socket = socket
    socket.onopen = () => socket.send('CONNECT\naccept-version:1.2\nhost:localhost\n\n\0')
    socket.onmessage = (event) => { if (String(event.data).startsWith('CONNECTED')) resolve(true) }
    socket.onerror = () => reject(new Error('STOMP connection failed'))
    setTimeout(() => reject(new Error('STOMP connection timed out')), 10_000)
  }))
}

const stompState = (app) => app.page.evaluate(() => window.__pt104Socket?.readyState ?? -1)

async function withAdmin(apps, run) {
  await db(`INSERT INTO users(created_at, updated_at, name, provider, provider_id, role)
    VALUES (now(), now(), '사용자 검사 관리자', 'dev', 'dev-9', 'ADMIN')
    ON CONFLICT (provider, provider_id) DO UPDATE SET role = 'ADMIN'`)
  try {
    const admin = await apps.launch()
    expect((await api(admin, listPath)).status).toBe(401)
    await login(admin, 9)
    const me = await api(admin, '/api/users/me')
    expect(me.body.role).toBe('ADMIN')
    await admin.page.getByRole('link', { name: '사용자 관리' }).click()
    await expect(admin.page.getByRole('heading', { name: '사용자 관리', exact: true })).toBeVisible()
    await run(admin, me.body.id)
  } finally {
    await db("UPDATE users SET role = 'USER' WHERE provider = 'dev' AND provider_id = 'dev-9'")
  }
}

async function openUser(admin, name) {
  await admin.page.getByRole('textbox', { name: '이름 검색' }).fill(name)
  await admin.page.getByRole('button', { name: '검색', exact: true }).click()
  await admin.page.getByRole('button', { name: `${name} 관리`, exact: true }).click()
}

async function actFromUi(admin, name, reason, action) {
  await openUser(admin, name)
  await admin.page.getByRole('textbox', { name: '조치 사유' }).fill(reason)
  await admin.page.getByRole('button', { name: action, exact: true }).click()
}

test('PT104 관리자만 사용자를 정지·해제하고 정지 중 기존 세션·STOMP를 회수하며 재로그인을 막는다', async ({ apps }) => {
  const target = await apps.launch()
  await login(target, 3)
  const mine = await api(target, '/api/users/me')
  const targetId = mine.body.id
  expect(Number.isSafeInteger(targetId)).toBe(true)
  const originalName = mine.body.name
  const name = 'PT104 정지 대상'
  expect((await api(target, '/api/users/me/name', 'PATCH', { name })).status).toBe(200)
  try {
    expect((await api(target, listPath)).status).toBe(403)
    expect((await suspend(target, targetId, true, 0, '일반 사용자는 거절')).status).toBe(403)
    expect((await api(target, rolePath(targetId), 'PUT', { role: 'ADMIN', version: 0, reason: '셀프 지정' })).status).toBe(403)
    await expect(target.page.getByRole('link', { name: '사용자 관리' })).toHaveCount(0)

    await openStomp(target)
    expect(await stompState(target)).toBe(1)

    await withAdmin(apps, async (admin, actorId) => {
      expect(Number.isSafeInteger(actorId)).toBe(true)
      // 같은 DB에서 다시 돌려도 되도록 현재 버전을 기준으로 삼는다
      const before = (await api(admin, `${listPath}?q=${encodeURIComponent(name)}`)).body.items
        .find((item) => item.id === targetId)
      expect(before).toMatchObject({ suspended: false, role: 'USER' })
      const base = before.version
      expect((await suspend(admin, targetId, true, base, 'CSRF 없이 거절', null, false)).status).toBe(403)
      expect((await suspend(admin, actorId, true, 0, '본인 정지')).status).toBe(400)
      expect((await suspend(admin, targetId, true, base, '지난 시각', '2000-01-01T00:00:00Z')).status).toBe(400)

      // 정지: 사유와 함께 기록되고, 열린 로그인 세션과 STOMP 연결이 회수된다
      await actFromUi(admin, name, '반복 신고 확인', '이용 정지')
      await expect(admin.page.getByText(/이용을 정지했어요/)).toBeVisible()
      expect((await api(target, '/api/users/me')).status).toBe(401)
      await expect.poll(() => stompState(target), { timeout: 15_000 }).toBe(3)

      // 정지 중 새 로그인 · 새 실시간 연결 차단
      const relogin = await api(target, '/dev/login?n=3', 'POST')
      expect(relogin.status).toBe(403)
      expect(relogin.body.code).toBe('ACCOUNT_SUSPENDED')
      expect((await api(target, '/api/users/me')).status).toBe(401)
      await expect(openStomp(target)).rejects.toThrow()
      await target.page.goto(new URL('/login?dev=3', target.page.url()).href)
      await target.page.getByRole('button', { name: '개발용 로그인 (내 PC 전용)', exact: true }).click()
      await expect(target.page.getByRole('alert')).toContainText('관리자에게 문의')

      // 중복 요청은 기록 없이 성공, 이전 버전으로 다른 상태 요청은 409
      const listed = await api(admin, `${listPath}?q=${encodeURIComponent(name)}`)
      const row = listed.body.items.find((item) => item.id === targetId)
      expect(row).toMatchObject({ suspended: true, suspendedUntil: null, suspensionReason: '반복 신고 확인', version: base + 1 })
      expect(row.providerId).toBeUndefined()
      expect((await suspend(admin, targetId, true, base, '중복 정지')).status).toBe(204)
      expect((await suspend(admin, targetId, false, base, '이전 버전 해제')).status).toBe(409)
      expect((await api(admin, rolePath(targetId), 'PUT', { role: 'ADMIN', version: base + 1, reason: '정지 중 지정' })).status).toBe(409)
      const history = await api(admin, `/api/admin/users/${targetId}/history`)
      expect(history.body[0]).toEqual(expect.objectContaining({ actorId, version: base + 1, action: 'SUSPEND', reason: '반복 신고 확인' }))
      expect(history.body.filter((action) => action.version === base + 1)).toHaveLength(1)

      // 승인된 해제 절차: 해제 뒤 다시 로그인할 수 있다
      await actFromUi(admin, name, '소명 확인 후 해제', '정지 해제')
      await expect(admin.page.getByText('정지를 해제했어요.', { exact: true })).toBeVisible()
      await login(target, 3)
      expect((await api(target, '/api/users/me')).body.id).toBe(targetId)

      // PT-121: 관리자 지정 · 회수, 마지막 관리자 보호
      expect((await api(admin, rolePath(targetId), 'PUT', { role: 'ADMIN', version: base + 2, reason: '운영 담당 추가' })).status).toBe(204)
      expect((await api(target, '/api/users/me')).status).toBe(401)
      await login(target, 3)
      expect((await api(target, listPath)).status).toBe(200)
      expect((await api(admin, rolePath(targetId), 'PUT', { role: 'USER', version: base + 3, reason: '담당 종료' })).status).toBe(204)
      expect((await api(admin, `/api/admin/users/${targetId}/history`)).body.slice(0, 4)
        .map((action) => [action.version - base, action.action]))
        .toEqual([[4, 'REVOKE_ADMIN'], [3, 'GRANT_ADMIN'], [2, 'UNSUSPEND'], [1, 'SUSPEND']])
      const { stdout } = await db("SELECT count(*) FROM users WHERE role = 'ADMIN' AND provider <> 'withdrawn'")
      if (stdout.trim() === '1') {
        const version = Number((await db(`SELECT admin_version FROM users WHERE id = ${actorId}`)).stdout.trim())
        expect((await api(admin, rolePath(actorId), 'PUT', { role: 'USER', version, reason: '마지막 관리자' })).status)
          .toBe(409)
      }
    })
  } finally {
    await db(`UPDATE users SET name = '${originalName.replaceAll("'", "''")}', suspended_at = NULL, suspended_until = NULL,
      suspension_reason = NULL, role = 'USER' WHERE id = ${targetId}`)
  }
})
