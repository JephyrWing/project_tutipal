import { useEffect, useRef, useState } from 'react'
import { requestConversationSummary } from '../api/conversations'

/** Result lives only in this mounted conversation. Saving is a separate, explicit memory action. */
export default function RequestedConversationSummary({ id, disabled, onMemory }) {
  const [text, setText] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const pending = useRef(null)
  useEffect(() => () => { pending.current?.abort(); pending.current = null }, [id])

  async function generate() {
    if (pending.current || disabled) return
    const controller = new AbortController()
    pending.current = controller
    setBusy(true)
    setError('')
    setText('')
    try {
      const result = await requestConversationSummary(id, controller.signal)
      if (pending.current === controller && !controller.signal.aborted) setText(result)
    } catch (e) {
      if (pending.current === controller && !controller.signal.aborted) {
        setError(e?.message || '요약을 만들지 못했어요')
      }
    } finally {
      if (pending.current === controller) { pending.current = null; setBusy(false) }
    }
  }

  return <section aria-label="요청한 대화 요약">
    <h2 className="section-title">직접 요약하기</h2>
    <p className="muted small">저장된 질문·답변 한 쌍부터 요약할 수 있어요. CHAT 사용량 1회를 써요.
      최대 40메시지·합계 12000자·메시지당 8000자이며, 요청한 시점의 대화를 요약해요.</p>
    {busy
      ? <button className="btn btn-sm" onClick={() => {
        pending.current?.abort(); pending.current = null; setBusy(false); setText('')
        setError('요약 요청을 중지했어요. 모델이 이미 처리 중이면 사용량이 차감될 수 있어요.')
      }}>요약 중지</button>
      : <button className="btn btn-sm" disabled={disabled} onClick={() => void generate()}>지금 대화 요약</button>}
    {busy && <p role="status">요약을 만들고 있어요…</p>}
    {error && <p className="error-text" role="alert">{error}</p>}
    {text && <>
      <p className="conversation-summary">{text}</p>
      <p className="muted small">이번 화면에서만 보여요. 기억으로 남기려면 내용을 확인한 뒤 저장해 주세요.</p>
      <button className="btn btn-sm" disabled={disabled} onClick={() => onMemory(text)}>이 요약을 기억으로 저장</button>
    </>}
  </section>
}
