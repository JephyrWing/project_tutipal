import { csrfHeader, request, toApiError } from './client.js'
import { readSse } from './sse.js'
import { boundedScreenSummary } from '../utils/screenSummary.js'

/**
 * PT-106 stored AI conversations (Spring /api/conversations, docs/AI_CONVERSATIONS.md).
 * Ids are strings. HTTP errors are ApiRequestError with the server status and message.
 */

const BASE = '/api/conversations'
const json = { 'Content-Type': 'application/json' }
const path = (id) => `${BASE}/${encodeURIComponent(id)}`

/** Query string from the given values only (null / undefined / '' are left out). */
function withQuery(url, params) {
  const query = new URLSearchParams()
  for (const [key, value] of Object.entries(params)) {
    if (value !== undefined && value !== null && value !== '') query.set(key, String(value))
  }
  const text = query.toString()
  return text ? `${url}?${text}` : url
}

/** No sessionId → personal conversations; sessionId → my conversations in that session. */
export function listConversations({ sessionId, cursor, limit } = {}, signal) {
  return request(withQuery(BASE, { sessionId, cursor, limit }), { signal })
}

export function getConversation(id, signal) {
  return request(path(id), { signal })
}

/** Newest page first (ascending inside the page); pass nextBefore as before for the older page. */
export function listMessages(id, { before, limit } = {}, signal) {
  return request(withQuery(`${path(id)}/messages`, { before, limit }), { signal })
}

/** Personal: { topic }. Session: { sessionId } (the session topic is used). */
export function createConversation({ topic, sessionId } = {}, signal) {
  return request(BASE, { method: 'POST', headers: json, body: JSON.stringify({ topic, sessionId }), signal })
}

export function deleteConversation(id) {
  return request(path(id), { method: 'DELETE' })
}

/** "저장": true = 보관 기간이 지나도 남김, false = 다시 보관 기간을 따름. → { id, saved, savedAt } */
export function setConversationSaved(id, saved) {
  return request(`${path(id)}/saved`, { method: 'PUT', headers: json, body: JSON.stringify({ saved: !!saved }) })
}

export function saveMemory(id, text) {
  return request(`${path(id)}/memories`, { method: 'POST', headers: json, body: JSON.stringify({ text }) })
}

export function deleteMemory(id, memoryId) {
  return request(`${path(id)}/memories/${encodeURIComponent(memoryId)}`, { method: 'DELETE' })
}

/** PT-130: ephemeral complete summary, never a stored chat turn or an automatic summary. */
export async function requestConversationSummary(id, signal) {
  signal?.throwIfAborted()
  const headers = { Accept: 'text/event-stream', ...await csrfHeader(signal) }
  signal?.throwIfAborted()
  const res = await fetch(`${path(id)}/requested-summary`, { method: 'POST', headers, signal })
  if (!res.ok || !res.body) throw await toApiError(res)
  let text = ''
  await readSse(res.body, { onDelta: (part) => {
    signal?.throwIfAborted()
    if (typeof part !== 'string') throw new Error('요약 응답을 읽지 못했어요')
    text += part
  } })
  signal?.throwIfAborted()
  if (!text.trim() || text.length > 1000) throw new Error('요약 응답을 읽지 못했어요')
  return text
}

/**
 * Continues a conversation. Resolves with { text, saved } once the server stored the pair (saved event): normally
 * at done, but also when the stream is cut or stopped after saved (the pair is already stored, resending would
 * duplicate it). Rejects with the SSE error message, the cut-stream message, or an ApiRequestError before the stream.
 *
 * clientMessageId (UUID, see conversationView.clientMessageIdFor): idempotency key. If the pair was saved but the
 * saved event was lost, resending the same text with the same key replays the stored answer (delta → saved → done)
 * instead of storing it again; a different text under a used key is 409. The page always sends one.
 */
export async function sendMessage(id, content, handlers = {}, signal, clientMessageId, options = {}) {
  signal?.throwIfAborted()
  const headers = { ...json, Accept: 'text/event-stream', ...await csrfHeader(signal) }
  signal?.throwIfAborted()
  const screenSummary = boundedScreenSummary(options.screenSummary)
  const res = await fetch(`${path(id)}/messages`, {
    method: 'POST',
    headers,
    body: JSON.stringify({ content, ...(clientMessageId ? { clientMessageId } : {}),
      ...(screenSummary ? { screenSummary } : {}) }),
    signal,
  })
  if (!res.ok || !res.body) throw await toApiError(res)
  let text = ''
  let saved = null
  try {
    await readSse(res.body, {
      onDelta: (t) => {
        signal?.throwIfAborted()
        text += t
        handlers.onDelta?.(t)
      },
      onSources: (items) => { signal?.throwIfAborted(); handlers.onSources?.(items) },
      onAgent: (event) => { signal?.throwIfAborted(); handlers.onAgent?.(event) },
      onSaved: (ids) => {
        signal?.throwIfAborted()
        saved = ids
        handlers.onSaved?.(ids)
      },
    })
  } catch (error) {
    if (!saved) throw error
  }
  // saved.answer: the stored answer differs from the streamed one (a concurrent resend saved first)
  if (typeof saved?.answer === 'string') text = saved.answer
  return { text, saved }
}
