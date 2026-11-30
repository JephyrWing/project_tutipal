// Standalone actual Electron IPC check. Uses hidden, disposable windows and a loopback-only fixture.
const { app, BrowserWindow, ipcMain } = require('electron')
const http = require('node:http')
const path = require('node:path')
const os = require('node:os')
const fs = require('node:fs')
const assert = require('node:assert/strict')
const { registerConversationNavigation } = require('../electron/conversationNavigation.cjs')

const profile = fs.mkdtempSync(path.join(os.tmpdir(), 'tutipal-pt124-ipc-'))
app.setPath('userData', profile)
const windows = []
let server
let count = 0
const started = new Date().toISOString()

async function check(name, action) {
  await action()
  count++
  console.log(`PASS ${name}`)
}

app.whenReady().then(async () => {
  try {
    server = http.createServer((_req, res) => {
      res.setHeader('Content-Type', 'text/html; charset=utf-8')
      res.end('<!doctype html><title>PT124 IPC fixture</title>')
    })
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
    const base = `http://127.0.0.1:${server.address().port}/`
    function createWindow() {
      const win = new BrowserWindow({ show: false, webPreferences: {
        preload: path.join(__dirname, '../electron/preload.cjs'),
        contextIsolation: true, sandbox: true, nodeIntegration: false, webSecurity: true,
      } })
      windows.push(win)
      return win
    }
    const main = createWindow()
    const widget = createWindow()
    const stranger = createWindow()
    let navigations = 0
    registerConversationNavigation(ipcMain, {
      getWindows: () => [main, widget], getBase: () => base,
      openPath: async route => { await main.loadURL(new URL(route, base).href); navigations++ },
    })
    await Promise.all(windows.map(win => win.loadURL(base)))
    const ask = (win, value) => win.webContents.executeJavaScript(
      `window.desktop.openConversation(${JSON.stringify(value)}).then(v => ({ok:true,value:v}), e => ({ok:false,error:e.message}))`)
    await check('real sandboxed preload and widget sender open exact large ID', async () => {
      assert.deepEqual(await ask(widget, '9007199254740993'), { ok: true, value: { opened: true } })
      assert.equal(main.webContents.getURL(), `${base}conversations/9007199254740993`)
    })
    await check('same-origin unregistered BrowserWindow rejected', async () => {
      assert.equal((await ask(stranger, '1')).ok, false)
      assert.equal(navigations, 1)
    })
    for (const value of ['https://example.invalid', '//example.invalid', '/conversations/2', '../2', '0', '9223372036854775808']) {
      await check(`real IPC rejects ${value}`, async () => {
        assert.equal((await ask(widget, value)).ok, false)
        assert.equal(navigations, 1)
      })
    }
    await check('owned window at a foreign origin rejected', async () => {
      // A data document requires no external connection and is a different origin.
      await widget.loadURL('data:text/html,<title>foreign</title>')
      assert.equal((await ask(widget, '2')).ok, false)
      assert.equal(navigations, 1)
    })
    await check('returning to app origin allows the same widget', async () => {
      await widget.loadURL(base)
      assert.equal((await ask(widget, '2')).ok, true)
      assert.equal(main.webContents.getURL(), `${base}conversations/2`)
      assert.equal(navigations, 2)
    })
    console.log(JSON.stringify({ started, ended: new Date().toISOString(), collected: 10, ran: count, passed: count, failed: 0, skipped: 0 }))
  } catch (error) {
    process.exitCode = 1
    console.error(error)
  } finally {
    for (const win of windows) if (!win.isDestroyed()) win.destroy()
    if (server) await new Promise(resolve => server.close(resolve))
    ipcMain.removeHandler('open-conversation')
    // Electron owns files until process exit. The launcher removes this exact temporary profile afterward.
    console.log(`PROFILE ${profile}`)
    app.exit(process.exitCode || 0)
  }
})
