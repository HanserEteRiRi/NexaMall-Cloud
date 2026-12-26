// @vitest-environment jsdom
import { expect, it, onTestFinished, vi } from 'vitest'
import { createApp, nextTick } from 'vue'
import Stores from '../apps/merchant-pc/Stores.vue'
import type { BusinessApi } from '../shared/business'
import { language } from '../shared/language'

const owner = { id: 'a', name: 'Sample', business: 'm1', relationship: 'OWNER', actions: ['VIEW', 'PAUSE'] }
const staff = { ...owner, id: 'b', business: 'm2', relationship: 'STAFF', actions: ['VIEW'] }
const grant = () => Response.json(['DIGITAL'])
const history = () => Response.json([{ status: 'APPROVED', purpose: 'ONBOARD', legalName: 'Sample Ltd' }])
const denied = () => new Response(null, { status: 403 })

async function mount(api: BusinessApi) {
  const { i18n } = language('merchant', 'zh-CN')
  const root = document.createElement('div')
  const app = createApp(Stores, { api }).use(i18n)
  document.body.append(root)
  app.mount(root)
  onTestFinished(() => { app.unmount(); root.remove() })
  async function idle() {
    await nextTick()
    await vi.waitFor(() => expect(root.querySelector('[aria-busy="false"]')).toBeTruthy())
  }
  const click = (selector: string) => root.querySelector<HTMLButtonElement>(selector)!.click()
  await idle()
  return { root, click, idle, locale: i18n.global.locale }
}

it('keeps same-name shops separate and ignores late details when switching back to the original store', async () => {
  let resolveSlow!: (result: Response) => void
  const slow = new Promise<Response>(resolve => { resolveSlow = resolve })
  let first = true
  const { root, click, locale } = await mount(async path => {
    if (path === '/entitlements') return grant()
    if (path === '/applications/page/0') return history()
    if (path === '/shops/page/0') return Response.json([owner, staff])
    if (path === '/shops/a/state' && first) {
      first = false
      return slow
    }
    if (path.endsWith('/state')) return Response.json({ version: 2, intent: 'PAUSED', restriction: 'NONE', reason: 'PAUSED' })
    return Response.json({ ...(path === '/shops/a' ? owner : staff), categories: ['DIGITAL'] })
  })
  const a = '[data-store="a"][data-business="m1"]'
  const b = '[data-store="b"][data-business="m2"]'
  expect(root.querySelector(a)?.textContent).toContain('负责人')
  expect(root.querySelector(b)?.textContent).toContain('员工')
  expect(root.querySelector(b)?.textContent).not.toContain('暂停营业')
  for (const selector of [a, b, a]) click(selector + ' [data-store-detail]')
  await vi.waitFor(() => expect(root.querySelector(a + ' [data-store-state="PAUSED"]')).toBeTruthy())
  resolveSlow(Response.json({ version: 1, intent: 'OPEN', restriction: 'NONE', reason: 'OPEN' }))
  await new Promise(resolve => setTimeout(resolve, 0))
  for (const [code, text] of [['zh-CN', '已暂停'], ['en', 'Paused'], ['ja', '休止中']] as const) {
    locale.value = code
    await nextTick()
    expect(root.querySelector(a)?.textContent).toContain(text)
    expect(root.querySelector(b)?.textContent).not.toContain(text)
  }
})

it('allows staff to page and retry reads without exposing an opening form', async () => {
  let retry = false
  const { root, click, idle } = await mount(async path => {
    if (path === '/entitlements') return denied()
    if (path === '/shops/page/0') return Response.json(Array.from({ length: 20 }, (_, i) => ({ ...staff, id: String(i) })))
    if (path === '/shops/page/1' && !retry) {
      retry = true
      return new Response(null, { status: 429 })
    }
    return Response.json([staff])
  })
  expect(root.querySelector('form')).toBeNull()
  click('.pager button:last-child')
  await idle()
  expect(root.querySelector('[role=alert]')?.textContent).toContain('频繁')
  click('section .bar button')
  await idle()
  expect(root.querySelector('[data-store="b"]')).toBeTruthy()
  click('.pager button:first-child')
  await idle()
  expect(root.querySelectorAll('[data-store]')).toHaveLength(20)
})

it('validates the name and grants, retries an uncertain opening once with the same key and reloads the list', async () => {
  const writes: string[] = []
  const { root, click, idle } = await mount(async (path, write) => {
    if (path === '/entitlements') return grant()
    if (path === '/applications/page/0') return history()
    if (write) {
      expect(path).toBe('/shops')
      expect(write.body).toEqual({ name: owner.name, categories: ['DIGITAL'] })
      writes.push(write.key)
      if (writes.length === 1) throw new Error()
      return Response.json(owner)
    }
    return Response.json(writes.length ? [owner] : [])
  })
  const dialog = root.querySelector('dialog')!
  dialog.showModal = vi.fn()
  dialog.close = vi.fn()
  const review = () => root.querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true }))
  review()
  await nextTick()
  expect(root.querySelectorAll('form [role=alert]')).toHaveLength(2)
  expect(dialog.showModal).not.toHaveBeenCalled()
  const input = root.querySelector<HTMLInputElement>('#store-name')!
  input.value = owner.name
  input.dispatchEvent(new Event('input'))
  expect(root.querySelectorAll('input[type=checkbox]')).toHaveLength(1)
  click('input[value=DIGITAL]')
  await nextTick()
  for (let attempt = 0; attempt < 2; attempt++) {
    review()
    expect(dialog.showModal).toHaveBeenCalledTimes(attempt + 1)
    click('[data-open-confirm]')
    click('[data-open-confirm]')
    await idle()
  }
  expect(writes).toHaveLength(2)
  expect(writes[0]).toBe(writes[1])
  expect(root.querySelector('[data-store="a"]')).toBeTruthy()
  expect(input.value).toBe('')
})
