import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import path from 'node:path'
import vm from 'node:vm'

async function fixture() {
  let scheme, handler, loaded, destroyed = false, captures = 0
  const captureSession = {
    protocol: { handle(name, callback) { assert.equal(name, 'tutipal-capture'); handler = callback } },
    setPermissionCheckHandler() {}, setPermissionRequestHandler() {}, setDisplayMediaRequestHandler() {},
  }
  class Window {
    static getAllWindows() { return [] }
    constructor(options) {
      assert.equal(options.show, false)
      assert.equal(options.webPreferences.session, captureSession)
      assert.equal(options.webPreferences.sandbox, true)
      assert.equal(options.webPreferences.contextIsolation, true)
      assert.equal(options.webPreferences.webSecurity, true)
      assert.equal(options.webPreferences.nodeIntegration, false)
      this.webContents = { setWindowOpenHandler() {}, on() {},
        async executeJavaScript() { captures++; return 'synthetic-frame' } }
    }
    isDestroyed() { return destroyed }
    destroy() { destroyed = true }
    async loadURL(url) { loaded = url; assert.equal((await handler({ url, method: 'GET' })).status, 200) }
  }
  const directory = fileURLToPath(new URL('../electron/', import.meta.url))
  const context = { module: { exports: {} }, __dirname: directory, Response, setTimeout, clearTimeout,
    require(name) {
      if (name === 'electron') return { BrowserWindow: Window,
        desktopCapturer: { getSources: async () => [] }, webContents: {},
        protocol: { registerSchemesAsPrivileged(value) { scheme = value } },
        session: { fromPartition(name, options) {
          assert.equal(name, 'screen-analysis-capture'); assert.equal(options.cache, false); return captureSession
        } },
      }
      if (name === 'node:fs') return { readFileSync }
      if (name === 'node:path') return path
      throw new Error(name)
    },
  }
  vm.runInNewContext(readFileSync(new URL('../electron/selectedWindowCapture.cjs', import.meta.url), 'utf8'), context)
  assert.equal(await context.module.exports.captureWindow('window:synthetic'), 'synthetic-frame')
  return { scheme: JSON.parse(JSON.stringify(scheme)), handler, loaded, destroyed, captures }
}

test('capture loads bundled resources through a secure isolated scheme without file privileges', async () => {
  const f = await fixture()
  assert.deepEqual(f.scheme, [{ scheme: 'tutipal-capture', privileges: { standard: true, secure: true } }])
  assert.equal(f.loaded, 'tutipal-capture://local/screenCapture.html')
  assert.equal(f.destroyed, true)
  assert.equal(f.captures, 1)
  const script = await f.handler({ url: 'tutipal-capture://local/screenCapture.js', method: 'GET' })
  assert.equal(script.status, 200)
  assert.match(script.headers.get('Content-Type'), /javascript/)
  assert.match(await script.text(), /async function captureOneFrame/)
})

test('capture resource handler denies other origins, paths, queries and write methods', async () => {
  const { handler } = await fixture()
  for (const url of [
    'tutipal-capture://other/screenCapture.html', 'https://local/screenCapture.html',
    'tutipal-capture://local/selectedWindowCapture.cjs', 'tutipal-capture://local/../package.json',
    'tutipal-capture://local/screenCapture.html?path=package.json',
  ]) assert.equal((await handler({ url, method: 'GET' })).status, 404, url)
  assert.equal((await handler({ url: 'tutipal-capture://local/screenCapture.html', method: 'POST' })).status, 404)
})
