import { expect, it } from 'vitest'
import { applicationWriter, dossier, problems, type Draft } from '../apps/merchant-pc/apply'
import type { BusinessApi } from '../shared/business'

const draft: Draft = { legalName: '合成事業者', contact: 'Demo', categories: ['FOOD'], proof: 'DOC-01' }
const active = () => true

it('checks merchant fields, categories and the ASCII proof before either write', () => {
  const invalid = (change: Partial<Draft>) => problems({ ...draft, ...change }, ['FOOD'], false)
  expect(Object.values(invalid({ legalName: '名'.repeat(100), proof: 'A'.repeat(4086) }))).not.toContain(true)
  for (const proof of ['', ' ', 'A'.repeat(4087), '資料', 'doc.pdf', 'one\ntwo']) expect(invalid({ proof }).proof).toBe(true)
  for (const categories of [[], ['FOOD', 'FOOD'], ['DIGITAL']]) expect(invalid({ categories }).categories).toBe(true)
  for (const contact of [' name', 'name ', 'hel\tlo', 'x'.repeat(101)]) expect(invalid({ contact }).contact).toBe(true)
  expect(invalid({ legalName: '😀'.repeat(51) }).legalName).toBe(true)
})

function writerWithFailures(...failures: number[]) {
  const calls: { path: string, body: object, key: string }[] = []
  const api: BusinessApi = async (path, write) => {
    if (!write) throw new Error('write expected')
    calls.push({ path, ...write })
    if (failures.includes(calls.length)) throw new Error('lost response')
    return Response.json({ id: 'proof-1' })
  }
  return { writer: applicationWriter(api), calls }
}

it('reuses each lost receipt independently and avoids a second successful upload', async () => {
  const { writer, calls } = writerWithFailures(1, 3)
  const submit = () => writer.send(draft, false, active)
  await expect(submit()).rejects.toThrow('lost response')
  await expect(submit()).rejects.toThrow('lost response')
  await submit()
  expect(calls.map(c => c.path)).toEqual(['/materials', '/materials', '/applications', '/applications'])
  expect(calls[0]).toEqual(calls[1])
  expect(calls[2]).toEqual(calls[3])
  expect(calls[0]?.key).not.toBe(calls[2]?.key)
  expect(calls[0]?.body).toEqual({ type: 'text/plain', content: 'SYNTHETIC-DOC-01' })
  expect(calls[2]?.body).toEqual({ legalName: draft.legalName, contact: 'Demo', categories: ['FOOD'], materials: ['proof-1'] })
})

it('starts a new intent after edits and can reuse a rejected proof on an extension', async () => {
  const { writer, calls } = writerWithFailures(1)
  writer.reset({ id: 'prior', content: 'SYNTHETIC-DOC-01' })
  await expect(writer.send(draft, true, active)).rejects.toThrow('lost response')
  writer.edited()
  await writer.send({ ...draft, contact: 'Revised' }, true, active)
  expect(calls.map(c => c.path)).toEqual(['/extensions', '/extensions'])
  expect(calls[0]?.key).not.toBe(calls[1]?.key)
  expect(calls[1]?.body).toEqual({ contact: 'Revised', categories: ['FOOD'], materials: ['prior'] })
})

it('does not start the second write after leaving the application page', async () => {
  const { writer, calls } = writerWithFailures()
  await writer.send(draft, false, () => false)
  expect(calls.map(c => c.path)).toEqual(['/materials'])
})

it('loads every proof of the selected historical version', async () => {
  const detail = await dossier(async path => Response.json(path === '/applications/previous'
    ? { materials: ['a', 'b'] } : { content: path }), 'previous')
  expect(detail.proofs.map(p => p.content)).toEqual(['/materials/a', '/materials/b'])
})
