import { expect, it, vi } from 'vitest'
import { intent, read, statusOf } from '../shared/requests'
import type { BusinessApi } from '../shared/business'

it('reuses only an unchanged, unconfirmed intent and never resends in the background', async () => {
  const api = vi.fn<BusinessApi>().mockRejectedValueOnce(new Error())
    .mockResolvedValueOnce(Response.json({ version: 2 }))
    .mockResolvedValueOnce(Response.json({ version: 3 }))
  const action = intent(api)
  const submit = () => action.send('/roles', { name: 'A' })
  await expect(submit()).rejects.toThrow()
  expect(api).toHaveBeenCalledTimes(1)
  await submit()
  await submit()
  const keys = api.mock.calls.map(call => call[1]?.key)
  expect(keys[1]).toBe(keys[0])
  expect(keys[2]).not.toBe(keys[1])
})
it('scopes uncertain writes to the action, payload, and resource', async () => {
  const api = vi.fn<BusinessApi>().mockRejectedValue(new Error())
  const action = intent(api)
  for (const [path, name] of [['/a','A'], ['/a','B'], ['/b','B']] as const) {
    await expect(action.send(path, { name })).rejects.toThrow()
  }
  action.clear()
  await expect(action.send('/b', { name: 'B' })).rejects.toThrow()
  expect(new Set(api.mock.calls.map(call => call[1]?.key)).size).toBe(4)
})
it('blocks overlapping submission and preserves read errors', async () => {
  const api = vi.fn<BusinessApi>().mockResolvedValueOnce(Response.json({}))
    .mockResolvedValueOnce(new Response(null, { status: 403 }))
  const action = intent(api)
  const first = action.send('/shops', {})
  expect(await action.send('/shops', {}).catch(statusOf)).toBe(409)
  await first
  expect(await read(api, '/shops').catch(statusOf)).toBe(403)
  expect(api).toHaveBeenCalledTimes(2)
})
