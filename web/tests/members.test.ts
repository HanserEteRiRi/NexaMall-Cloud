// @vitest-environment jsdom
import { expect, it, onTestFinished, vi } from 'vitest'
import { createApp, nextTick } from 'vue'
import Members from '../apps/merchant-pc/Members.vue'
import type { Shop, Role } from '../apps/merchant-pc/team'
import type { BusinessApi } from '../shared/business'
import { language } from '../shared/language'

const shop: Shop = { id: 'store', name: 'Test', business: 'merchant', relationship: 'OWNER', actions: ['VIEW'] }
const alice = { id: 'first', subject: 'alice', generation: 2 }
const bob = { id: 'second', subject: 'bob', generation: 1 }
const viewer: Role = { id: 'r', name: 'READER', shop: null, template: true, version: 1,
  enabled: true, actions: ['VIEW'], scope: shop.business }
const pause = { ...viewer, id: 'p', name: 'Pause', template: false, shop: shop.id, scope: shop.id,
  actions: ['VIEW', 'PAUSE'], version: 3 }
const disabled = { ...pause, id: 'off', enabled: false, actions: ['VIEW', 'RESUME'] }

async function mount(api: BusinessApi, relationship: Shop['relationship'] = 'OWNER') {
  const { i18n } = language('merchant', 'zh-CN')
  const root = document.createElement('div')
  const app = createApp(Members, { api, shop: { ...shop, relationship } }).use(i18n)
  document.body.append(root)
  app.mount(root)
  onTestFinished(() => { app.unmount(); root.remove() })
  const dialog = root.querySelector('dialog')
  if (dialog) {
    dialog.showModal = vi.fn()
    dialog.close = vi.fn()
  }
  async function idle() {
    await nextTick()
    await vi.waitFor(() => expect(root.querySelector('[aria-busy="false"]')).toBeTruthy())
  }
  const click = (selector: string) => root.querySelector<HTMLButtonElement>(selector)!.click()
  async function confirm(selector: string) {
    click(selector)
    await nextTick()
    click('[data-member-confirm]')
    click('[data-member-confirm]')
    await idle()
  }
  await idle()
  return { root, idle, click, confirm, locale: i18n.global.locale }
}

it('combines staff sources across pages, without owner calls or controls, and clears them after revocation', async () => {
  const paths: string[] = []
  let revoked = false
  const { root, click, idle, locale } = await mount(async path => {
    paths.push(path)
    if (revoked) return new Response(null, { status: 404 })
    return Response.json(path.endsWith('/0') ? Array.from({ length: 20 }, (_, i) => ({ ...viewer, id: String(i) })) : [pause])
  }, 'STAFF')
  expect(paths).toEqual(['/shops/store/sources/page/0', '/shops/store/sources/page/1'])
  expect(root.querySelectorAll('[data-permission]')).toHaveLength(2)
  expect(root.querySelectorAll('[data-source]')).toHaveLength(21)
  expect(root.querySelector('[data-remove], [data-grant], [data-leave], dialog')).toBeNull()
  for (const [code, text] of [['zh-CN', '暂停营业'], ['ja', '営業を休止'], ['en', 'Pause sales']] as const) {
    locale.value = code
    await nextTick()
    expect(root.querySelector('[data-permission=PAUSE]')?.textContent).toBe(text)
  }
  revoked = true
  click('[data-member-refresh]')
  await idle()
  expect(root.querySelector('[role=alert]')).toBeTruthy()
  expect(root.querySelector('[data-source], [data-permission]')).toBeNull()
})

it('ignores late reads, excludes disabled sources from the union and hides unrelated grants', async () => {
  let finish!: (value: Response) => void
  const slow = new Promise<Response>(resolve => { finish = resolve })
  const { click, root, idle } = await mount(async path => {
    if (path === '/staff/page/0') return Response.json([alice, bob])
    if (path === '/shops/store/staff/first/page/0') return slow
    if (path === '/shops/store/staff/second/page/0') return Response.json([disabled, viewer])
    return Response.json([viewer, pause, disabled, { ...pause, id: 'other', shop: 'other' }])
  })
  click('[data-member=first]')
  click('[data-member=second]')
  await idle()
  finish(Response.json([pause]))
  await new Promise(resolve => setTimeout(resolve, 0))
  expect(root.querySelectorAll('[data-permission]')).toHaveLength(1)
  expect(root.querySelector('[data-permission=VIEW]')).toBeTruthy()
  expect(root.querySelector('[data-remove=off]')).toBeTruthy()
  expect(root.querySelectorAll('[data-grant]')).toHaveLength(1)
  expect(root.querySelector('[data-grant=p]')).toBeTruthy()
})

it('preserves the key after a lost grant reply, rechecks after replay and sends the version and generation', async () => {
  const writes: { path: string, key: string, body: object }[] = []
  const { click, root, idle, confirm } = await mount(async (path, write) => {
    if (write) {
      writes.push({ path, ...write })
      if (writes.length === 1) throw new Error()
      return Response.json({ id: alice.id })
    }
    if (path === '/staff/page/0') return Response.json(writes.length === 4 ? [] : [alice])
    if (path === '/roles/page/0') return Response.json([pause])
    return Response.json(writes.length === 2 ? [viewer, { ...pause, version: 4 }] : [viewer])
  })
  click('[data-member=first]')
  await idle()
  await confirm('[data-grant=p]')
  expect(root.querySelector('[data-member-error="0"]')).toBeTruthy()
  await confirm('[data-grant=p]')
  expect(writes).toHaveLength(2)
  expect(writes[1]).toEqual(writes[0])
  expect(writes[0]).toMatchObject({ path: '/staff/first/grant', body: { shop: 'store', role: 'p', version: 3 } })
  expect(root.querySelector('[data-source=p][data-version="4"]')).toBeTruthy()
  await confirm('[data-remove=p]')
  expect(writes[2]).toMatchObject({ path: '/staff/first/remove', body: { shop: 'store', role: 'p', version: 4 } })
  expect(root.querySelector('[data-source=p]')).toBeNull()
  expect(root.querySelector('[data-source=r]')).toBeTruthy()
  await confirm('[data-leave]')
  expect(writes[3]).toMatchObject({ path: '/staff/first/leave', body: { generation: 2 } })
  expect(root.querySelector('[data-member-receipt=leave]')).toBeTruthy()
  expect(root.querySelector('[data-member], [data-source]')).toBeNull()
})
