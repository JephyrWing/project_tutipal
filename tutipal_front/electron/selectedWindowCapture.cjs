const { BrowserWindow, desktopCapturer, protocol, session, webContents } = require('electron')
const { readFileSync } = require('node:fs')
const path = require('node:path')

// Packaged apps keep file:// privileges disabled. Register before app.ready;
// only the isolated capture session serves these two bundled, trusted files.
const CAPTURE_SCHEME = 'tutipal-capture'
const CAPTURE_ORIGIN = `${CAPTURE_SCHEME}://local/`
protocol.registerSchemesAsPrivileged([{ scheme: CAPTURE_SCHEME, privileges: { standard: true, secure: true } }])

// Separate in-memory session: never replace the help-sharing display-media handler.
let captureSession
let active = null
function cancelCapture(kind) {
  if (!kind || active?.kind === kind) active?.cancel()
}

async function captureWindow(sourceId, kind = 'analysis') {
  if (active) throw new Error('화면을 확인하고 있어요. 잠시 후 다시 시도해 주세요.')
  if (typeof sourceId !== 'string' || !sourceId.startsWith('window:')) throw new Error('창을 다시 선택해 주세요.')
  if (!captureSession) {
    captureSession = session.fromPartition('screen-analysis-capture', { cache: false })
    captureSession.protocol.handle(CAPTURE_SCHEME, request => {
      const resource = request.url === `${CAPTURE_ORIGIN}screenCapture.html` ? ['screenCapture.html', 'text/html; charset=utf-8']
        : request.url === `${CAPTURE_ORIGIN}screenCapture.js` ? ['screenCapture.js', 'text/javascript; charset=utf-8'] : null
      if (request.method !== 'GET' || !resource) return new Response(null, { status: 404 })
      return new Response(readFileSync(path.join(__dirname, resource[0])), {
        headers: { 'Content-Type': resource[1], 'X-Content-Type-Options': 'nosniff' },
      })
    })
  }
  const win = new BrowserWindow({ show: false, width: 160, height: 120,
    webPreferences: { session: captureSession, sandbox: true, contextIsolation: true,
      nodeIntegration: false, webSecurity: true, backgroundThrottling: false } })
  let rejectCancel, timer
  const cancelled = new Promise((_, reject) => { rejectCancel = reject })
  const task = { kind, cancel: () => { rejectCancel(new Error('화면 확인이 취소됐어요.')); if (!win.isDestroyed()) win.destroy() } }
  active = task
  const allowed = wc => wc === win.webContents && !win.isDestroyed()
  captureSession.setPermissionCheckHandler((wc, permission) => allowed(wc) && permission === 'display-capture')
  captureSession.setPermissionRequestHandler((wc, permission, callback) => callback(allowed(wc) && permission === 'display-capture'))
  captureSession.setDisplayMediaRequestHandler(async (request, callback) => {
    const respond = value => { try { callback(value) } catch { /* cancelled frame */ } }
    if (!request.frame || !allowed(webContents.fromFrame(request.frame)) || request.frame !== win.webContents.mainFrame) return respond({})
    try {
      // Metadata only. No other window or monitor thumbnail is ever requested.
      const sources = await desktopCapturer.getSources({ types: ['window'], thumbnailSize: { width: 0, height: 0 }, fetchWindowIcons: false })
      const own = new Set(BrowserWindow.getAllWindows().map(w => w.getMediaSourceId().split(':')[1]))
      const chosen = sources.find(s => s.id === sourceId && !own.has(s.id.split(':')[1]))
      respond(active === task && chosen ? { video: chosen } : {})
    } catch { respond({}) }
  }, { useSystemPicker: false })
  win.webContents.setWindowOpenHandler(() => ({ action: 'deny' }))
  win.webContents.on('will-navigate', event => event.preventDefault())
  try {
    timer = setTimeout(task.cancel, 10000)
    return await Promise.race([cancelled, (async () => {
      await win.loadURL(`${CAPTURE_ORIGIN}screenCapture.html`)
      return await win.webContents.executeJavaScript('captureOneFrame()', true)
    })()])
  } finally {
    clearTimeout(timer)
    if (!win.isDestroyed()) win.destroy() // also stops any pending/active media tracks
    if (active === task) active = null
    captureSession.setDisplayMediaRequestHandler(null)
  }
}

module.exports = { captureWindow, cancelCapture }
