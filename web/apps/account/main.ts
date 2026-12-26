import { createApp, h, watch } from 'vue'
import Frame from '../../shared/Frame.vue'
import { isLocale, language } from '../../shared/language'
import Account from './Account.vue'
import { accountText } from './text'
import { portals, isArea, isPage } from './session'

if (location.origin !== 'http://127.0.0.1:9081') throw new Error('Incorrect account origin')
const interrupted = location.pathname === '/oauth2/authorize'
const [, , pathArea, lang, step] = location.pathname.split('/')
const area = interrupted ? new URLSearchParams(location.search).get('client_id')?.replace(/-pc$/, '') : pathArea
const page = interrupted ? 'login' : step
if (!isArea(area) || !isPage(area, page)) throw new Error('Unknown account page')
const { i18n, apply } = language(area, isLocale(lang ?? null) ? lang as 'zh-CN' | 'ja' | 'en' : undefined)
for (const [key, copy] of Object.entries(accountText)) i18n.global.mergeLocaleMessage(key, copy)
function update() {
  apply(i18n.global.locale.value)
  history.replaceState(null, '', '/account/' + area + '/' + i18n.global.locale.value + '/' + page)
}
update()
watch(i18n.global.locale, update)
createApp({ render: () => h(Frame, { area }, () => h(Account, { area, page, interrupted, portal: portals[area] })) })
  .use(i18n).mount('#app')
