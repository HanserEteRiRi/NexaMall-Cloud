import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { calculatePKCECodeChallenge } from 'oauth4webapi'
import { exportJWK, generateKeyPair, SignJWT, type JWTPayload } from 'jose'
import { begin, discard, finish } from '../shared/oidc'
import type { Pc } from '../shared/types'

// Isolated protocol tests. No live server, browser account, or persistent keys.
const pc: Pc = {
  area: 'buyer', client: 'buyer-pc', origin: 'http://127.0.0.1:9101',
  audience: 'buyer-api', scope: 'openid buyer.read',
}
const issuer = 'http://127.0.0.1:9081'
const keys = await generateKeyPair('RS256')
const unrelated = await generateKeyPair('RS256')
const publicKey = { ...await exportJWK(keys.publicKey), kid: 'test' }
const storage = new Map<string, string>()
const http = vi.fn<(url: string, options: RequestInit) => Promise<Response>>()

beforeEach(() => {
  storage.clear()
  http.mockReset()
  vi.stubGlobal('location', { origin: pc.origin })
  vi.stubGlobal('sessionStorage', {
    getItem: (name: string) => storage.get(name) ?? null,
    setItem: (name: string, value: string) => storage.set(name, value),
    removeItem: (name: string) => storage.delete(name),
  })
  vi.stubGlobal('fetch', http)
})

afterEach(() => {
  vi.unstubAllGlobals()
  vi.useRealTimers()
})

function callback(auth: URL) {
  const url = new URL(pc.origin + '/callback')
  url.searchParams.set('code', 'sample')
  url.searchParams.set('state', auth.searchParams.get('state')!)
  return url
}

async function exchange(auth: URL, id: JWTPayload = {}, access: JWTPayload = {}, wrongKey = '') {
  const iat = Math.floor(Date.now() / 1000)
  const exp = iat + 300
  const claims = {
    iss: issuer, iat, exp, sub: crypto.randomUUID(), sid: crypto.randomUUID(), ver: 1, domain: 'BUYER',
  }
  const sign = (use: string, fields: JWTPayload) =>
    new SignJWT({ ...claims, token_use: use, ...fields })
      .setProtectedHeader({ alg: 'RS256', kid: 'test' })
      .sign((wrongKey === use ? unrelated : keys).privateKey)
  const idToken = await sign('id', { aud: pc.client, nonce: auth.searchParams.get('nonce'), ...id })
  const accessToken = await sign('access', { aud: [pc.audience], scope: ['buyer.read', 'openid'], ...access })
  http.mockResolvedValueOnce(Response.json({
    token_type: 'Bearer', id_token: idToken, access_token: accessToken, expires_in: 300,
  })).mockResolvedValueOnce(Response.json({ keys: [publicKey] }))
  return { access: accessToken, expires: exp * 1000 }
}

it('uses S256 and two credential-free, redirect-free calls, returning only the verified access token', async () => {
  const auth = await begin(pc)
  expect(auth.origin + auth.pathname).toBe(issuer + '/oauth2/authorize')
  expect(Object.fromEntries(auth.searchParams)).toMatchObject({
    response_type: 'code', client_id: pc.client, redirect_uri: pc.origin + '/callback',
    scope: pc.scope, code_challenge_method: 'S256',
  })
  const expected = await exchange(auth)
  const url = callback(auth)
  const first = finish(pc, url)
  expect(storage.size).toBe(0)
  await expect(finish(pc, url)).rejects.toThrow('Authorization failed')
  const result = await first
  expect(result.access === expected.access).toBe(true)
  expect(result.expires).toBe(expected.expires)
  expect(Object.keys(result).sort()).toEqual(['access', 'expires'])
  expect(http.mock.calls.map(([url, options]) => [url, options.method])).toEqual([
    [issuer + '/oauth2/token', 'POST'], [issuer + '/oauth2/jwks', 'GET'],
  ])
  for (const [, options] of http.mock.calls) {
    expect(options).toMatchObject({ credentials: 'omit', redirect: 'error', mode: 'cors', cache: 'no-store' })
    expect(new Headers(options.headers).has('authorization')).toBe(false)
  }
  const body = http.mock.calls[0]![1].body as URLSearchParams
  expect([...body.keys()].sort()).toEqual(['client_id', 'code', 'code_verifier', 'grant_type', 'redirect_uri'])
  expect(body.get('client_id')).toBe(pc.client)
  expect(body.get('redirect_uri')).toBe(pc.origin + '/callback')
  expect(await calculatePKCECodeChallenge(body.get('code_verifier')!)).toBe(auth.searchParams.get('code_challenge'))
  expect(storage.size).toBe(0)
})

it.each(['state', 'issuer', 'origin', 'path', 'duplicate', 'fragment', 'cancel', 'timeout', 'discard'])(
  'consumes and rejects a bad callback before exchange (%s)', async reason => {
    vi.useFakeTimers({ toFake: ['Date'] })
    const auth = await begin(pc)
    const url = callback(auth)
    switch (reason) {
      case 'state': url.searchParams.set('state', 'other'); break
      case 'issuer': url.searchParams.set('iss', 'http://127.0.0.1:9082'); break
      case 'origin': url.port = '9102'; break
      case 'path': url.pathname = '/callback/'; break
      case 'duplicate': url.searchParams.append('code', 'other'); break
      case 'fragment': url.hash = 'other'; break
      case 'cancel': url.searchParams.set('error', 'access_denied'); break
      case 'timeout': vi.setSystemTime(Date.now() + 60_000); break
      case 'discard': discard(pc); break
    }
    await expect(finish(pc, url)).rejects.toThrow('Authorization failed')
    expect(storage.size).toBe(0)
    await expect(finish(pc, callback(auth))).rejects.toThrow('Authorization failed')
    expect(http).not.toHaveBeenCalled()
  },
)

it('rejects mismatched portal and client configuration', async () => {
  await expect(begin({ ...pc, client: 'merchant-pc' })).rejects.toThrow('Authorization failed')
  await expect(begin({ ...pc, origin: 'http://127.0.0.1:9102' })).rejects.toThrow('Authorization failed')
  expect(storage.size).toBe(0)
})

it.each([
  ['nonce', { nonce: 'other' }, {}],
  ['client', { aud: 'merchant-pc' }, {}],
  ['issuer', { iss: 'http://127.0.0.1:9082' }, {}],
  ['expired ID', { exp: 1 }, {}],
  ['expired access', {}, { exp: 1 }],
  ['domain', {}, { domain: 'MERCHANT' }],
  ['audience', {}, { aud: ['buyer-api', 'merchant-api'] }],
  ['subject', {}, { sub: crypto.randomUUID() }],
  ['session', {}, { sid: crypto.randomUUID() }],
  ['version', {}, { ver: 2 }],
  ['scope', {}, { scope: 'openid merchant.read' }],
  ['token use', {}, { token_use: 'id' }],
  ['id', {}, {}],
  ['access', {}, {}],
] satisfies [string, JWTPayload, JWTPayload][])('rejects invalid claims or signature (%s)', async (name, id, access) => {
  const auth = await begin(pc)
  await exchange(auth, id, access, name)
  await expect(finish(pc, callback(auth))).rejects.toThrow('Authorization failed')
  expect(storage.size).toBe(0)
})

it('drops the context on transport failure and never exposes the underlying error or retries', async () => {
  const url = callback(await begin(pc))
  http.mockRejectedValueOnce(new Error('internal detail'))
  await expect(finish(pc, url)).rejects.toMatchObject({ message: 'Authorization failed' })
  await expect(finish(pc, url)).rejects.toThrow('Authorization failed')
  expect(storage.size).toBe(0)
  expect(http).toHaveBeenCalledTimes(1)
})
