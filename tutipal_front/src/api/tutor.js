import { csrfHeader, request, toApiError } from './client.js'
import { boundedScreenSummary } from '../utils/screenSummary.js'

/** @returns {Promise<import('./types.js').TutorCapabilities>} */
export async function tutorCapabilities(signal) {
  const value = await request('/api/tutor/capabilities', { cache: 'no-store', signal })
  if (typeof value?.agent !== 'boolean' || typeof value?.variant !== 'boolean') {
    throw new Error('변형 연습 기능을 확인하지 못했어요')
  }
  return value
}

/**
 * 도우미 챗봇에 묻고 답변을 조각 단위로 받는다 (TutorController 의 SSE).
 * sessionId 를 주면 그 세션 선생님 설정(주제 · 난이도 · 정답 숨김)을 따른다.
 * 이벤트: (세션 자료를 찾았으면) sources {"items"} → delta {"t"} 여러 번 → (Agent 경로면) agent {...} → done,
 * 실패 시 error {"message"}. agent 는 onAgent 로 한 번 넘긴다 (PT-113 helpDraft). 모르는 이벤트는 무시한다.
 */
export async function streamChat(
  topic,
  messages,
  onDelta,
  signal,
  sessionId,
  onSources,
  onAgent,
  options = {},
) {
  signal?.throwIfAborted()
  const headers = await csrfHeader(signal)
  signal?.throwIfAborted()
  const screenSummary = boundedScreenSummary(options.screenSummary)
  const { variantQuizId } = options
  const res = await fetch('/api/tutor/chat', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Accept: 'text/event-stream', ...headers },
    body: JSON.stringify({
      topic, messages, sessionId,
      ...(screenSummary ? { screenSummary } : {}),
      ...(variantQuizId != null ? { variantQuizId } : {}),
    }),
    signal,
  })
  if (!res.ok || !res.body) throw await toApiError(res)

  const reader = res.body.pipeThrough(new TextDecoderStream()).getReader()
  let buffer = ''
  for (;;) {
    const { value, done } = await reader.read()
    signal?.throwIfAborted()
    // done/error 이벤트 없이 끝났다면 중간에 끊긴 것 (서버 재시작 · 프록시 타임아웃 등)
    if (done) throw new Error('연결이 끊겨 답변이 중간에 멈췄어요')
    buffer += value.replace(/\r\n/g, '\n')
    let end
    while ((end = buffer.indexOf('\n\n')) >= 0) {
      const raw = buffer.slice(0, end)
      buffer = buffer.slice(end + 2)
      const event = parseEvent(raw)
      signal?.throwIfAborted()
      if (event.name === 'delta') onDelta((JSON.parse(event.data)).t)
      else if (event.name === 'sources') onSources?.((JSON.parse(event.data)).items)
      else if (event.name === 'agent') onAgent?.(JSON.parse(event.data))
      else if (event.name === 'error') throw new Error((JSON.parse(event.data)).message)
      else if (event.name === 'done') return
    }
  }
}

function parseEvent(raw) {
  let name = 'message'
  const data = []
  for (const line of raw.split('\n')) {
    if (line.startsWith('event:')) name = line.slice(6).trim()
    else if (line.startsWith('data:')) data.push(line.slice(5).replace(/^ /, ''))
  }
  return { name, data: data.join('\n') }
}
