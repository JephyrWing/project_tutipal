import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'

const require = createRequire(import.meta.url)
const { registerConversationNavigation } = require('../electron/conversationNavigation.cjs')
const preload = readFileSync(new URL('../electron/preload.cjs', import.meta.url), 'utf8')

function setup() {
  const handlers = new Map()
  const paths = []
  const main = windowAt('http://127.0.0.1:43210/conversations')
  const widget = windowAt('http://127.0.0.1:43210/widget')
  let windows = [main, widget]
  let base = 'http://127.0.0.1:43210/'
  let event = { sender: widget.webContents, senderFrame: widget.webContents.mainFrame }
  let failure = null
  registerConversationNavigation({ handle: (channel, handler) => handlers.set(channel, handler) }, {
    getWindows: () => windows, getBase: () => base,
    openPath: async path => { if (failure) throw failure; paths.push(path) },
  })
  let api
  vm.runInNewContext(preload, { require: name => {
    assert.equal(name, 'electron')
    return {
      contextBridge: { exposeInMainWorld: (name, value) => { assert.equal(name, 'desktop'); api = value } },
      ipcRenderer: { invoke: (channel, ...args) => handlers.get(channel)(event, ...args) },
    }
  } })
  return { api, paths, main, widget,
    setEvent: value => { event = value }, setWindows: value => { windows = value },
    setBase: value => { base = value }, fail: value => { failure = value },
  }
}

function windowAt(url) {
  return { isDestroyed: () => false, webContents: {
    isDestroyed: () => false, mainFrame: { url },
  } }
}

for (const id of ['1', '9007199254740993', '9223372036854775807', 42, Number.MAX_SAFE_INTEGER]) {
  test(`preload → registered Main handler preserves ID ${id}`, async () => {
    const h = setup()
    assert.deepEqual(await h.api.openConversation(id, 'https://evil.test'), { opened: true })
    assert.deepEqual(h.paths, [`/conversations/${id}`])
  })
}

const invalid = [undefined, null, true, {}, [], ['1'], 0, -1, 1.5, NaN, Infinity,
  9007199254740992, '', '0', '-1', '+1', '01', ' 1', '1 ', '1\n', '1.0', '1e3',
  '１２', '9223372036854775808', '12345678901234567890',
  'https://evil.test', 'http://127.0.0.1:43210/conversations/1', '//evil.test',
  'javascript:alert(1)', 'file:///C:/secret', '/conversations/1', '../1', '..\\1',
  '%31', '1?next=https://evil.test', '1#fragment', '1/../../chat', '1\u0000']
for (const [index, id] of invalid.entries()) {
  test(`invalid ID/URL/path ${index + 1} rejects without navigation`, async () => {
    const h = setup()
    await assert.rejects(h.api.openConversation(id), /대화 ID/)
    assert.deepEqual(h.paths, [])
  })
}

test('the current Main top frame is also allowed', async () => {
  const h = setup()
  h.setEvent({ sender: h.main.webContents, senderFrame: h.main.webContents.mainFrame })
  await h.api.openConversation('12')
  assert.deepEqual(h.paths, ['/conversations/12'])
})

for (const [name, mutate] of [
  ['unregistered same-origin window', h => { const other = windowAt(h.widget.webContents.mainFrame.url); h.setEvent({ sender: other.webContents, senderFrame: other.webContents.mainFrame }) }],
  ['same-origin child frame', h => h.setEvent({ sender: h.widget.webContents, senderFrame: { url: h.widget.webContents.mainFrame.url } })],
  ['foreign origin', h => { h.widget.webContents.mainFrame.url = 'https://evil.test/widget' }],
  ['different port', h => { h.widget.webContents.mainFrame.url = 'http://127.0.0.1:43211/widget' }],
  ['credential URL', h => { h.widget.webContents.mainFrame.url = 'http://user:pass@127.0.0.1:43210/widget' }],
  ['file origin', h => { h.widget.webContents.mainFrame.url = 'file:///C:/widget' }],
  ['invalid URL', h => { h.widget.webContents.mainFrame.url = 'invalid' }],
  ['missing frame', h => h.setEvent({ sender: h.widget.webContents })],
  ['missing sender', h => h.setEvent({ senderFrame: h.widget.webContents.mainFrame })],
  ['destroyed window', h => { h.widget.isDestroyed = () => true }],
  ['destroyed contents', h => { h.widget.webContents.isDestroyed = () => true }],
  ['old widget after replacement', h => h.setWindows([h.main, windowAt(h.widget.webContents.mainFrame.url)])],
  ['old origin after base change', h => h.setBase('http://127.0.0.1:43212/')],
]) {
  test(`${name} rejects before navigation`, async () => {
    const h = setup()
    mutate(h)
    await assert.rejects(h.api.openConversation('12'), /허용되지/)
    assert.deepEqual(h.paths, [])
  })
}

test('a failed navigation rejects; a later request can succeed', async () => {
  const h = setup()
  h.fail(new Error('navigation failed'))
  await assert.rejects(h.api.openConversation('12'), /navigation failed/)
  assert.deepEqual(h.paths, [])
  h.fail(null)
  await h.api.openConversation('12')
  assert.deepEqual(h.paths, ['/conversations/12'])
})
