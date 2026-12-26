import { expect, it } from 'vitest'
import { actions, command, dossier, validReason, type Policy, type Submission } from '../apps/platform-pc/review'

it('requires a bounded reason unless approving without a note', () => {
  expect(validReason('')).toBe(false)
  expect(validReason('', true)).toBe(true)
  expect(validReason('審'.repeat(200))).toBe(true)
  for (const note of [' ', ' leading', 'trailing ', 'line\nbreak', '😀'.repeat(101)]) {
    expect(validReason(note, true)).toBe(false)
  }
})

it('keeps the applicant, version and document IDs together', async () => {
  const application: Submission = { applicant: 'a', id: 'one', version: 4, purpose: 'EXTEND',
    status: 'PENDING', submittedAt: '', contact: 'demo', legalName: 'Example' }
  const load = (changes: Partial<Submission>, proof = 'p') => dossier(async path =>
    Response.json(path === '/applications/one'
      ? { application: { ...application, ...changes }, materials: ['p'] }
      : { id: proof, content: 'SYNTHETIC-001' }), application)
  expect((await load({})).proofs[0]?.content).toBe('SYNTHETIC-001')
  await expect(load({ applicant: 'b' })).rejects.toThrow()
  await expect(load({ version: 3 })).rejects.toThrow()
  await expect(load({}, 'other')).rejects.toThrow()
})

it('reads current results after both a conflict and a historical receipt', async () => {
  const calls: string[] = []
  const writer = command(async path => {
    calls.push(path)
    return calls.length === 1 ? new Response(null, { status: 409 }) : Response.json({ version: 3 })
  })
  async function check() { calls.push('refresh') }
  expect(await writer.execute('/decision', {}, check)).toBe(true)
  expect(await writer.execute('/state', {}, check)).toBe(false)
  expect(calls).toEqual(['/decision', 'refresh', '/state', 'refresh'])
})

it('preserves uncertain intent until a retry, edit or change of store', async () => {
  const keys: string[] = []
  const writer = command(async (_, write) => {
    keys.push(write!.key)
    throw new Error('timeout')
  })
  const send = (path: string) => writer.execute(path, { version: 2 }, async () => { throw new Error('unexpected') })
  await expect(send('/a')).rejects.toThrow('timeout')
  await expect(send('/a')).rejects.toThrow('timeout')
  writer.clear()
  await expect(send('/a')).rejects.toThrow('timeout')
  await expect(send('/b')).rejects.toThrow('timeout')
  expect(keys[0]).toBe(keys[1])
  expect(new Set(keys).size).toBe(3)
})

it('never offers a no-op, merchant action or change after permanent closure', () => {
  const policy: Policy = { version: 1, intent: 'PAUSED', restriction: 'NONE', closed: false,
    reason: 'PAUSED', publish: false, newOrders: false, pay: true, ship: true, history: true,
    refund: true, support: true, refundUnshipped: false }
  expect(actions(policy)).toEqual(['FREEZE_BUSINESS','FREEZE_RISK'])
  expect(actions({ ...policy, restriction: 'BUSINESS' })).toEqual(['FREEZE_RISK','UNFREEZE'])
  expect(actions({ ...policy, restriction: 'RISK' })).toEqual(['FREEZE_BUSINESS','UNFREEZE'])
  expect(actions({ ...policy, closed: true })).toEqual([])
})
