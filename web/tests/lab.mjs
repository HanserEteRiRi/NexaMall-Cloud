import { chromium } from '@playwright/test'
import { randomBytes } from 'node:crypto'
import { createInterface } from 'node:readline'
import assert from 'node:assert/strict'
import { start } from '../scripts/serve.mjs'

const input = createInterface({ input: process.stdin })[Symbol.asyncIterator]()
const issuer = 'http://127.0.0.1:9081'
const email = 'dev@example.invalid'
const password = randomBytes(24).toString('base64url')
const count = (name, value) => console.log('count ' + name + '=' + value)
async function mail() {
  console.log('mail')
  const letter = JSON.parse((await input.next()).value)
  assert.equal(letter.email, email)
  return letter
}

// Seed only registration and activation, never a login session.
async function prepare(page, area) {
  const request = page.request
  const post = async (path, form) => {
    const csrf = await request.get(issuer + '/csrf')
    const result = await request.post(issuer + '/' + area + '/' + path, {
      headers: { Origin: issuer, 'Content-Type': 'application/x-www-form-urlencoded', 'X-XSRF-TOKEN': await csrf.text() },
      data: new URLSearchParams(form).toString(),
    })
    return result.status()
  }
  assert.equal(await post('register', { email }), 202)
  const letter = await mail()
  assert.equal(letter.domain, area.toUpperCase())
  assert.equal(await post('activate', { token: letter.token, password }), 200)
}
async function smoke(browser, origins) {
  const context = await browser.newContext()
  const page = await context.newPage()
  page.setDefaultTimeout(10000)
  for (const [index, area] of Object.keys(origins).entries()) {
    count('stage', index * 10 + 1)
    const origin = origins[area]
    await page.goto(origin)
    if (process.env.PC_MODE !== 'identity') {
      const code = await page.evaluate(async area =>
        (await fetch('http://127.0.0.1:9080/api/' + area + '/status', { credentials: 'omit' })).status, area)
      assert.equal(code, 401)
    }
    await page.locator('select').selectOption('en')
    const response = page.waitForResponse(r => r.url() === issuer + '/account/' + area + '/en/login')
    await page.locator('[data-action=login]').click()
    const headers = (await response).headers()
    assert.match(headers['content-security-policy'], /frame-ancestors 'none'/)
    assert.equal(headers['referrer-policy'], 'no-referrer')
    assert.ok(headers['x-request-id'])
    assert.match(headers['cache-control'], /no-store/)
    const form = page.locator('[name=email]')
    await form.waitFor()
    assert.equal(await page.locator('html').getAttribute('lang'), 'en')
    count('stage', index * 10 + 2)
    const missing = await page.evaluate(async area => (await fetch('/auth/' + area + '/password', {
      method: 'POST', headers: { 'Content-Type': 'application/x-www-form-urlencoded' }, body: '',
    })).status, area)
    assert.equal(missing, 403)
    if (area !== 'platform') await prepare(page, area)
    count('stage', index * 10 + 3)
    await form.fill(email)
    await page.locator('[name=password]').fill(password)
    const result = page.waitForResponse(r => r.url() === issuer + '/auth/' + area + '/password')
    await page.locator('button[type=submit]').click()
    const status = (await result).status()
    count('password', status)
    if (area === 'platform') {
      assert.equal(status, 401)
      await page.getByRole('alert').waitFor()
    } else {
      assert.equal(status, 200)
      await page.waitForURL(origin + '/connect')
      assert.equal((await page.request.get(issuer + '/auth/' + area + '/devices')).status(), 200)
    }
  }
  for (const path of ['/account/platform/en/register', '/account/buyer/en/login?return=external',
    '/account/buyer/en/invite', '/account/assets/missing.js']) {
    assert.equal((await page.request.get(issuer + path)).status(), 404)
  }
  count('csrf-rejected', 3)
  count('csrf-checked', 3)
  count('closed-routes', 4)
}
const sites = await start()
try {
  const browser = await chromium.launch()
  try {
    await smoke(browser, sites.origins)
  } finally { await browser.close() }
} finally {
  await sites.close()
  await input.return()
  process.stdin.unref?.()
}
console.log('done')
