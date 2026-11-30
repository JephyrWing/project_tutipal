import { test, expect, login } from './fixtures.js'

test('PT151 moves through settings tabs and into the active panel with the keyboard', async ({ apps }) => {
  const app = await apps.launch()
  await login(app, 2)
  // The isolated Electron entry hides new windows, so activate the main window for keyboard traversal.
  const mainWindow = await app.application.browserWindow(app.page)
  await mainWindow.evaluate((window) => {
    window.show()
    window.focus()
    window.webContents.focus()
  })
  const navigation = app.page.getByRole('navigation', { name: '메인 메뉴' })
  await navigation.getByRole('link', { name: '설정', exact: true }).click()
  const menu = app.page.getByRole('tablist', { name: '설정 메뉴' })
  const tab = (name) => menu.getByRole('tab', { name, exact: true })
  const panel = (name) => app.page.getByRole('tabpanel', { name, exact: true })
  const keyboard = app.page.keyboard

  const logout = navigation.getByRole('button', { name: '로그아웃', exact: true })
  await logout.focus()
  await expect(logout).toBeFocused()
  await logout.press('Tab')
  await expect(tab('화면 분석')).toBeFocused()
  for (const [key, name] of [
    ['ArrowDown', '복습 기록'], ['ArrowDown', '집중도 체크'], ['ArrowDown', '계정'],
    ['ArrowDown', '화면 분석'], ['ArrowUp', '계정'], ['Home', '화면 분석'], ['End', '계정'],
  ]) {
    await keyboard.press(key)
    await expect(tab(name)).toBeFocused()
    await expect(tab(name)).toHaveAttribute('aria-selected', 'true')
    await expect(panel(name)).toBeVisible()
  }

  await keyboard.press('Tab')
  await expect(panel('계정')).toBeFocused()
  await keyboard.press('Tab')
  await expect(panel('계정').getByRole('textbox', { name: '이름', exact: true })).toBeFocused()
  await keyboard.press('Shift+Tab')
  await expect(panel('계정')).toBeFocused()
  await keyboard.press('Shift+Tab')
  await expect(tab('계정')).toBeFocused()
})

test('PT151 exposes one active settings panel and links each panel to its tab', async ({ apps }) => {
  const app = await apps.launch()
  await login(app, 2)
  await app.page.getByRole('link', { name: '설정', exact: true }).click()
  const menu = app.page.getByRole('tablist', { name: '설정 메뉴' })
  await expect(menu).toHaveAttribute('aria-orientation', 'vertical')
  const tabs = menu.getByRole('tab')
  const allPanels = app.page.getByRole('tabpanel', { includeHidden: true })
  await expect(tabs).toHaveCount(4)
  await expect(allPanels).toHaveCount(4)

  for (const name of ['화면 분석', '복습 기록', '집중도 체크', '계정']) {
    const tab = tabs.filter({ hasText: name })
    await tab.click()
    const visiblePanels = app.page.getByRole('tabpanel')
    await expect(visiblePanels).toHaveCount(1)
    const panel = app.page.getByRole('tabpanel', { name, exact: true })
    await expect(panel.getByRole('heading', { name, exact: true })).toBeVisible()
    await expect(panel).toHaveAttribute('id', await tab.getAttribute('aria-controls'))
    await expect(panel).toHaveAttribute('aria-labelledby', await tab.getAttribute('id'))
    await expect(tabs.and(menu.locator('[tabindex="0"]'))).toHaveCount(1)
    await expect(tab).toHaveAttribute('tabindex', '0')
  }
})
