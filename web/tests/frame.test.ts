// @vitest-environment jsdom
import { describe, expect, it } from 'vitest'
import { createApp, nextTick, watch } from 'vue'
import Frame from '../shared/Frame.vue'
import { language, messages } from '../shared/language'

describe('portal language', () => {
  it('requires matching, nonempty labels for every locale', () => {
    for (const copy of Object.values(messages)) {
      expect(Object.keys(copy).sort()).toEqual(Object.keys(messages.en).sort())
      expect(Object.values(copy).every(text => text.trim())).toBe(true)
    }
  })
  it('switches the visible title and saves preferences per area', async () => {
    const { i18n, apply } = language('buyer', 'zh-CN')
    const stop = watch(i18n.global.locale, apply)
    const page = createApp(Frame, { area: 'buyer' }).use(i18n)
    const root = document.createElement('div')
    page.mount(root)
    expect(root.textContent).toContain('买家中心')
    const select = root.querySelector('select')!
    select.value = 'ja'
    select.dispatchEvent(new Event('change'))
    await nextTick()
    expect(root.textContent).toContain('購入者センター')
    expect(document.documentElement.lang).toBe('ja')
    expect(language('buyer').i18n.global.locale.value).toBe('ja')
    expect(language('merchant').i18n.global.locale.value).toBe('zh-CN')
    stop()
    page.unmount()
  })
})
