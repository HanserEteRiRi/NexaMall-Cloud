import { chromium } from '@playwright/test'
import { randomBytes } from 'node:crypto'
import { createInterface } from 'node:readline'
import assert from 'node:assert/strict'
import { gatewayOrigin } from '../scripts/ports.mjs'
import { start } from '../scripts/serve.mjs'

const input = createInterface({ input: process.stdin })[Symbol.asyncIterator]()
const issuer = 'http://127.0.0.1:9081'
const email = 'dev@example.invalid'
const password = randomBytes(24).toString('base64url')
const count = (name, value) => console.log('count ' + name + '=' + value)
async function control(command, expected) {
  console.log(command)
  assert.equal((await input.next()).value, expected)
}
async function stopIdentity() {
  console.log('stop-identity')
  assert.equal((await input.next()).value, 'stopped')
}
async function mail(recipient = email) {
  console.log('mail')
  const letter = JSON.parse((await input.next()).value)
  assert.equal(letter.email, recipient)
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
  // In identity-only diagnostics the PC handoff must not contact a busy gateway.
  if (process.env.PC_MODE === 'identity') {
    await context.route(gatewayOrigin + '/**', route => route.abort())
  }
  const page = await context.newPage()
  page.setDefaultTimeout(10000)
  page.on('response', r => {
    const { pathname } = new URL(r.url())
    if (['/oauth2/token', '/oauth2/authorize', '/oauth2/jwks'].includes(pathname)) count(pathname.endsWith('token') ? 'exchange' : pathname.split('/').at(-1), r.status())
    if (pathname.endsWith('/status')) count('gateway', r.status())
  })
  for (const [index, area] of Object.keys(origins).entries()) {
    count('stage', index * 10 + 1)
    const origin = origins[area]
    await page.goto(origin)
    if (process.env.PC_MODE !== 'identity') {
      const code = await page.evaluate(async url =>
        (await fetch(url, { credentials: 'omit' })).status, gatewayOrigin + '/api/' + area + '/status')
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
    count('signin', status)
    if (area === 'platform') {
      assert.equal(status, 401)
      await page.getByRole('alert').waitFor()
    } else {
      assert.equal(status, 200)
      if (process.env.PC_MODE !== 'identity') {
        await page.locator('[data-session=active]').waitFor()
        count('stage', index * 10 + 6)
        assert.equal(page.url(), origin + '/session')
        count('stage', index * 10 + 4)
        assert.equal(await page.evaluate(() => Object.keys(sessionStorage).filter(k => k.startsWith('nm.oidc.')).length), 0)
        count('stage', index * 10 + 5)
        await page.reload({ waitUntil: 'commit' })
        await page.locator('[data-session=active]').waitFor()
        count('stage', index * 10 + 6)
        assert.equal(page.url(), origin + '/session')
        count('renewed', 1)
        const sibling = await context.newPage()
        await sibling.goto(origin + '/connect', { waitUntil: 'commit' })
        await sibling.locator('[data-session=active]').waitFor({ timeout: 10000 })
        await sibling.locator('[data-action=devices]').click()
        await sibling.locator('.device-current').waitFor()
        await sibling.locator('.device-back').click()
        await sibling.locator('[data-session=active]').waitFor()
        const stillActive = await page.locator('[data-session=active]').count()
        count('retained', stillActive)
        assert.equal(stillActive, 1)
        {
          const reading = page.waitForResponse(r => r.url() === gatewayOrigin + '/api/' + area + '/status' && r.request().method() === 'GET')
          await page.locator('[data-action=check]').click()
          assert.equal((await reading).status(), 200)
          await page.locator('[data-session=active]').waitFor()
        }
        await sibling.locator('[data-action=devices]').click()
        await sibling.locator('.device-current').waitFor()
        const previous = await context.newPage()
        await previous.goto(sibling.url())
        await previous.locator('.device-current').waitFor()
        assert.equal((await page.request.get(issuer + '/auth/' + area + '/devices')).status(), 200)
        await sibling.locator('[data-action=logout]').click()
        await sibling.waitForURL(origin + '/signed-out')
        await previous.getByRole('alert').waitFor()
        count('stale-devices', await previous.locator('.device-current').count())
        assert.equal(await previous.locator('[data-action=rename], [data-action=logout]').count(), 0)
        await previous.close()
        await page.locator('[data-session=denied]').waitFor()
        await sibling.close()
        count('parallel-tabs', 2)
      }
      if (process.env.PC_MODE === 'identity') assert.equal((await page.request.get(issuer + '/auth/' + area + '/devices')).status(), 200)
    }
  }
  for (const path of ['/account/platform/en/register', '/account/buyer/en/login?return=external',
    '/account/buyer/en/invite', '/account/assets/missing.js']) {
    assert.equal((await page.request.get(issuer + path)).status(), 404)
  }
  const data = { client_id: 'buyer-pc', grant_type: 'authorization_code', code: 'unused',
    redirect_uri: origins.buyer + '/callback', code_verifier: 'a'.repeat(43) }
  for (const [origin, form] of [['http://127.0.0.1:9199', data],
    [origins.merchant, data], [origins.buyer, { ...data, redirect_uri: origins.platform + '/callback' }]]) {
    const request = await browser.newContext()
    try {
      const result = await request.request.post(issuer + '/oauth2/token', {
        form, headers: { Origin: origin },
      })
      assert.equal(result.status(), 403)
      assert.equal(result.headers()['access-control-allow-origin'], undefined)
    } finally { await request.close() }
  }
  count('cors-denied', 3)
  count('csrf-rejected', 3)
  count('csrf-checked', 3)
  count('closed-routes', 4)
}
async function exercise(sites) {
  const browser = await chromium.launch()
  try {
    if (process.env.PC_MODE === 'staff') {
      const { staffJourney } = await import('./staffJourney.mjs')
      return await staffJourney({ browser, origins: sites.origins, mail, password, count, control })
    }
    if (process.env.PC_MODE === 'review') {
      const { reviewJourney } = await import('./reviewJourney.mjs')
      return await reviewJourney({ browser, origins: sites.origins, issuer, email, mail, password, count, control })
    }
    if (process.env.PC_MODE === 'applications') {
      const { merchantJourney } = await import('./merchantJourney.mjs')
      return await merchantJourney({ browser, origins: sites.origins, mail, password, count, control })
    }
    if (process.env.PC_MODE === 'orders') {
      const { orderJourney } = await import('./orderJourney.mjs')
      return await orderJourney({ browser, origins: sites.origins, mail, password, count, control, devicePassword: (await input.next()).value })
    }
    if (['visual', 'full'].includes(process.env.PC_MODE)) {
      const { visual } = await import('./visual.mjs')
      await visual(browser, sites.origins, count)
    }
    if (['full', 'accounts'].includes(process.env.PC_MODE)) {
      const { accounts } = await import('./accounts.mjs')
      await accounts({ browser, origins: sites.origins, issuer, email, password, mail, count, stopIdentity })
    } else if (process.env.PC_MODE !== 'visual') await smoke(browser, sites.origins)
  } catch (failure) {
    const source = failure.stack?.match(/(lab|accounts|journey|visual|privacy|orderJourney|merchantJourney|reviewJourney|staffJourney)\.mjs:(\d+)/)
    count('failure-' + (source?.[1] || 'unknown').toLowerCase(), source?.[2] || 0)
    throw new Error('Browser assertion failed')
  } finally { await browser.close() }
}

const sites = await start()
try {
  if (['manual', 'business'].includes(process.env.PC_MODE)) {
    const { mailbox } = await import('../scripts/terminal.mjs')
    await mailbox(input)
  } else await exercise(sites)
} finally {
  await sites.close()
  await input.return()
  process.stdin.unref?.()
}
console.log('done')
