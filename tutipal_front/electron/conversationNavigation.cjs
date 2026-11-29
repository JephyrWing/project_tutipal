// Only identifiers cross IPC. Never accept a renderer-provided URL or route.
function conversationPath(id) {
  const value = typeof id === 'number' && Number.isSafeInteger(id) ? String(id) : id
  if (typeof value !== 'string' || !/^[1-9][0-9]{0,18}$/.test(value)
    || BigInt(value) > 9223372036854775807n) {
    throw new Error('올바른 대화 ID가 필요해요.')
  }
  return `/conversations/${value}`
}

function registerConversationNavigation(ipcMain, { getWindows, getBase, openPath }) {
  ipcMain.handle('open-conversation', async (event, id) => {
    const sender = event.sender
    const frame = event.senderFrame
    const owned = getWindows().some(win => win && !win.isDestroyed() && win.webContents === sender)
    let allowed = false
    try {
      const base = new URL(getBase())
      const source = new URL(frame?.url)
      allowed = owned && !sender.isDestroyed() && frame === sender.mainFrame
        && source.origin === base.origin && !source.username && !source.password
    } catch { /* Missing/destroyed frames and invalid URLs are untrusted. */ }
    if (!allowed) throw new Error('허용되지 않은 요청이에요.')
    const path = conversationPath(id)
    await openPath(path)
    return { opened: true }
  })
}

module.exports = { conversationPath, registerConversationNavigation }
