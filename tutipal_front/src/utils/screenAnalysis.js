import { quotaWaitMs } from './quotaRetry.js'
import { screenResult } from './screenResult.js'

/**
 * One widget's capture/analysis/recording lifetime. No image is retained here.
 * onPaused() is called whenever an automatic summary is skipped because the quota pause is still running.
 */
export function createScreenAnalysis({ capture, describe, observe, onAnswer, onSuggestion, onGone, onError, onInvalidate = () => {}, onResult = () => {}, checkTarget = async () => ({ status: 'ok' }), checkPolicy = null, onPaused = () => {}, now = Date.now }) {
  let revision = 0
  let running = false
  let deleting = false
  let flight = null
  let summary = null
  let policyKey = null
  let retry = true
  let confirmed = false
  let lastSeen = now()
  // Automatic summaries pause until the server quota frees up (429, timed on this clock). Questions are never paused.
  let autoPausedUntil = 0

  function invalidate() {
    revision++
    summary = null
    policyKey = null
    onResult(null)
    flight?.abort()
    flight = null
    retry = true
    lastSeen = now()
    confirmed = false
    onSuggestion(null)
    onInvalidate()
  }

  // A pixel-identical frame is not proof that the class policy is still current.
  async function policyIsCurrent(current) {
    try {
      const key = await checkPolicy()
      if (!current()) return false
      if (policyKey !== null && key !== policyKey) { invalidate(); return false }
      policyKey = key
      return true
    } catch (error) {
      if (current()) { invalidate(); onError(error, false) }
      throw error
    }
  }

  async function targetIsCurrent(current, sourceId) {
    const target = await checkTarget(sourceId)
    if (!current()) return false
    if (['off', 'gone', 'changed'].includes(target.status)) {
      running = false
      invalidate()
      onGone(target.status === 'gone')
      return false
    }
    return true
  }

  return {
    setRunning(value) {
      if (running !== value) { running = value; invalidate() }
    },
    reset() { invalidate() },
    /** Epoch ms until which automatic summaries are paused by the server quota (0 = not paused). */
    autoPausedUntil() { return now() < autoPausedUntil ? autoPausedUntil : 0 },
    deletion(value) { deleting = value; invalidate() },
    async summaryForChat() {
      const ownRevision = revision
      const current = () => running && !deleting && revision === ownRevision
      if (!current()) return undefined
      const snapshot = summary
      if (checkPolicy && !await policyIsCurrent(current)) return undefined
      if (!await targetIsCurrent(current, snapshot?.sourceId)) return undefined
      return current() && summary === snapshot ? snapshot?.text : undefined
    },
    async resultForDisplay() {
      const ownRevision = revision
      const current = () => running && !deleting && revision === ownRevision
      if (!current()) return undefined
      const snapshot = summary
      if (checkPolicy && !await policyIsCurrent(current)) return undefined
      if (!await targetIsCurrent(current, snapshot?.sourceId)) return undefined
      return current() && summary === snapshot ? snapshot?.result : undefined
    },
    async look(question) {
      if (!running || deleting) return
      const ownRevision = revision
      const current = () => running && !deleting && revision === ownRevision
      // A slow model must not prevent the next timer tick from detecting a closed target.
      if (flight) {
        if (!question) {
          try { if (!checkPolicy || await policyIsCurrent(current)) await targetIsCurrent(current) } catch { /* The active request also checks before publishing. */ }
        }
        return
      }
      const controller = new AbortController()
      flight = controller
      const record = async (text) => {
        if (!current()) return
        const elapsed = Math.max(0, now() - Math.max(lastSeen, autoPausedUntil))
        // Unconfirmed long gaps, pauses, and failures must not become learning time.
        const seconds = !confirmed || elapsed >= 180_000 ? 0 : Math.min(120, Math.floor(elapsed / 1000))
        lastSeen = now()
        try {
          const result = await observe(text, seconds, crypto.randomUUID())
          if (!current()) return
          confirmed = result?.recorded === true
          if (current() && result?.suggestion) onSuggestion(result.suggestion)
        } catch { if (current()) confirmed = false /* Recording failure must not break screen analysis. */ }
      }
      try {
        if (checkPolicy && !await policyIsCurrent(current)) return
        const cap = await capture()
        if (!current()) return
        if (cap.status === 'off' || cap.status === 'gone') {
          running = false
          invalidate()
          onGone(cap.status === 'gone')
          return
        }
        // Capture above still runs while paused so a closed window is noticed; only describe is skipped.
        if (cap.changed) { summary = null; onResult(null) }
        if (!question && now() < autoPausedUntil) { onPaused(); return }
        if (!question && !cap.changed && !retry) {
          if (summary?.text) await record(null)
          return
        }
        const answer = await describe(cap.image, question, controller.signal)
        if (!current() || (checkPolicy && !await policyIsCurrent(current)) || !await targetIsCurrent(current, cap.sourceId)) return
        const result = screenResult(answer)
        // Only a successful automatic summary acknowledges the captured screen.
        // A question must not consume the next automatic summary either.
        if (!question) {
          retry = false
          summary = { text: result.summary || undefined, sourceId: cap.sourceId, result }
          onResult(result.text ? result : null)
        }
        onAnswer(result.text, !!question)
        if (!question && result.summary) await record(result.summary)
        else if (!question) { confirmed = false; lastSeen = now() }
      } catch (error) {
        if (!current()) return
        summary = null
        onResult(null)
        retry = true
        confirmed = false
        lastSeen = now() // Failed analysis is not counted as observed learning time.
        const wait = question ? null : quotaWaitMs(error, now())
        if (wait !== null) autoPausedUntil = now() + wait
        onError(error, !!question)
      } finally {
        // An invalidated request must never unlock a newer request.
        if (flight === controller) flight = null
      }
    },
  }
}
