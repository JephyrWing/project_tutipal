import { screenSummaryText } from './screenSummary.js'

const warningCodes = new Set(['insufficient_evidence', 'unsupported_content'])
const invalid = () => new Error('화면 분석 결과를 확인하지 못했어요. 잠시 후 다시 시도해 주세요.')

/** status-bearing responses never fall back to legacy text or detail. No input images are retained. */
export function screenResult(value) {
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
