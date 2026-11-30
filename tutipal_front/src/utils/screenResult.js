import { screenSummaryText } from './screenSummary.js'

const warningCodes = new Set(['insufficient_evidence', 'unsupported_content'])
const invalid = () => new Error('화면 분석 결과를 확인하지 못했어요. 잠시 후 다시 시도해 주세요.')

/** status-bearing responses never fall back to legacy text or detail. No input images are retained. */
function parseScreenResult(value) {
  if (typeof value === 'string' || (value && typeof value === 'object' && !Array.isArray(value)
      && value.schemaVersion === undefined && value.status === undefined
      && (typeof value.summary === 'string' || typeof value.text === 'string'))) {
    const summary = screenSummaryText(value).trim()
    return { status: 'legacy', summary, detail: null, text: summary, warnings: [] }
  }
  if (!value || value.schemaVersion !== 1 || !Array.isArray(value.warnings) || value.warnings.length > 8
      || value.warnings.some(code => !warningCodes.has(code))) throw invalid()
  if (value.status === 'ready') {
    const { summary, detail } = value
    if (typeof summary !== 'string' || !summary.trim() || summary.length > 400
        || typeof detail !== 'string' || !detail.trim() || detail.length > 6000) throw invalid()
    return { status: 'ready', summary: summary.trim(), detail: detail.trim(), text: summary.trim(), warnings: [...new Set(value.warnings)] }
  }
  if (!['needs_confirmation', 'no_text'].includes(value.status) || value.summary !== null || value.detail !== null) throw invalid()
  return { status: value.status, summary: null, detail: null, warnings: [...new Set(value.warnings)],
    text: value.status === 'no_text' ? '화면에서 읽을 내용을 찾지 못했어요.'
      : '화면 내용을 정확히 확인하기 어려워요. 글자를 크게 하거나 볼 창을 다시 골라 주세요.' }
}

export const ANSWER_HIDDEN_NOTICE = '정답 숨김 설정으로 화면 설명을 표시할 수 없어요.'
export const ANSWER_HIDDEN_DETAIL = '이 수업에서는 정답이나 완성 풀이가 포함될 수 있는 화면 설명을 제한해요.'
const blocked = () => ({ status:'needs_confirmation', summary:null, detail:null,
  reason:'ANSWER_HIDDEN', warnings:['unsupported_content'], text:ANSWER_HIDDEN_NOTICE })

export function screenResult(value) {
  if (value && value.reason != null) {
    if (value.reason !== 'ANSWER_HIDDEN') throw invalid()
    if (value.schemaVersion === undefined && value.status === undefined) {
      if (value.summary !== undefined || value.detail !== undefined || typeof value.text !== 'string') throw invalid()
    } else {
      const parsed = parseScreenResult(value)
      if (parsed.status !== 'needs_confirmation' || parsed.summary !== null || parsed.detail !== null) throw invalid()
    }
    return blocked() // Never render arbitrary server text, even for a known reason.
  }
  return parseScreenResult(value)
}
