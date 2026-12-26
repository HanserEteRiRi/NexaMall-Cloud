const uuid = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/
const maxLong = 9223372036854775807n

function requireField(ok: unknown): asserts ok {
  if (!ok) throw new Error('Invalid purchase snapshot')
}

export function isOrderId(id: unknown): id is string {
  return typeof id === 'string' && uuid.test(id)
}

function decimal(value: unknown) {
  requireField(typeof value === 'string' && /^[1-9][0-9]{0,18}$/.test(value))
  const exact = BigInt(value)
  requireField(exact <= maxLong)
  return exact
}

function record(value: unknown): asserts value is Record<string, unknown> {
  requireField(value && typeof value === 'object' && !Array.isArray(value))
}

function status(value: unknown) {
  requireField(typeof value === 'string' && /^[A-Z_]{1,48}$/.test(value))
  return value
}

function summary(value: unknown, detail: boolean) {
  record(value)
  const { id, phase, currency, total } = value
  requireField(isOrderId(id) && typeof currency === 'string' && /^[A-Z]{3}$/.test(currency))
  if (detail) requireField(typeof total === 'bigint')
  return { id, phase: status(phase), currency, total: typeof total === 'bigint' ? total : decimal(total) }
}

export function readPage(text: string, before?: string) {
  const page: unknown = JSON.parse(text)
  record(page)
  const { items, next } = page
  requireField(Array.isArray(items) && items.length <= 5)
  const rows = items.map(item => summary(item, false))
  // Canonical UUID strings sort in the same order as PostgreSQL UUIDs.
  let bound = before
  for (const row of rows) {
    requireField(!bound || row.id < bound)
    bound = row.id
  }
  requireField(next === null || (isOrderId(next) && next === rows.at(-1)?.id))
  return { items: rows, next }
}

export function readOrder(text: string, expectedId: string) {
  // Legacy details encode Java longs as JSON numbers. Always use their original
  // decimal tokens. Reject engines without reviver source rather than rounding.
  const value: unknown = JSON.parse(text, (_key, field: unknown, token?: { source?: string }) =>
    typeof field === 'number' ? decimal(token?.source) : field)
  record(value)
  const order = summary(value, true)
  requireField(order.id === expectedId && Array.isArray(value.shops))
  const shops = value.shops.map((shop: unknown) => {
    record(shop)
    const { shopId, total, fulfillment } = shop
    requireField(typeof shopId === 'bigint' && typeof total === 'bigint')
    return { shopId: shopId.toString(), total, fulfillment: status(fulfillment) }
  })
  requireField(new Set(shops.map(shop => shop.shopId)).size === shops.length)
  requireField(shops.reduce((sum, shop) => sum + shop.total, 0n) === order.total)
  return { ...order, shops }
}
