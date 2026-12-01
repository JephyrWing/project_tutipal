import assert from 'node:assert/strict'
import test from 'node:test'
import { loginReadyMainWindow } from './loginReadyMainWindow.mjs'

function page(address, ready = false) {
  const state = { address, ready, closed: false, probe: null }
  return {
    state,
    url: () => state.address,
    isClosed: () => state.closed,
    getByRole: () => ({ isVisible: async () => state.probe ? state.probe() : state.ready }),
  }
}
const application = (...pages) => ({ windows: () => pages })

test('selects a stable login-ready main window', async () => {
  const main = page('http://127.0.0.1:12345/login', true)
  assert.equal(await loginReadyMainWindow(application(main)), main)
})

test('widget-first transient root URL cannot finish startup before the main login is ready', async () => {
  const widget = page('http://127.0.0.1:12345/', false)
  const main = page('http://127.0.0.1:12345/login', false)
  const app = application(widget, main)
  assert.equal(await loginReadyMainWindow(app), null)
  widget.state.address = 'http://127.0.0.1:12345/widget'
  main.state.ready = true
  assert.equal(await loginReadyMainWindow(app), main)
})

test('widget, overlay and non-HTTP pages stay excluded even with a login-shaped DOM', async () => {
  const pages = ['/widget?mode=small', '/overlay'].map(path => page('http://127.0.0.1:12345' + path, true))
  pages.push(page('about:blank', true), page('file:///login.html', true))
  assert.equal(await loginReadyMainWindow(application(...pages)), null)
})

test('navigation during the DOM probe cannot capture the target before it becomes a widget', async () => {
  const moving = page('http://127.0.0.1:12345/')
  moving.state.probe = () => { moving.state.address = 'http://127.0.0.1:12345/widget'; return true }
  const main = page('http://127.0.0.1:12345/login', true)
  assert.equal(await loginReadyMainWindow(application(moving, main)), main)
})

test('a page closing during its probe does not prevent another ready main window being found', async () => {
  const closing = page('http://127.0.0.1:12345/')
  closing.state.probe = () => { closing.state.closed = true; throw new Error('Target closed') }
  const main = page('http://127.0.0.1:12345/login', true)
  assert.equal(await loginReadyMainWindow(application(closing, main)), main)
})

test('unexpected locator errors remain failures instead of becoming a successful fallback', async () => {
  const broken = page('http://127.0.0.1:12345/login')
  const failure = new Error('Unexpected probe failure')
  broken.state.probe = () => { throw failure }
  await assert.rejects(loginReadyMainWindow(application(broken, page('http://127.0.0.1:12345/', true))),
    error => error === failure)
})

test('empty or already closed targets do not count as startup success', async () => {
  assert.equal(await loginReadyMainWindow(application()), null)
  const closed = page('http://127.0.0.1:12345/login', true)
  closed.state.closed = true
  assert.equal(await loginReadyMainWindow(application(closed)), null)
})
