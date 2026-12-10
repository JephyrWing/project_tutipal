/** Where the main window goes after leaving the screen-consent picker (complete or cancel). */
const SCREEN_RETURN_DEFAULT = '/settings'
const SESSION_PATH = /^\/sessions\/[1-9]\d*\/?$/

/** A live class keeps its own path; every other origin returns to Settings, where the picker link lives. */
function screenReturnPathFor(pathname) {
  return typeof pathname === 'string' && SESSION_PATH.test(pathname) ? pathname : SCREEN_RETURN_DEFAULT
}

module.exports = { SCREEN_RETURN_DEFAULT, screenReturnPathFor }
