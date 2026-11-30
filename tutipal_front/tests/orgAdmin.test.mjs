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

test('alert remaining time', async () => {
  const { remainingText } = await import('../src/utils/orgAlerts.js')
  const now = Date.parse('2026-11-30T00:00:00Z')
  assert.equal(remainingText('2026-12-02T03:30:00Z', now), '2일 3시간 남음')
  assert.equal(remainingText('2026-11-30T05:20:00Z', now), '5시간 20분 남음')
  assert.equal(remainingText('2026-11-30T00:09:30Z', now), '9분 남음')
  assert.equal(remainingText('2026-11-29T23:00:00Z', now), '곧 회차가 취소돼요')
  assert.equal(remainingText('bad', now), '')
})

test('menu badge counts come per org from /api/orgs/me and add up', async () => {
  const { alertCountsByOrg, sumAlertCounts } = await import('../src/utils/orgAlerts.js')
  const counts = alertCountsByOrg({ orgs: [{ orgId: 1, alertCount: 2 }, { orgId: 2, alertCount: 0 }, { orgId: 3 }, {}] })
  assert.deepEqual(counts, { 1: 2, 2: 0, 3: 0 })
  assert.equal(sumAlertCounts(counts), 2)
  assert.deepEqual(alertCountsByOrg(null), {})
  assert.equal(sumAlertCounts({}), 0)
})

test('an org page report is used only when it carries a valid org id and count', async () => {
  const { alertReport } = await import('../src/utils/orgAlerts.js')
  assert.deepEqual(alertReport({ orgId: 7, count: 0 }), { orgId: 7, count: 0 })
  for (const detail of [null, undefined, {}, { orgId: 7 }, { count: 1 }, { orgId: '7', count: 1 },
    { orgId: 7, count: -1 }, { orgId: 7, count: 1.5 }, { orgId: 7, count: Number.NaN }]) {
    assert.equal(alertReport(detail), null, JSON.stringify(detail))
  }
})

test('a late /api/orgs/me answer never undoes an org page report made after the request was sent', async () => {
  const { mergeAlertCounts } = await import('../src/utils/orgAlerts.js')
  // 요청을 보낸 순번 3. 기관 1 은 그 뒤(순번 4)에 화면이 0 개라고 알렸고, 기관 2 의 보고(순번 2)는 요청보다 오래됐다.
  const reported = { 1: { count: 0, seq: 4 }, 2: { count: 5, seq: 2 } }
  const server = { 1: 1, 2: 1, 3: 2 }
  assert.deepEqual(mergeAlertCounts(server, reported, 3), { 1: 0, 2: 1, 3: 2 })
  // 같은 순번(요청 직전에 받은 보고)은 서버가 이미 반영했다고 본다.
  assert.deepEqual(mergeAlertCounts({ 1: 1 }, { 1: { count: 0, seq: 3 } }, 3), { 1: 1 })
  assert.deepEqual(mergeAlertCounts({ 1: 1 }, {}, 0), { 1: 1 })
})
