import { useEffect, useRef } from 'react'
import './screenAnalysisDialog.css'
import { ANSWER_HIDDEN_DETAIL } from '../utils/screenResult.js'

/** Displays the current result only. Opening this dialog never requests analysis. */
export default function ScreenAnalysisDialog({ open, result, onClose, children }) {
  const dialog = useRef(null)
  useEffect(() => {
    const node = dialog.current
    if (open && !node.open) node.showModal()
    if (!open && node.open) node.close()
  }, [open])

  return (
    <dialog ref={dialog} className="screen-analysis-dialog" aria-labelledby="screen-analysis-title" onClose={onClose}>
      {open && <>
      <header>
        <h2 id="screen-analysis-title">화면 분석 상세</h2>
        <button type="button" className="btn btn-sm" autoFocus onClick={onClose} aria-label="상세 닫기">닫기</button>
      </header>
      <div className="screen-analysis-body">
        {result?.summary && <><h3>현재 화면 요약</h3><p className="screen-analysis-summary">{result.summary}</p></>}
        {result?.status === 'ready' ? <><h3>상세 설명</h3><p className="screen-analysis-summary">{result.detail}</p></>
          : result?.status === 'legacy'
            ? <p className="screen-analysis-notice">현재 분석은 요약만 제공해요. 별도의 상세 설명은 아직 제공되지 않아요.</p>
            : <p className="screen-analysis-notice">{result?.text || '화면 분석 결과를 갱신하고 있어요.'}</p>}
        {result?.reason === 'ANSWER_HIDDEN' && <p className="screen-analysis-notice">{ANSWER_HIDDEN_DETAIL}</p>}
        {result?.reason !== 'ANSWER_HIDDEN' && !!result?.warnings?.length && <p className="screen-analysis-notice">{result.warnings.map(code =>
          code === 'insufficient_evidence' ? '화면에서 확인할 수 있는 근거가 부족해요.' : '일부 내용은 설명하기 어려울 수 있어요.').join(' ')}</p>}
        {children}
      </div>
      </>}
    </dialog>
  )
}
