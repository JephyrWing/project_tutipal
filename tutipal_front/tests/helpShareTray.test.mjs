import test from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
const { createHelpShareTray } = createRequire(import.meta.url)('../electron/helpShareTray.cjs')
const target = { id: 'window:120:0', name: 'Generated target' }
function setup() {
  const owner = {}, other = {}, stopped = []
  let present = true
  const tray = createHelpShareTray({ isTarget: (o, id) => present && o === owner && id === target.id,
    stopCapture: (o, ticket) => stopped.push({ o, ticket }), onChange() {} })
  return { tray, owner, other, stopped, remove: () => { present = false } }
}
test('only an active verified selection is shown; prepare alone never claims capture', () => {
  const { tray, owner } = setup()
  const ticket = tray.prepare(owner, target)
  assert.deepEqual(tray.state(), { active: false, name: '' })
  assert.equal(tray.update(owner, ticket, true), true)
  assert.deepEqual(tray.state(), { active: true, name: target.name })
})
test('a different owner, invalid boolean and unknown ticket cannot change sharing', () => {
  const { tray, owner, other } = setup()
  const ticket = tray.prepare(owner, target)
  for (const [o, t, value] of [[other, ticket, true], [owner, 'unknown', true], [owner, ticket, 1]]) {
    assert.equal(tray.update(o, t, value), false)
  }
  assert.equal(tray.state().active, false)
})
test('late stop/status from the previous ticket cannot clear the new share', () => {
  const { tray, owner } = setup()
  const old = tray.prepare(owner, target), next = tray.prepare(owner, target)
  assert.notEqual(old, next)
  assert.equal(tray.update(owner, next, true), true)
  assert.equal(tray.update(owner, old, false), false)
  assert.equal(tray.update(owner, old, true), false)
  assert.equal(tray.state().active, true)
})
test('tray stop clears before dispatching exactly one matching stop instruction', () => {
  const { tray, owner, other, stopped } = setup()
  const ticket = tray.prepare(owner, target)
  tray.update(owner, ticket, true)
  assert.equal(tray.stop(other), false)
  assert.equal(tray.stop(), true)
  assert.deepEqual(stopped, [{ o: owner, ticket }])
  assert.equal(tray.state().active, false)
  assert.equal(tray.stop(), false)
  assert.equal(tray.update(owner, ticket, true), false)
})
test('a removed target cannot report active and pending selection can be cancelled', () => {
  const { tray, owner, remove, stopped } = setup()
  const ticket = tray.prepare(owner, target)
  remove()
  assert.equal(tray.update(owner, ticket, true), false)
  tray.stop(owner)
  assert.equal(stopped.length, 1)
  assert.equal(tray.update(owner, ticket, true), false)
})
test('invalid source metadata is rejected and the displayed title is bounded', () => {
  const { tray, owner } = setup()
  for (const value of [null, {}, { id: 'https://elsewhere', name: 'x' }, { id: target.id, name: '' }]) {
    assert.equal(tray.prepare(owner, value), null)
  }
  const ticket = tray.prepare(owner, { ...target, name: '\n' + 'A'.repeat(300) })
  tray.update(owner, ticket, true)
  assert.equal(tray.state().name.length, 120)
  assert.equal(tray.state().name.includes('\n'), false)
})
