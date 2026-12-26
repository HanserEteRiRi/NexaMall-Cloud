import { expect, it } from 'vitest'
import { acceptance, credential } from '../apps/merchant-pc/invite'

const id = 'abcdef01-2345-4678-9abc-def012345678'
const token = id + '.' + 'aB0_-'.repeat(8) + '12A'

it('rejects malformed invitations before contacting the API', async () => {
  let calls = 0
  const accept = acceptance(async () => {
    calls++
    return Response.json({ generation: 1 })
  })
  expect(credential.test(token)).toBe(true)
  for (const invalid of [
    '', id, token.slice(37), token.replace(id, id.toUpperCase()), token.replace('-', ''),
    token.replace('.', '/'), token.replace('_', '+'), token.slice(0, -1), token + 'A',
    token.slice(0, -1) + '=', ' ' + token, token + '\n', token + '?shop=1',
  ]) {
    expect(credential.test(invalid)).toBe(false)
    await expect(accept(invalid)).rejects.toThrow('Invalid credential')
  }
  expect(calls).toBe(0)
})

function lostResponse(retry: string) {
  const keys: string[] = []
  const accept = acceptance(async (path, write) => {
    if (!write) throw new Error('Missing write')
    expect(path === '/invitations/' + id + '/accept').toBe(true)
    const expected = keys.length === 0 ? token : retry
    expect('token' in write.body && write.body.token === expected).toBe(true)
    expect(Boolean(write.key) && write.key !== expected).toBe(true)
    keys.push(write.key)
    if (keys.length === 1) throw new Error('Lost response')
    return Response.json({ generation: 2 })
  })
  return { accept, keys }
}

it('reuses the key on explicit retry and starts a new intent after success', async () => {
  const { accept, keys } = lostResponse(token)
  await expect(accept(token)).rejects.toThrow('Lost response')
  expect(keys).toHaveLength(1)
  await expect(accept(token)).resolves.toEqual({ generation: 2 })
  expect(keys[1] === keys[0]).toBe(true)
  await expect(accept(token)).resolves.toEqual({ generation: 2 })
  expect(keys).toHaveLength(3)
  expect(keys[2] !== keys[1]).toBe(true)
})

it('uses a fresh key for a replacement credential with the same invitation ID', async () => {
  const replacement = token.slice(0, -1) + 'Q'
  const { accept, keys } = lostResponse(replacement)
  await expect(accept(token)).rejects.toThrow('Lost response')
  await expect(accept(replacement)).resolves.toEqual({ generation: 2 })
  expect(keys).toHaveLength(2)
  expect(keys[1] !== keys[0]).toBe(true)
})
