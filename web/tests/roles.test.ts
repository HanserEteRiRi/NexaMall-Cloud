// @vitest-environment jsdom
import { expect, it, onTestFinished, vi } from 'vitest'
import { createApp, nextTick } from 'vue'
import Roles from '../apps/merchant-pc/Roles.vue'
import type { Role, Shop } from '../apps/merchant-pc/team'
import type { BusinessApi } from '../shared/business'
import { language } from '../shared/language'

const shop: Shop = { id: 's', name: 'East', business: 'b', relationship: 'OWNER', actions: ['VIEW'] }
const shared: Role = {
  id: 'r', name: 'Afternoon', version: 1, shop: null, scope: 'b',
  template: false, enabled: true, actions: ['VIEW', 'PAUSE'],
}
const preset = { ...shared, id: 'p', name: 'READER', template: true, actions: ['VIEW'] }

async function mount(api: BusinessApi, target = shop) {
  const { i18n } = language('merchant', 'en')
  const root = document.createElement('div')
  document.body.append(root)
  const app = createApp(Roles, { api, shop: target }).use(i18n)
  app.mount(root)
  onTestFinished(() => { app.unmount(); root.remove() })
  const get = (selector: string) => root.querySelector<HTMLElement>(selector)!
  const idle = async () => {
    await nextTick()
    await vi.waitFor(() => expect(get('[aria-busy=true]')).toBeNull())
  }
  const click = async (selector: string) => {
    get(selector).click()
    await nextTick()
  }
  const fill = async (name: string) => {
    const input = get('#role-name') as HTMLInputElement
    input.value = name
    input.dispatchEvent(new Event('input'))
    await nextTick()
  }
  await idle()
  const dialog = root.querySelector('dialog')
  if (dialog) {
    dialog.showModal = vi.fn()
    dialog.close = vi.fn()
  }
  return { root, dialog, get, idle, click, fill, locale: i18n.global.locale }
}

it('keeps role definitions out of staff sessions', async () => {
  const api = vi.fn(async () => Response.json([shared]))
  const { root } = await mount(api, { ...shop, relationship: 'STAFF' })
  expect(api).not.toHaveBeenCalled()
  expect(root.querySelector('form')).toBeNull()
})

it('pages past other stores, recovers from throttling and translates an immutable preset', async () => {
  let retry = false
  const { root, get, click, idle, locale } = await mount(async path => {
    if (path === '/roles/page/0') return Response.json(Array.from({ length: 20 }, (_, i) =>
      ({ ...shared, id: String(i), shop: 'other', scope: 'other' })))
    if (!retry) {
      retry = true
      return new Response(null, { status: 429 })
    }
    return Response.json([preset])
  })
  expect(get('[data-role-id]')).toBeNull()
  await click('[data-role-next]')
  await idle()
  expect(get('[role=alert]').textContent).toContain('Too many')
  await click('[data-role-refresh]')
  await idle()
  for (const [language, name] of [['en', 'Viewer'], ['zh-CN', '查看员'], ['ja', '閲覧者']] as const) {
    locale.value = language
    await nextTick()
    expect(root.textContent).toContain(name)
    expect(root.textContent).not.toContain('READER')
    expect(get('[data-role-edit]')).toBeNull()
    expect(get('[data-role-disable]')).toBeNull()
  }
})

it('copies the template by ID for the selected store and reads the current version after a lost response', async () => {
  const writes: { key: string, body: object }[] = []
  const local = { ...shared, shop: shop.id, scope: shop.id, actions: ['VIEW'] }
  const { get, click, idle, fill, dialog } = await mount(async (path, write) => {
    if (!write) return Response.json(writes.length ? [preset, { ...local, version: 2, enabled: false }] : [preset])
    if (path !== '/roles') throw new Error()
    writes.push(write)
    if (writes.length === 1) throw new Error()
    return Response.json(local)
  })
  await click('[data-role-copy=READER]')
  expect(get('input[value=INVITE]').matches(':disabled')).toBe(true)
  await fill(' bad')
  await click('[data-role-review]')
  expect(dialog?.showModal).not.toHaveBeenCalled()
  expect(get('form [role=alert]')).toBeTruthy()
  await fill(local.name)
  for (let i = 1; i <= 2; i++) {
    await click('[data-role-review]')
    expect(dialog?.showModal).toHaveBeenCalledTimes(i)
    get('[data-role-confirm]').click()
    get('[data-role-confirm]').click()
    await idle()
    expect(writes).toHaveLength(i)
    if (i === 1) expect(get('[data-role-error="0"]')).toBeTruthy()
  }
  expect(writes[0]?.body).toEqual({ name: local.name, template: 'p', shop: 's' })
  expect(writes[0]).toEqual(writes[1])
  expect(get('[data-role-current=r][data-role-version="2"][data-role-enabled=false]')).toBeTruthy()
})

it('keeps view mandatory and changes the request key when creating a shared role instead of a store role', async () => {
  const writes: { key: string, body: object }[] = []
  const { get, click, fill, idle } = await mount(async (_, write) => {
    if (!write) return Response.json(writes.length === 2 ? [shared] : [])
    writes.push(write)
    if (writes.length === 1) return new Response(null, { status: 503 })
    return Response.json(shared)
  })
  await fill(shared.name)
  expect(get('input[value=VIEW]').matches(':checked:disabled')).toBe(true)
  await click('input[value=PAUSE]')
  await click('[data-role-review]')
  await click('[data-role-confirm]')
  await idle()
  const select = get('#role-scope') as HTMLSelectElement
  select.value = 'shared'
  select.dispatchEvent(new Event('change'))
  await nextTick()
  await click('[data-role-review]')
  expect(get('dialog').textContent).toContain('Shared across stores')
  await click('[data-role-confirm]')
  await idle()
  expect(writes[0]?.body).toEqual({ name: shared.name, actions: shared.actions, shop: shop.id })
  expect(writes[1]?.body).toEqual({ name: shared.name, actions: shared.actions })
  expect(writes[0]?.key).not.toEqual(writes[1]?.key)
  expect(get('[data-role-current=r]')).toBeTruthy()
})

it('reloads on an edit conflict and disables only after confirming the latest shared version', async () => {
  const writes: object[] = []
  const updated = { ...shared, version: 2, actions: ['VIEW', 'INVITE'] }
  const disabled = { ...updated, version: 3, enabled: false }
  const { get, click, idle, dialog } = await mount(async (path, write) => {
    if (!write) return Response.json([writes.length === 0 ? shared : writes.length === 1 ? updated : disabled])
    if (path !== '/roles/r') throw new Error()
    writes.push(write.body)
    if (writes.length === 1) return new Response(null, { status: 409 })
    return Response.json(disabled)
  })
  await click('[data-role-edit]')
  await click('input[value=RESUME]')
  await click('[data-role-review]')
  expect(dialog?.textContent).toContain('across all stores')
  await click('[data-role-confirm]')
  await idle()
  expect(get('[data-role-error="409"]')).toBeTruthy()
  expect(get('[data-role-id=r][data-role-version="2"]')).toBeTruthy()
  expect(get('[data-role-current]')).toBeNull()
  await click('[data-role-disable]')
  expect(dialog?.showModal).toHaveBeenCalledTimes(2)
  expect(dialog?.textContent).toContain('no longer grant')
  await click('[data-role-confirm]')
  await idle()
  expect(writes).toEqual([
    { version: 1, actions: ['VIEW', 'PAUSE', 'RESUME'], enabled: true },
    { version: 2, actions: updated.actions, enabled: false },
  ])
  expect(get('[data-role-current=r][data-role-version="3"][data-role-enabled=false]')).toBeTruthy()
  expect(get('[data-role-disable]')).toBeNull()
})
