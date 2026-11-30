/** PT-134 연결 코드 입력을 서버 형식(XXXX-XXXX-XXXX)으로: 영문 대문자 · 숫자만 12자, 4자마다 줄표 */
export function formatClaimCode(value) {
  const raw = String(value ?? '').toUpperCase().replace(/[^0-9A-Z]/g, '').slice(0, 12)
  return raw.match(/.{1,4}/g)?.join('-') ?? ''
}

export const isCompleteClaimCode = (code) => /^[0-9A-Z]{4}-[0-9A-Z]{4}-[0-9A-Z]{4}$/.test(code)
