/** PT-146 담당 선생님 미지정 경고: deleteAt 까지 남은 시간을 사람이 읽는 글로. */
export function remainingText(deleteAt, now = Date.now()) {
  const end = Date.parse(deleteAt)
  if (Number.isNaN(end)) return ''
  const minutes = Math.floor((end - now) / 60000)
  if (minutes <= 0) return '곧 회차가 취소돼요'
  const days = Math.floor(minutes / 1440)
  const hours = Math.floor((minutes % 1440) / 60)
  const rest = minutes % 60
  if (days > 0) return `${days}일 ${hours}시간 남음`
  if (hours > 0) return `${hours}시간 ${rest}분 남음`
  return `${rest}분 남음`
}

/** /api/orgs/me 의 orgs[].alertCount 를 기관별로 ({ orgId: 수 }). 기관 관리자가 아닌 기관은 0. */
export function alertCountsByOrg(mine) {
  const counts = {}
  for (const org of mine?.orgs ?? []) {
    if (Number.isInteger(org.orgId)) counts[org.orgId] = Number.isFinite(org.alertCount) ? org.alertCount : 0
  }
  return counts
}

/** 메뉴 배지 숫자: 기관별 경고 수의 합. */
export function sumAlertCounts(counts) {
  return Object.values(counts).reduce((sum, count) => sum + count, 0)
}

/** 기관 관리 화면이 보낸 "이 기관 경고는 지금 N개" 보고. 모양이 틀리면 null (그때는 서버에 다시 묻는다). */
export function alertReport(detail) {
  const orgId = detail?.orgId
  const count = detail?.count
  return Number.isInteger(orgId) && Number.isInteger(count) && count >= 0 ? { orgId, count } : null
}

/**
 * /api/orgs/me 응답을 기관별 수에 반영한다. 요청을 보낸 뒤(순번 startedSeq 보다 나중) 기관 화면이 알려 준 수는
 * 응답보다 새것이라 그대로 둔다. 그래서 저장 전에 보낸 요청이 늦게 와도 배지가 옛 숫자로 돌아가지 않는다.
 */
export function mergeAlertCounts(server, reported, startedSeq) {
  const merged = { ...server }
  for (const [orgId, report] of Object.entries(reported)) {
    if (report.seq > startedSeq) merged[orgId] = report.count
  }
  return merged
}
