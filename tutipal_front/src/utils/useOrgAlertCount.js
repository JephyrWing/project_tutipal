import { useEffect, useState } from 'react'
import { useLocation } from 'react-router-dom'
import { myOrgs } from '../api/orgs'
import { totalAlertCount } from './orgAlerts'

export const ORG_ALERTS_CHANGED_EVENT = 'tutipal-org-alerts-changed'
const INTERVAL_MS = 60_000

/** 메뉴 배지용: 내 기관들의 경고 수 합. 1분마다 · 화면을 옮길 때 · 기관 화면이 바꿨다고 알릴 때 다시 읽는다. */
export function useOrgAlertCount(enabled) {
  const [count, setCount] = useState(0)
  const [tick, setTick] = useState(0)
  const { pathname } = useLocation()
  useEffect(() => {
    if (!enabled) return undefined
    const bump = () => setTick((n) => n + 1)
    const timer = setInterval(bump, INTERVAL_MS)
    window.addEventListener(ORG_ALERTS_CHANGED_EVENT, bump)
    return () => {
      clearInterval(timer)
      window.removeEventListener(ORG_ALERTS_CHANGED_EVENT, bump)
    }
  }, [enabled])
  useEffect(() => {
    if (!enabled) return undefined
    const control = new AbortController()
    myOrgs.me(control.signal).then(
      (mine) => { if (!control.signal.aborted) setCount(totalAlertCount(mine)) },
      () => undefined,
    )
    return () => control.abort()
  }, [enabled, pathname, tick])
  return enabled ? count : 0
}
