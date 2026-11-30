import { test } from 'node:test'
import assert from 'node:assert/strict'
import { widgetStorageContext } from '../src/utils/widgetStorageContext.js'

const base = { navigation: { mode: 'personal', topic: '수학' }, me: { id: 1, role: 'USER' }, settings: { enabled: true, sourceId: 'window:A' } }
test('explicit personal context uses real account and selected window', () => {
  assert.deepEqual(widgetStorageContext(base), { userId: 1, windowId: 'window:A', analysisActive: true, mode: 'personal', role: 'USER', topic: '수학' })
})
for (const role of ['STUDENT', 'TEACHER']) {
  test(`session role ${role} comes from the server session detail`, () => {
    const value = widgetStorageContext({ ...base, navigation: { mode: 'session', sessionId: 7 }, session: { id: 7, topic: '영어', myRole: role } })
    assert.equal(value.mode, role === 'TEACHER' ? 'teacher' : 'student')
    assert.equal(value.topic, '영어'); assert.equal(value.sessionId, 7)
  })
}
for (const mode of ['record', 'unavailable', undefined]) {
  test(`${mode} never falls back to personal storage`, () => {
    assert.throws(() => widgetStorageContext({ ...base, navigation: { mode } }))
  })
}
for (const change of [{ me: null }, { settings: { enabled: false, sourceId: 'window:A' } }, { settings: { enabled: true } },
  { navigation: { mode: 'personal', topic: '수학', sessionId: 7 } },
  { navigation: { mode: 'session', sessionId: 7 }, session: { id: 8, myRole: 'STUDENT' } },
  { navigation: { mode: 'session', sessionId: 7 }, session: { id: 7, myRole: 'STUDENT', ended: true } },
  { navigation: { mode: 'session', sessionId: 7 }, session: { id: 7, myRole: null } }]) {
  test(`invalid identity/selection/membership ${JSON.stringify(change)} fails closed`, () => {
    assert.throws(() => widgetStorageContext({ ...base, ...change }))
  })
}
