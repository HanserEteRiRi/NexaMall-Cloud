import { createApp, h, watch } from 'vue'
import { createRouter, createWebHistory, RouterView } from 'vue-router'
import { language } from './language'
import Frame from './Frame.vue'
import Portal from './Portal.vue'
import type { Pc } from './types'

export function mountPc(pc: Pc) {
  if (location.origin !== pc.origin) throw new Error('Incorrect portal origin')
  if (location.pathname === '/callback') history.replaceState(null, '', '/callback')
  const { i18n, apply } = language(pc.area)
  watch(i18n.global.locale, apply)
  const router = createRouter({
    history: createWebHistory(),
    strict: true,
    sensitive: true,
    routes: [
      { path: '/', name: 'home', component: Portal, props: { pc } },
      { path: '/connect', name: 'connect', component: Portal, props: { pc } },
      { path: '/callback', name: 'callback', component: Portal, props: { pc } },
      { path: '/:pathMatch(.*)*', name: 'missing', component: Portal, props: { pc } },
    ],
  })
  createApp({ render: () => h(Frame, { area: pc.area }, () => h(RouterView)) })
    .use(i18n).use(router).mount('#app')
}
