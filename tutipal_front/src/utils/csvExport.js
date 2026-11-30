/**
 * 연결 코드 목록을 CSV 로 내려받을 때 쓴다. 엑셀 · 구글 시트가 수식으로 읽지 않게(CSV 수식 주입)
 * = + - @ 탭 · 줄바꿈으로 시작하는 칸은 앞에 작은따옴표를 붙이고, 모든 칸을 큰따옴표로 감싼다.
 */
const FORMULA_START = /^[=+\-@\t\r\n]/

export function csvCell(value) {
  let text = value === null || value === undefined ? '' : String(value)
  if (FORMULA_START.test(text)) text = `'${text}`
  return `"${text.replace(/"/g, '""')}"`
}

/** rows: 배열의 배열 (첫 줄 = 머리글). 엑셀이 한글을 바로 읽도록 BOM 을 붙이고 CRLF 로 줄을 나눈다. */
export function toCsv(rows) {
  return '﻿' + rows.map((row) => row.map(csvCell).join(',')).join('\r\n') + '\r\n'
}

export function downloadCsv(filename, rows) {
  downloadBlob(filename, new Blob([toCsv(rows)], { type: 'text/csv;charset=utf-8' }))
}

/** 서버가 만든 CSV 글(이미 수식 주입 방지 처리됨) 이나 Blob 을 파일로 내려받는다. */
export function downloadBlob(filename, content) {
  const blob = content instanceof Blob ? content : new Blob([content], { type: 'text/csv;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = filename
  document.body.appendChild(link)
  link.click()
  link.remove()
  setTimeout(() => URL.revokeObjectURL(url), 0)
}
