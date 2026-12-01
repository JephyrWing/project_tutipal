import { useEffect, useRef, useState } from 'react'
import { useLocation } from 'react-router-dom'
import { myOrgs } from '../api/orgs'
import { alertCountsByOrg, alertReport, mergeAlertCounts, sumAlertCounts } from './orgAlerts'

/** 기관 관리 화면이 경고 목록을 새로 받을 때 보내는 이벤트. detail = { orgId, count } */
export const ORG_ALERTS_CHANGED_EVENT = 'tutipal-org-alerts-changed'
const INTERVAL_MS = 60_000

/**
 * 메뉴 배지용: 내 기관들의 경고 수 합. 1분마다 · 화면을 옮길 때 서버에서 다시 읽고, 기관 화면이 그 기관의 경고 수를
 * 알려 주면 서버에 묻지 않고 그 기관 숫자만 바로 바꾼다 (배너와 배지가 같은 목록을 보게).
 */
export function useOrgAlertCount(enabled) {
  const [counts, setCounts] = useState({})
  const [tick, setTick] = useState(0)
  const seq = useRef(0)
  const reported = useRef({})
  const { pathname } = useLocation()
  useEffect(() => {
    if (!enabled) {
      // 로그아웃하면 비운다: 다른 계정으로 들어왔을 때 첫 응답 전에 이전 계정의 숫자가 보이지 않게.
      setCounts({})
      return undefined
    }
    const bump = () => setTick((n) => n + 1)
    const onChanged = (event) => {
      const report = alertReport(event.detail)
      if (!report) {
        bump()
        return
      }
      seq.current += 1
      reported.current = { ...reported.current, [report.orgId]: { count: report.count, seq: seq.current } }
      setCounts((current) => ({ ...current, [report.orgId]: report.count }))
    }
    const timer = setInterval(bump, INTERVAL_MS)
    window.addEventListener(ORG_ALERTS_CHANGED_EVENT, onChanged)
    return () => {
      clearInterval(timer)
      window.removeEventListener(ORG_ALERTS_CHANGED_EVENT, onChanged)
    }
  }, [enabled])
  useEffect(() => {
    if (!enabled) return undefined
    const control = new AbortController()
    const startedSeq = seq.current
    myOrgs.me(control.signal).then(
      (mine) => {
        if (!control.signal.aborted) setCounts(mergeAlertCounts(alertCountsByOrg(mine), reported.current, startedSeq))
      },
      (error) => {
        // 실패하면 이전 숫자를 그대로 둔다. 원인은 남겨서 배지가 늦게 바뀔 때 추적할 수 있게 한다.
        if (!control.signal.aborted) console.warn('[org-alerts] menu badge refresh failed', error)
      },
    )
    return () => control.abort()
  }, [enabled, pathname, tick])
  return enabled ? sumAlertCounts(counts) : 0
}
