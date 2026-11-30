import { test, expect, login, createRoom, joinRoom } from './fixtures.js'

const roomListRequest = url => url.pathname === '/api/sessions'
const ownedEmpty = /^아직 만든 방이 없어요/
const joinedEmpty = /^아직 참여한 방이 없어요/
const loadError = '방 목록을 불러오지 못했어요.'

async function openHome(app) {
  await app.page.goto(new URL('/', app.page.url()).href)
  await expect(app.page.getByRole('heading', { name: '오늘은 무엇을 공부할까요?' })).toBeVisible()
}

test('PT148 recovers real owned and joined rooms after a temporary list failure', async ({ apps }) => {
  const viewer = await apps.launch()
  const other = await apps.launch()
  await login(viewer, 2)
  await login(other, 3)
  const owned = await createRoom(viewer, 'PT148 내가 만든 방')
  const joined = await createRoom(other, 'PT148 내가 참여한 방')
  await openHome(viewer)
  await joinRoom(viewer, joined.code)
  await expect(viewer.page).toHaveURL(new RegExp(`/sessions/${joined.id}$`))

  let requests = 0
  await viewer.page.route(roomListRequest, route => {
    if (route.request().method() !== 'GET') return route.continue()
    requests++
    return requests === 1
      ? route.fulfill({ status: 503, json: { message: 'PT148 임시 조회 실패' } })
      : route.continue()
  })
  await openHome(viewer)
  const alert = viewer.page.getByRole('alert').filter({ hasText: loadError })
  await expect(alert).toBeVisible()
  await expect(viewer.page.getByText(ownedEmpty)).toHaveCount(0)
  await expect(viewer.page.getByText(joinedEmpty)).toHaveCount(0)

  await viewer.page.getByRole('button', { name: '다시 시도', exact: true }).click()
  const ownedList = viewer.page.locator('.room-list').filter({ has: viewer.page.getByRole('heading', { name: /^내가 방장인 방/ }) })
  const joinedList = viewer.page.locator('.room-list').filter({ has: viewer.page.getByRole('heading', { name: /^참여한 방/ }) })
  await expect(ownedList.getByRole('link', { name: /PT148 내가 만든 방/ })).toHaveAttribute('href', `/sessions/${owned.id}`)
  await expect(joinedList.getByRole('link', { name: /PT148 내가 참여한 방/ })).toHaveAttribute('href', `/sessions/${joined.id}`)
  await expect(alert).toHaveCount(0)
  await expect(viewer.page.getByRole('button', { name: '다시 시도', exact: true })).toHaveCount(0)
  expect(requests).toBe(2)
})

test('PT148 shows empty messages only after a successful empty room list response', async ({ apps }) => {
  const app = await apps.launch()
  await login(app, 2)
  let release
  const responseGate = new Promise(resolve => { release = resolve })
  await app.page.route(roomListRequest, async route => {
    if (route.request().method() !== 'GET') return route.continue()
    await responseGate
    await route.fulfill({ json: [] })
  })
  try {
    await openHome(app)
    await expect(app.page.locator('.room-lists').getByText('불러오는 중…', { exact: true })).toHaveCount(2)
    await expect(app.page.getByText(ownedEmpty)).toHaveCount(0)
    await expect(app.page.getByText(joinedEmpty)).toHaveCount(0)
  } finally {
    release()
  }
  await expect(app.page.getByText(ownedEmpty)).toBeVisible()
  await expect(app.page.getByText(joinedEmpty)).toBeVisible()
  await expect(app.page.getByRole('alert').filter({ hasText: loadError })).toHaveCount(0)
  await expect(app.page.getByRole('button', { name: '다시 시도', exact: true })).toHaveCount(0)
})
