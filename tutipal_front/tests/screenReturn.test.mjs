import test from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'

const require = createRequire(import.meta.url)
const { SCREEN_RETURN_DEFAULT, screenReturnPathFor } = require('../electron/screenReturn.cjs')

test('picker opened outside a class returns to settings', () => {
  assert.equal(SCREEN_RETURN_DEFAULT, '/settings')
  for (const pathname of ['/', '/chat', '/review', '/settings', '/sessions/new', '/sessions/join', '/sessions/0', '/sessions/7/extra', '', undefined, null]) {
    assert.equal(screenReturnPathFor(pathname), '/settings', String(pathname))
  }
})

test('picker opened from a live class returns to that class', () => {
  assert.equal(screenReturnPathFor('/sessions/7'), '/sessions/7')
  assert.equal(screenReturnPathFor('/sessions/12/'), '/sessions/12/')
})
