// @vitest-environment jsdom
import { expect, it, onTestFinished, vi } from 'vitest'
import { createApp, nextTick } from 'vue'
import { createMemoryHistory, createRouter } from 'vue-router'
import Orders from '../apps/buyer-pc/Orders.vue'
import { readOrder, readPage } from '../apps/buyer-pc/orders'
import { language } from '../shared/language'
import type { BusinessApi } from '../shared/business'

const id = 'c02842da-b9f1-4f8d-9256-4a4b438eaa34'
const older = 'b02842da-b9f1-4f8d-9256-4a4b438eaa34'
const detail = `{"id":"${id}","currency":"JPY","phase":"PAID","total":19500,"shops":[
  {"shopId":9007199254740993,"total":12000,"fulfillment":"READY"},
  {"shopId":9223372036854775807,"total":7500,"fulfillment":"REFUNDED"}]}`
const row = { id, phase: 'PAID', currency: 'JPY', total: '9007199254740993' }
const first = JSON.stringify({ items: [row], next: id })

async function mount(api: BusinessApi, path = '/orders') {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/orders/:id?', component: Orders }],
  })
  await router.push(path)
  const { i18n } = language('buyer', 'zh-CN')
  const app = createApp(Orders, { api }).use(i18n).use(router)
  const root = document.createElement('div')
  app.mount(root)
  onTestFinished(() => app.unmount())
  const click = (action: string) => root.querySelector<HTMLButtonElement>('[data-action="' + action + '"]')!.click()
  async function wait(state: string) {
    await nextTick()
    await vi.waitFor(() => expect(root.querySelector('[data-orders]')?.getAttribute('data-orders')).toBe(state))
  }
  return { root, click, wait, locale: i18n.global.locale }
}

it('preserves integer tokens for both totals and shop identifiers beyond Number.MAX_SAFE_INTEGER', () => {
  const big = detail.replace('19500', '9007199254748493').replace('12000', '9007199254740993')
  const order = readOrder(big, id)
  expect(order.shops.map(shop => shop.shopId)).toEqual(['9007199254740993', '9223372036854775807'])
  expect(order.shops[0]?.total).toBe(9007199254740993n)
  expect(order.total).toBe(9007199254748493n)
})

it('rejects ambiguous amounts, mismatched orders, duplicate shops and inconsistent totals', () => {
  for (const raw of ['9223372036854775808', '1.95e4', '19500.0', '"19500"', '-1', '19499']) {
    expect(() => readOrder(detail.replace('19500', raw), id)).toThrow()
  }
  expect(() => readOrder(detail, older)).toThrow()
  expect(() => readOrder(detail.replace('9007199254740993', '9223372036854775807'), id)).toThrow()
  expect(() => readPage(first.replace('"9007199254740993"', '9007199254740993'))).toThrow()
  expect(() => readPage(first, id)).toThrow()
})

it('shows the actual shop states and original amounts in all languages without fetching again', async () => {
  const api = vi.fn(async () => new Response(detail))
  const { root, wait, locale } = await mount(api, '/orders/' + id)
  await wait('detail')
  for (const [lang, refunded] of [['zh-CN', '已退款'], ['ja', '返金済み'], ['en', 'Refunded']] as const) {
    locale.value = lang
    await nextTick()
    expect(root.textContent).toContain('JPY')
    expect(root.querySelector('[data-total]')?.textContent).toContain('19,500')
    expect(root.querySelector('[data-shop="9007199254740993"]')?.textContent).toContain('12,000')
    expect(root.querySelector('[data-shop="9223372036854775807"]')?.textContent).toContain('7,500')
    expect(root.querySelector('[data-fulfillment="REFUNDED"]')?.textContent).toBe(refunded)
  }
  expect(api).toHaveBeenCalledExactlyOnceWith('/orders/' + id)
})

it('pages by cursor, retries the requested page and refetches the previous page', async () => {
  const second = JSON.stringify({ items: [{ ...row, id: older }], next: null })
  const api = vi.fn<BusinessApi>()
    .mockResolvedValueOnce(new Response(first))
    .mockResolvedValueOnce(new Response(null, { status: 503 }))
    .mockResolvedValueOnce(new Response(second))
    .mockResolvedValueOnce(new Response(first))
  const { root, click, wait } = await mount(api)
  await wait('list')
  expect(root.textContent).toContain('9,007,199,254,740,993')
  expect(root.querySelector('[data-order]')?.getAttribute('href')).toBe('/orders/' + id)
  click('next')
  await wait('unavailable')
  expect(root.textContent).not.toContain(id)
  click('retry')
  await wait('list')
  expect(root.textContent).toContain(older)
  click('previous')
  await wait('list')
  expect(root.textContent).toContain(id)
  expect(api.mock.calls).toEqual([['/orders'], ['/orders/before/' + id], ['/orders/before/' + id], ['/orders']])
})

it('clears visible orders while refreshing and after a revoked read', async () => {
  let revoke!: () => void
  const pending = new Promise<Response>(resolve => {
    revoke = () => resolve(new Response(null, { status: 401 }))
  })
  const api = vi.fn<BusinessApi>().mockResolvedValueOnce(new Response(first)).mockReturnValueOnce(pending)
  const { root, click, wait } = await mount(api)
  await wait('list')
  click('refresh')
  await wait('loading')
  expect(root.textContent).not.toContain(id)
  revoke()
  await wait('denied')
  expect(root.querySelector('[data-order]')).toBeNull()
})

it('distinguishes rate limits, unavailability and an empty list', async () => {
  const api = vi.fn<BusinessApi>()
    .mockResolvedValueOnce(new Response(null, { status: 429 }))
    .mockRejectedValueOnce(new Error('offline'))
    .mockResolvedValueOnce(new Response('{"items":[],"next":null}'))
  const { root, click, wait } = await mount(api)
  await wait('limited')
  click('retry')
  await wait('unavailable')
  click('retry')
  await wait('empty')
  expect(root.querySelector('[data-action="next"]')).toBeNull()
})
