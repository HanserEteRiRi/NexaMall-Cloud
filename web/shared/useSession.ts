import { onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { begin, discard, finish } from './oidc'
import type { Pc } from './types'

type Status = 'idle' | 'loading' | 'active' | 'denied' | 'interrupted' | 'unavailable' | 'limited'
const gateway: string = import.meta.env.VITE_GATEWAY_ORIGIN

export function useSession(pc: Pc, takeResponse: () => URL | undefined) {
  const status = ref<Status>('idle')
  const route = useRoute()
  const router = useRouter()
  const events = new BroadcastChannel('nexamall.' + pc.area)
  let current = 0
  let token: Awaited<ReturnType<typeof finish>> | undefined
  let timeout: number | undefined
  let pending: AbortController | undefined

  function reset(next: Status) {
    ++current
    pending?.abort()
    window.clearTimeout(timeout)
    token = undefined
    status.value = next
  }

  async function check() {
    if (!token || token.expires <= Date.now()) return reset('denied')
    const attempt = ++current
    pending?.abort()
    pending = new AbortController()
    status.value = 'loading'
    try {
      const response = await fetch(gateway + '/api/' + pc.area + '/status', {
        credentials: 'omit', redirect: 'error', mode: 'cors',
        signal: AbortSignal.any([pending.signal, AbortSignal.timeout(8000)]),
        headers: { Authorization: 'Bearer ' + token.access },
      })
      const active = response.status === 200 && (await response.json()).active === true
      if (attempt !== current) return
      if (active) status.value = 'active'
      else if (response.status === 401 || response.status === 403) reset('denied')
      else status.value = response.status === 429 ? 'limited' : 'unavailable'
    } catch {
      if (current === attempt) status.value = 'unavailable'
    }
  }

  async function enter() {
    if (route.name === 'session' && token) return check()
    reset('idle')
    if (route.name === 'signed-out') {
      discard(pc)
      events.postMessage('clear')
      return
    }
    if (!['connect', 'callback', 'session'].includes(String(route.name))) {
      discard(pc)
      return
    }
    status.value = 'loading'
    const attempt = current
    try {
      if (route.name !== 'callback') {
        const destination = await begin(pc)
        if (attempt === current) location.replace(destination)
        return
      }
      const url = takeResponse()
      if (!url) throw new Error('Missing response')
      const issued = await finish(pc, url)
      if (attempt !== current) return
      token = issued
      timeout = window.setTimeout(() => reset('denied'), Math.max(0, issued.expires - Date.now()))
      await router.replace('/session')
    } catch {
      if (attempt === current) {
        discard(pc)
        reset('interrupted')
      }
    }
  }
  const hide = () => reset('idle')
  const show = (event: PageTransitionEvent) => { if (event.persisted) reset('denied') }
  events.onmessage = () => { if (token || status.value === 'loading') reset('denied') }
  window.addEventListener('pagehide', hide)
  window.addEventListener('pageshow', show)
  watch(() => route.fullPath, enter, { immediate: true })
  onUnmounted(() => {
    hide()
    events.close()
    window.removeEventListener('pagehide', hide)
    window.removeEventListener('pageshow', show)
  })
  return { status, check }
}
