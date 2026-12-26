import type { Area } from '../../shared/types'

export const portals = {
  buyer: 'http://127.0.0.1:9101',
  merchant: 'http://127.0.0.1:9102',
  platform: 'http://127.0.0.1:9103',
} as const

export function isArea(value?: string): value is Area {
  return !!value && Object.hasOwn(portals, value)
}
export function isPage(area: Area, page?: string): page is string {
  return !!page && (['login', 'devices', 'forgot', 'reset', 'enroll'].includes(page) ||
    (area === 'platform' ? ['accept', 'invite'] : ['register', 'activate', 'disable']).includes(page))
}
// Only same-origin identity tabs in this account domain receive this signal.
export function sessionChanged(area: Area) {
  const channel = new BroadcastChannel('nexamall.identity.' + area)
  channel.postMessage('changed')
  channel.close()
}

export async function submit(path: string, fields: Record<string, string>) {
  const init: RequestInit = { credentials: 'same-origin', mode: 'same-origin', cache: 'no-store', redirect: 'error' }
  const csrf = await fetch('/csrf', { ...init, signal: AbortSignal.timeout(8000) })
  if (!csrf.ok) throw new Error('Unavailable')
  return fetch(path, {
    ...init, method: 'POST', signal: AbortSignal.timeout(10000),
    headers: { 'X-XSRF-TOKEN': await csrf.text(), 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams(fields).toString(),
  })
}
