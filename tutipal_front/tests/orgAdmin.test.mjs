import { test } from 'node:test'
import assert from 'node:assert/strict'
import { csvCell, toCsv } from '../src/utils/csvExport.js'
import { formatClaimCode, isCompleteClaimCode } from '../src/utils/claimCode.js'

test('CSV cells that a spreadsheet would run as a formula get a leading quote', () => {
  for (const value of ['=1+1', '+SUM(A1)', '-2', '@cmd', '\tx', '\rx', '\nx']) {
    assert.equal(csvCell(value).slice(0, 2), '"\'', value)
  }
  assert.equal(csvCell('=HYPERLINK("http://x")'), '"\'=HYPERLINK(""http://x"")"')
  assert.equal(csvCell('김학생'), '"김학생"')
  assert.equal(csvCell('ABCD-EFGH-JKMN'), '"ABCD-EFGH-JKMN"')
  assert.equal(csvCell(null), '""')
  assert.equal(csvCell(12), '"12"')
})

test('CSV has a BOM, quotes every cell and ends rows with CRLF', () => {
  const csv = toCsv([['이름', '코드'], ['a,b', 'line\nbreak']])
  assert.equal(csv, '﻿"이름","코드"\r\n"a,b","line\nbreak"\r\n')
})

test('claim code input is normalized to XXXX-XXXX-XXXX', () => {
  assert.equal(formatClaimCode('abcd efgh-jkmn'), 'ABCD-EFGH-JKMN')
  assert.equal(formatClaimCode('ab'), 'AB')
  assert.equal(formatClaimCode('abcd1234wxyz9999'), 'ABCD-1234-WXYZ')
  assert.equal(formatClaimCode(''), '')
  assert.equal(isCompleteClaimCode('ABCD-EFGH-JKMN'), true)
  assert.equal(isCompleteClaimCode('ABCD-EFGH-JKM'), false)
})

test('alert remaining time and total count', async () => {
  const { remainingText, totalAlertCount } = await import('../src/utils/orgAlerts.js')
  const now = Date.parse('2026-11-30T00:00:00Z')
  assert.equal(remainingText('2026-12-02T03:30:00Z', now), '2일 3시간 남음')
  assert.equal(remainingText('2026-11-30T05:20:00Z', now), '5시간 20분 남음')
  assert.equal(remainingText('2026-11-30T00:09:30Z', now), '9분 남음')
  assert.equal(remainingText('2026-11-29T23:00:00Z', now), '곧 회차가 취소돼요')
  assert.equal(remainingText('bad', now), '')
  assert.equal(totalAlertCount({ orgs: [{ alertCount: 2 }, { alertCount: 0 }, {}] }), 2)
  assert.equal(totalAlertCount(null), 0)
})
