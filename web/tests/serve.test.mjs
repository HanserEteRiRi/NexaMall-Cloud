// @vitest-environment node
import { mkdtemp, mkdir, rm, writeFile } from 'node:fs/promises'
import { get, request } from 'node:http'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { afterEach, beforeEach, expect, test } from 'vitest'
import { start, startSites } from '../scripts/serve.mjs'
import { gatewayOrigin, selectGateway } from '../scripts/ports.mjs'

// Windows may assign a port rejected by the browser Fetch port list (e.g. 10080).
function local(url, options) {
  return new Promise((resolve, reject) => {
    request(url, options, res => {
      const chunks = []
      res.on('data', chunk => chunks.push(chunk))
      res.on('end', () => resolve(new Response(Buffer.concat(chunks), {
        status: res.statusCode, headers: res.headers,
      })))
    }).on('error', reject).end()
  })
}

let dist
let server
let origin
beforeEach(async () => {
  dist = await mkdtemp(join(tmpdir(), 'nexamall-serve-'))
  await mkdir(join(dist, 'assets'))
  await writeFile(join(dist, '.gateway-origin'), gatewayOrigin)
  await writeFile(join(dist, 'index.html'), '<main>PC</main>')
  await writeFile(join(dist, 'assets', 'app-X.js'), 'export {}')
  await writeFile(join(dist, 'assets', 'app-X.js.map'), '{}')
  await writeFile(join(dist, 'private.txt'), 'excluded')
  server = await startSites([{ area: 'buyer', port: 0, dist }])
  origin = server.origins.buyer
})
afterEach(async () => {
  await server?.close()
  await rm(dist, { recursive: true, force: true })
})

test('serves the SPA on refresh and callback without echoing credentials', async () => {
  for (const path of ['/', '/callback?code=synthetic', '/unknown/path']) {
    const res = await local(origin + path, { headers: { Cookie: 'example=synthetic' } })
    expect(res.status).toBe(200)
    expect(await res.text()).toBe('<main>PC</main>')
    expect(res.headers.has('set-cookie')).toBe(false)
    expect(res.headers.get('cache-control')).toBe('no-store')
    expect(res.headers.get('referrer-policy')).toBe('no-referrer')
    const policy = res.headers.get('content-security-policy')
    expect(policy).toContain("script-src 'self';")
    expect(policy).toContain("frame-ancestors 'none'")
    expect(policy.split('; ').find(rule => rule.startsWith('connect-src ')))
      .toBe(`connect-src 'self' ${gatewayOrigin} http://127.0.0.1:9081`)
  }
})

test('restricts static files, methods and host', async () => {
  const js = await local(origin + '/assets/app-X.js', { method: 'HEAD' })
  expect(js.headers.get('content-type')).toBe('text/javascript')
  expect(await js.text()).toBe('')
  for (const path of ['/.gateway-origin', '/assets/app-X.js.map', '/private.txt', '/assets/missing', '/%2Findex.html']) {
    expect((await local(origin + path)).status).toBe(404)
  }
  expect((await local(origin, { method: 'POST' })).status).toBe(405)
  const status = await new Promise((resolve, reject) => {
    get(origin, { headers: { Host: 'wrong.invalid' } }, res => {
      res.resume()
      resolve(res.statusCode)
    }).on('error', reject)
  })
  expect(status).toBe(400)
  await expect(start('unknown')).rejects.toThrow('Expected buyer')
})

test('only accepts the two explicit loopback gateway ports', () => {
  expect(selectGateway()).toBe('http://127.0.0.1:9080')
  expect(selectGateway('9080')).toBe(selectGateway())
  expect(selectGateway('9082')).toBe('http://127.0.0.1:9082')
  for (const invalid of ['', '9081', '09080', '9082 ', 'http://localhost:9082', '9080\n', 9080]) {
    expect(() => selectGateway(invalid)).toThrow('PC_GATEWAY_PORT')
  }
})

test('validates all builds before opening any port', async () => {
  const sites = [{ area: 'buyer', port: Number(new URL(origin).port), dist },
    { area: 'merchant', port: 0, dist: join(dist, 'other') }]
  const other = sites[1].dist
  await mkdir(other)
  await expect(startSites(sites)).rejects.toThrow('PC_GATEWAY_PORT')
  await writeFile(join(other, '.gateway-origin'), selectGateway(gatewayOrigin.endsWith('9080') ? '9082' : '9080'))
  await expect(startSites(sites)).rejects.toThrow('PC_GATEWAY_PORT')
})

test('a port conflict releases earlier listeners and leaves the owner running', async () => {
  const probe = await startSites([{ area: 'merchant', port: 0, dist }])
  const first = { area: 'merchant', port: Number(new URL(probe.origins.merchant).port), dist }
  await probe.close()
  const busy = { area: 'buyer', port: Number(new URL(origin).port), dist }
  await expect(startSites([first, busy])).rejects.toMatchObject({ code: 'EADDRINUSE', port: busy.port })
  const retry = await startSites([first])
  await retry.close()
  expect(await (await local(origin)).text()).toBe('<main>PC</main>')
})
