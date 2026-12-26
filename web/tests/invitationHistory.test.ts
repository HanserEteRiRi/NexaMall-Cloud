// @vitest-environment jsdom
import { expect, it, onTestFinished, vi } from 'vitest'
import { createApp, nextTick } from 'vue'
import InvitationHistory from '../apps/merchant-pc/InvitationHistory.vue'
import type { Shop } from '../apps/merchant-pc/team'
import type { BusinessApi } from '../shared/business'
import { language } from '../shared/language'

const shop: Shop = { id: 'a', name: 'Shop', business: 'merchant', relationship: 'STAFF', actions: ['VIEW', 'INVITE'] }
const grant = { shop: 'a', shopName: 'Shop', role: 'r', roleName: 'READER', version: 1, template: true }
const row = {
  id: 'first', business: 'merchant', version: 3, status: 'PENDING', recipient: 'a***',
  expiresAt: '2026-12-31T01:00:00Z', canCancel: true, canResend: true,
  grants: [grant, { ...grant, shop: 'b', roleName: 'North', template: false, version: 2 }],
}

async function mount(api: BusinessApi) {
  const { i18n } = language('merchant', 'zh-CN')
  const root = document.createElement('div')
  const app = createApp(InvitationHistory, { api, shop }).use(i18n)
  document.body.append(root)
  app.mount(root)
  onTestFinished(() => { app.unmount(); root.remove() })
  const dialog = root.querySelector('dialog')!
  dialog.showModal = () => { dialog.open = true }
  dialog.close = () => { dialog.open = false }
  async function idle() {
    await nextTick()
    await vi.waitFor(() => expect(root.querySelector('[aria-busy="false"]')).toBeTruthy())
  }
  const click = (selector: string) => root.querySelector<HTMLButtonElement>(selector)!.click()
  async function confirm(action: string, version = 3) {
    click('[data-invite-' + action + '=first]')
    await nextTick()
    expect(dialog.open).toBe(true)
    expect(dialog.textContent).toContain('North')
    expect(dialog.textContent).toContain('V' + version)
    click('[data-history-confirm]')
    click('[data-history-confirm]')
    await idle()
  }
  await idle()
  return { root, click, idle, confirm, locale: i18n.global.locale }
}

it('localizes the server status, preserves custom roles, respects action flags and pages by store', async () => {
  const paths: string[] = []
  const { root, idle, click, locale } = await mount(async path => {
    paths.push(path)
    return Response.json(path.endsWith('/0') ? Array.from({ length: 20 }, (_, index) => ({
      ...row, id: 'i' + index, status: index ? 'ACCEPTED' : 'EXPIRED', canCancel: false,
    })) : [])
  })
  expect(root.querySelectorAll('[data-invite-resend]')).toHaveLength(1)
  expect(root.querySelector('[data-invite-cancel]')).toBeNull()
  for (const [code, status, role] of [['zh-CN', '已过期', '查看员'], ['ja', '期限切れ', '閲覧者'], ['en', 'Expired', 'Viewer']] as const) {
    locale.value = code
    await nextTick()
    const text = root.querySelector('[data-history-row=i0]')?.textContent
    expect(text).toContain(status)
    expect(text).toContain(role)
    expect(text).toContain('North')
  }
  click('[data-history-next]')
  await idle()
  expect(root.querySelector('[data-history-empty]')).toBeTruthy()
  expect(root.querySelector('[data-history-row]')).toBeNull()
  click('[data-history-prev]')
  await idle()
  expect(paths).toEqual([0, 1, 0].map(n => '/shops/a/invitations/page/' + n))
})

it('retries an uncertain intent with one key, checks the receipt and reloads beyond the replayed version', async () => {
  const writes: { path: string, key: string, body: object }[] = []
  const { root, click, confirm } = await mount(async (path, write) => {
    if (write) {
      writes.push({ path, ...write })
      if (writes.length === 1) throw new Error()
      if (writes.length === 2) return Response.json({ id: 'first', version: 4, status: 'PENDING' })
      return Response.json({ id: 'first', version: 6, status: 'REVOKED' })
    }
    return Response.json([{ ...row, version: [3, 3, 5, 6][writes.length],
      status: writes.length === 3 ? 'REVOKED' : 'PENDING' }])
  })
  click('[data-invite-resend=first]')
  await nextTick()
  click('[data-history-back]')
  await nextTick()
  expect(writes).toHaveLength(0)
  await confirm('resend')
  expect(root.querySelector('[data-history-error="0"]')).toBeTruthy()
  await confirm('resend')
  expect(writes).toHaveLength(2)
  expect(writes[0]).toMatchObject({ path: '/invitations/first/resend', body: { version: 3 } })
  expect(writes[1]).toEqual(writes[0])
  expect(root.querySelector('[data-history-receipt=resend]')).toBeTruthy()
  expect(root.querySelector('[data-version="5"]')).toBeTruthy()
  await confirm('cancel', 5)
  expect(writes[2]).toMatchObject({ path: '/invitations/first/cancel', body: { version: 5 } })
  expect(writes[2]?.key).not.toEqual(writes[0]?.key)
  expect(root.querySelector('[data-history-receipt=cancel]')).toBeTruthy()
  expect(root.querySelector('[data-status=REVOKED]')).toBeTruthy()
  expect(root.querySelector('[data-invite-cancel], [data-invite-resend]')).toBeNull()
})

it('shows a conflict with the latest state and removes stale rows when access is lost', async () => {
  let reads = 0
  const { root, confirm, click, idle } = await mount(async (_, write) => {
    if (write) return new Response(null, { status: 409 })
    if (++reads > 2) return new Response(null, { status: 403 })
    return Response.json([reads === 1 ? row : { ...row, version: 4, status: 'ACCEPTED' }])
  })
  await confirm('cancel')
  expect(root.querySelector('[data-history-error="409"]')).toBeTruthy()
  expect(root.querySelector('[data-status=ACCEPTED]')).toBeTruthy()
  expect(root.querySelector('[data-history-receipt]')).toBeNull()
  click('[data-history-refresh]')
  await idle()
  expect(root.querySelector('[data-history-error="403"]')).toBeTruthy()
  expect(root.querySelector('[data-history-row]')).toBeNull()
})

it('fails closed on mismatched business, store or unmasked recipient', async () => {
  const invalid = [{ business: 'other' }, { grants: [{ ...grant, shop: 'other' }] }, { recipient: 'sample@example.test' }]
  const { root, click, idle } = await mount(async () => Response.json([{ ...row, ...invalid.shift() }]))
  for (let i = 0; i < 3; i++) {
    if (i) { click('[data-history-refresh]'); await idle() }
    expect(root.querySelector('[role=alert]')).toBeTruthy()
    expect(root.querySelector('[data-history-row]')).toBeNull()
    expect(root.textContent).not.toContain('example.test')
  }
})
