const AUXILIARY_PATHS = new Set(['/widget', '/overlay'])
const LOGIN_BUTTON = { name: '개발용 로그인 (내 PC 전용)', exact: true }

/** Probe once; the fixture owns the bounded startup wait and its failure. */
export async function loginReadyMainWindow(application) {
  for (const page of application.windows()) {
    if (page.isClosed()) continue
    try {
      const address = page.url()
      const url = new URL(address)
      if (url.protocol !== 'http:' || AUXILIARY_PATHS.has(url.pathname)) continue
      if (!await page.getByRole('button', LOGIN_BUTTON).isVisible()) continue
      // A target can navigate to its widget route while the DOM probe is in flight.
      if (page.isClosed() || page.url() !== address) continue
      return page
    } catch (error) {
      if (page.isClosed()) continue
      throw error
    }
  }
  return null
}
