import { createApp, h, watch } from 'vue'
import { createRouter, createWebHistory, RouterView } from 'vue-router'
import { isLocale, language } from './language'
import Frame from './Frame.vue'
import Portal from './Portal.vue'
import type { Workspace } from './business'
import type { Pc } from './types'

declare const takePcCallback: (() => string | undefined) | undefined

export function mountPc(pc: Pc, workspace?: Workspace) {
  if (location.origin !== pc.origin) throw new Error('Incorrect portal origin')
  // Before the router copies the incoming location into its own history entry.
  const returned = typeof takePcCallback === 'function' ? takePcCallback() : location.href
  let callback = returned && location.pathname === '/callback' ? new URL(returned) : undefined
  const freshLogin = location.pathname === '/connect' && location.hash.startsWith('#login.')
  const preferred = location.hash.slice(freshLogin ? '#login.'.length : 1)
  const handoff = ['/connect', '/signed-out'].includes(location.pathname)
  // Only an explicit new account login should clear a sibling's in-memory session.
  if (freshLogin && isLocale(preferred)) {
    const channel = new BroadcastChannel('nexamall.' + pc.area)
    channel.postMessage('clear')
    channel.close()
  }
  if (callback || handoff) history.replaceState(null, '', location.pathname)
  const { i18n, apply } = language(pc.area, handoff && isLocale(preferred) ? preferred : undefined)
  watch(i18n.global.locale, apply)
  const props = {
    pc, workspace,
    takeResponse() {
      const url = callback
      callback = undefined
      return url
    },
  }
  const router = createRouter({
    history: createWebHistory(),
    strict: true,
    sensitive: true,
    routes: [
      ...['home', 'connect', 'callback', 'session', 'signed-out'].map(name => ({
        path: name === 'home' ? '/' : '/' + name, name, component: Portal, props,
      })),
      ...(workspace ? [{ path: workspace.path + (pc.area === 'buyer'
        ? '/:id([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})?' : ''),
        name: 'workspace', component: Portal, props }] : []),
      { path: '/:pathMatch(.*)*', name: 'missing', component: Portal, props },
    ],
  })
  createApp({ render: () => h(Frame, { area: pc.area }, () => h(RouterView)) })
    .use(i18n).use(router).mount('#app')
}
