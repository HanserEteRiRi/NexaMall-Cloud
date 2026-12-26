// @vitest-environment jsdom
import { afterEach, expect, it, vi } from 'vitest'
import { createApp, nextTick } from 'vue'
import Account from '../apps/account/Account.vue'
import { language } from '../shared/language'
import { accountText } from '../apps/account/text'
import { submit } from '../apps/account/session'

vi.mock('../apps/account/session', async importOriginal => ({
  ...await importOriginal<typeof import('../apps/account/session')>(),
  submit: vi.fn(),
}))
afterEach(() => vi.resetAllMocks())

it.each([[429, 'limited'], [503, 'offline']] as const)('localizes %s without replaying a password', async (code, key) => {
  const { i18n } = language('buyer', 'en')
  for (const [lang, labels] of Object.entries(accountText)) i18n.global.mergeLocaleMessage(lang, labels)
  const root = document.createElement('div')
  const app = createApp(Account, { area: 'buyer', page: 'login', interrupted: false, portal: 'http://127.0.0.1:9101' })
    .use(i18n)
  app.mount(root)
  try {
    vi.mocked(submit).mockResolvedValue(new Response('', { status: code }))
    for (const input of root.querySelectorAll('input')) {
      input.value = input.name === 'email' ? 'test@example.invalid' : 'synthetic'
      input.dispatchEvent(new Event('input'))
    }
    root.querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true }))
    await vi.waitFor(() => expect(root.querySelector('[role=alert]')?.textContent).toBe(accountText.en[key]))
    expect(root.querySelector<HTMLInputElement>('[name=password]')?.value).toBe('')
    i18n.global.locale.value = 'ja'
    await nextTick()
    expect(root.querySelector('[role=alert]')?.textContent).toBe(accountText.ja[key])
    expect(submit).toHaveBeenCalledTimes(1)
  } finally { app.unmount() }
})
