import * as oauth from 'oauth4webapi'
import { createLocalJWKSet, jwtVerify, type JWTPayload } from 'jose'
import type { Pc } from './types'

const issuer = 'http://127.0.0.1:9081'
const token = issuer + '/oauth2/token'
const jwks = issuer + '/oauth2/jwks'
const lifetime = 60_000
const uuid = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/
const key = (pc: Pc) => 'nm.oidc.' + pc.client

function check(value: unknown): asserts value {
  if (!value) throw new Error('Authorization failed')
}

function callback(pc: Pc) {
  const port = { buyer: 9101, merchant: 9102, platform: 9103 }[pc.area]
  check(location.origin === pc.origin && pc.origin === 'http://127.0.0.1:' + port)
  check(pc.client === pc.area + '-pc' && pc.audience === pc.area + '-api')
  return pc.origin + '/callback'
}

export function discard(pc: Pc): void {
  try {
    sessionStorage.removeItem(key(pc))
  } catch {
    // Storage can be disabled. begin and finish require it and fail closed.
  }
}

export async function begin(pc: Pc, target = '/session'): Promise<URL> {
  try {
    const redirect = callback(pc)
    const state = oauth.generateRandomState()
    const nonce = oauth.generateRandomNonce()
    const verifier = oauth.generateRandomCodeVerifier()
    const url = new URL(issuer + '/oauth2/authorize')
    // Save before yielding so a later discard or begin supersedes this attempt.
    sessionStorage.setItem(key(pc), JSON.stringify({ state, nonce, verifier, started: Date.now(), target }))
    const challenge = await oauth.calculatePKCECodeChallenge(verifier)
    url.search = new URLSearchParams({
      client_id: pc.client, redirect_uri: redirect, response_type: 'code', scope: pc.scope,
      state, nonce, code_challenge: challenge, code_challenge_method: 'S256',
    }).toString()
    return url
  } catch {
    discard(pc)
    throw new Error('Authorization failed')
  }
}

function consume(pc: Pc) {
  const raw = sessionStorage.getItem(key(pc))
  sessionStorage.removeItem(key(pc))
  check(raw)
  const context: { state: string, nonce: string, verifier: string, started: number, target?: string } = JSON.parse(raw)
  const age = Date.now() - context.started
  check(Number.isSafeInteger(context.started) && age >= 0 && age < lifetime)
  for (const field of [context.state, context.nonce, context.verifier]) {
    check(typeof field === 'string' && /^[A-Za-z0-9_-]{43}$/.test(field))
  }
  return context
}

// HTTP is confined to these two fixed, public-client endpoints in the loopback lab.
function request(url: string, options: RequestInit) {
  check((url === token && options.method === 'POST') || (url === jwks && options.method === 'GET'))
  const headers = new Headers(options.headers)
  headers.delete('user-agent')
  return fetch(url, {
    ...options, headers, credentials: 'omit', mode: 'cors', redirect: 'error', cache: 'no-store',
    referrerPolicy: 'no-referrer', signal: AbortSignal.timeout(10_000),
  })
}

function validateClaims(pc: Pc, claims: JWTPayload, use: 'access' | 'id') {
  const audience = use === 'access' ? pc.audience : pc.client
  const now = Math.floor(Date.now() / 1000)
  check(claims.aud === audience ||
    (Array.isArray(claims.aud) && claims.aud.length === 1 && claims.aud[0] === audience))
  check(claims.domain === pc.area.toUpperCase() && claims.token_use === use)
  check(typeof claims.sub === 'string' && uuid.test(claims.sub))
  check(typeof claims.sid === 'string' && uuid.test(claims.sid))
  check(typeof claims.ver === 'number' && Number.isSafeInteger(claims.ver) && claims.ver > 0)
  check(typeof claims.iat === 'number' && Number.isSafeInteger(claims.iat) && claims.iat <= now)
  check(typeof claims.exp === 'number' && Number.isSafeInteger(claims.exp) &&
    claims.exp > now && claims.exp <= claims.iat + 301)
  return claims.exp * 1000
}

export async function finish(pc: Pc, url: URL, resume?: (target?: string) => void): Promise<{ access: string, expires: number }> {
  try {
    const context = consume(pc)
    const redirect = callback(pc)
    check(url.href.startsWith(redirect + '?') && !url.href.includes('#'))
    for (const name of url.searchParams.keys()) {
      check(['code', 'state', 'iss'].includes(name) && url.searchParams.getAll(name).length === 1)
    }
    check(url.searchParams.get('code')?.trim())
    check(!url.searchParams.has('iss') || url.searchParams.get('iss') === issuer)
    const server = { issuer, token_endpoint: token, jwks_uri: jwks }
    const client = { client_id: pc.client, id_token_signed_response_alg: 'RS256', [oauth.clockTolerance]: 0 }
    const transport = { [oauth.allowInsecureRequests]: true, [oauth.customFetch]: request }
    const params = oauth.validateAuthResponse(server, client, url, context.state)
    const response = await oauth.authorizationCodeGrantRequest(
      server, client, oauth.None(), params, redirect, context.verifier, transport,
    )
    const tokens = await oauth.processAuthorizationCodeResponse(server, client, response, {
      expectedNonce: context.nonce, requireIdToken: true,
    })
    check(tokens.token_type === 'bearer' && tokens.refresh_token === undefined)
    // Share only this exchange's verified issuer key set with the access token verifier.
    const cache = {} as oauth.JWKSCacheInput
    await oauth.validateApplicationLevelSignature(server, response, { ...transport, [oauth.jwksCache]: cache })
    const id = oauth.getValidatedIdTokenClaims(tokens)
    check(id && (id.azp === undefined || id.azp === pc.client))
    check(cache.jwks)
    const { payload, protectedHeader } = await jwtVerify(tokens.access_token, createLocalJWKSet(cache.jwks), {
      algorithms: ['RS256'], issuer, audience: pc.audience,
    })
    check(protectedHeader.kid && payload.sub === id.sub && payload.sid === id.sid && payload.ver === id.ver)
    validateClaims(pc, id, 'id')
    const expires = validateClaims(pc, payload, 'access')
    const scopes = typeof payload.scope === 'string' ? payload.scope.split(' ') : payload.scope
    const required = pc.scope.split(' ')
    check(Array.isArray(scopes) && scopes.length === required.length && required.every(s => scopes.includes(s)))
    resume?.(context.target)
    return { access: tokens.access_token, expires }
  } catch {
    // Library exceptions can include complete protocol messages in their cause.
    throw new Error('Authorization failed')
  }
}
