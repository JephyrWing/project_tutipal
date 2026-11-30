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

/** /api/orgs/me 의 orgs[].alertCount 합 (기관 관리자일 때만 0 보다 크다). */
export function totalAlertCount(mine) {
  return (mine?.orgs ?? []).reduce((sum, org) => sum + (Number.isFinite(org.alertCount) ? org.alertCount : 0), 0)
}
