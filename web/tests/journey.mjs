import assert from 'node:assert/strict'
import { randomBytes } from 'node:crypto'
import { action, active, bind, details, field, finish, goLogin, register, signIn, submit } from './accounts.mjs'
import { gatewayOrigin } from '../scripts/ports.mjs'

async function status(page, area, expected) {
  const result = page.waitForResponse(response =>
    response.url() === gatewayOrigin + '/api/' + area + '/status' && response.request().method() === 'GET')
  await action(page, 'check').click()
  assert.equal((await result).status(), expected)
  if (expected === 200) await active(page)
  else {
    await page.locator('[data-session=denied]').waitFor()
    await action(page, 'login').waitFor()
    assert.equal(await action(page, 'devices').count(), 0)
  }
}
async function isolated(pages) {
  await status(pages.merchant, 'merchant', 200)
  await status(pages.platform, 'platform', 200)
}

async function deviceTab(page) {
  const view = await page.context().newPage()
  await view.goto(await action(page, 'devices').getAttribute('href'))
  await view.locator('.device-current').waitFor()
  return view
}
async function cleared(view) {
  await view.getByRole('alert').waitFor()
  assert.equal(await view.locator('.device-current, .device-other, .device-history, [data-action], input').count(), 0)
}

// Hold only the completion of a real history read. Never modify the response.
async function delayHistory(view) {
  await view.evaluate(() => {
    const json = Response.prototype.json
    Response.prototype.json = async function () {
      const body = await json.call(this)
      if (this.url.endsWith('/history')) {
        await new Promise(resolve => { window.releaseHistory = resolve })
      }
      return body
    }
  })
  await action(view, 'refresh').click()
  await view.waitForFunction(() => Boolean(window.releaseHistory))
}

async function reset(lab, second) {
  const { email, password, pages, issuer, mail, count } = lab
  const fresh = randomBytes(24).toString('base64url')
  const page = pages.buyer
  await action(page, 'login').click()
  await signIn(page, email, password)
  const delayed = await deviceTab(page)
  const merchant = await deviceTab(pages.merchant)
  await delayHistory(delayed)
  const recovery = await page.context().newPage()
  await recovery.goto(issuer + '/account/buyer/ja/forgot')
  await field(recovery, 'email').fill(email)
  await submit(recovery)
  await recovery.locator('[data-step=reset]').waitFor()
  const letter = await mail()
  assert.equal(letter.purpose, 'RESET')
  await field(recovery, 'token').fill(letter.token)
  await field(recovery, 'password').fill(fresh)
  await submit(recovery)
  await finish(recovery, 'reset')
  await cleared(delayed)
  await delayed.evaluate(() => {
    window.releaseHistory()
    return new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(() => resolve(true))))
  })
  await cleared(delayed)
  assert.equal(await merchant.locator('.device-current').count(), 1)
  count('late-read-discarded', 1)
  await delayed.close()
  await merchant.close()
  await status(page, 'buyer', 401)
  await status(second, 'buyer', 401)
  await goLogin(recovery)
  await details(recovery, email, password)
  const rejected = recovery.waitForResponse(r => r.url().endsWith('/auth/buyer/password'))
  await submit(recovery)
  assert.equal((await rejected).status(), 401)
  await recovery.getByRole('alert').waitFor()
  await signIn(recovery, email, fresh)
  await isolated(pages)
  count('reset-revoked', 2)
  count('old-password-denied', 1)
  await recovery.close()
  return fresh
}

async function optionalFactor(lab, fresh) {
  const { pages, issuer, email, count } = lab
  const page = pages.buyer
  await page.goto(issuer + '/account/buyer/ja/enroll')
  const next = await bind(page, email, fresh)
  await goLogin(page)
  await signIn(page, email, fresh, next)
  await page.goto(issuer + '/account/buyer/ja/disable')
  await details(page, email, fresh)
  await field(page, 'otp').fill(await next())
  await submit(page)
  await finish(page, 'disable')
  await goLogin(page)
  await signIn(page, email, fresh)
  count('optional-factor', 1)
}

async function boundaries(lab) {
  const { origins, issuer, count, browser } = lab
  const other = await browser.newContext()
  other.setDefaultTimeout(10000)
  const page = await other.newPage()
  await page.goto(origins.buyer)
  const mismatch = await page.evaluate(async url => {
    try { await fetch(url, { credentials: 'omit' }); return false } catch { return true }
  }, gatewayOrigin + '/api/merchant/status')
  assert.equal(mismatch, true)
  const rejection = page.waitForResponse(r => r.url().startsWith(issuer + '/oauth2/authorize'))
  await page.locator('[href="/connect"]').click()
  assert.equal((await rejection).status(), 401)
  await page.getByRole('alert').waitFor()
  assert.equal(new URL(page.url()).search, '')
  for (const fragment of ['?error=access_denied', '?error=access_denied', '?state=expired']) {
    await page.goto(origins.buyer + '/callback' + fragment)
    await page.locator('[data-session=interrupted]').waitFor()
    assert.equal(page.url(), origins.buyer + '/callback')
    await action(page, 'login').waitFor()
  }
  count('interrupted', 3)
  count('origin-denied', 1)
  count('expired-recovery', 1)
  await other.close()
}

export async function journey(lab) {
  const { browser, origins, issuer, email, password, pages, count, stopIdentity, monitor } = lab
  const other = await browser.newContext()
  other.setDefaultTimeout(12000)
  const second = await other.newPage()
  await second.goto(origins.buyer)
  await action(second, 'login').click()
  await signIn(second, email, password)
  const devices = await other.newPage()
  await devices.goto(await action(second, 'devices').getAttribute('href'))
  await field(devices, 'label').fill('Laptop-2')
  await action(devices, 'rename').click()
  await devices.locator('.device-current strong').filter({ hasText: 'Laptop-2' }).waitFor()
  assert.equal(await devices.locator('.device-other').count(), 1)
  await action(devices, 'revoke').click()
  await devices.locator('.device-empty').waitFor()
  await status(pages.buyer, 'buyer', 401)
  await status(second, 'buyer', 200)
  await isolated(pages)
  count('remote-revoked', 1)
  count('siblings-active', 2)
  await devices.close()
  const fresh = await reset(lab, second)
  await other.close()
  await optionalFactor(lab, fresh)
  await boundaries(lab)

  // A new account in this tab must not retain the previous user's device label.
  const buyer = pages.buyer
  await action(buyer, 'devices').click()
  await field(buyer, 'label').fill('Former-Device')
  await action(buyer, 'rename').click()
  await buyer.locator('.device-current strong').filter({ hasText: 'Former-Device' }).waitFor()
  const old = await buyer.context().newPage()
  await old.goto(buyer.url())
  await old.locator('.device-current strong').filter({ hasText: 'Former-Device' }).waitFor()
  await action(buyer, 'logout').click()
  await cleared(old)
  await buyer.waitForURL(origins.buyer + '/signed-out')
  await buyer.goBack({ waitUntil: 'commit' })
  await buyer.locator('[data-action=login], .device-back, input[name=email]').first().waitFor()
  assert.equal(await buyer.getByText('Former-Device').count(), 0)
  const another = 'alternate@example.invalid'
  await buyer.goto(issuer + '/account/buyer/ja/register')
  await register(buyer, another, fresh, () => lab.mail(another))
  await goLogin(buyer)
  await signIn(buyer, another, fresh)
  await cleared(old)
  assert.equal(await old.getByText('Former-Device').count(), 0)
  await old.close()
  await buyer.reload({ waitUntil: 'commit' })
  await active(buyer)
  await action(buyer, 'devices').click()
  await buyer.locator('.device-current').waitFor()
  assert.equal(await buyer.getByText('Former-Device').count(), 0)
  await buyer.locator('.device-back').click()
  await active(buyer)
  const former = await deviceTab(buyer)
  const switcher = await buyer.context().newPage()
  await switcher.goto(issuer + '/account/buyer/ja/login')
  await signIn(switcher, email, fresh)
  await cleared(former)
  await buyer.locator('[data-session=denied]').waitFor()
  await former.close()
  await switcher.close()
  count('switched-account', 1)
  await isolated(pages)
  await pages.merchant.context().setOffline(true)
  await action(pages.merchant, 'check').click()
  await pages.merchant.locator('[data-session=unavailable]').waitFor()
  await pages.merchant.context().setOffline(false)
  await status(pages.merchant, 'merchant', 200)
  count('reconnected', 1)
  try { await monitor.check() } catch (failure) {
    for (const [name, total] of Object.entries(monitor.stats())) count(name, total)
    throw failure
  }
  await stopIdentity()
  await action(pages.merchant, 'check').click()
  await pages.merchant.locator('[data-session=unavailable]').waitFor()
  assert.equal(await action(pages.merchant, 'devices').count(), 0)
  count('offline-safe', 1)
  await monitor.check()
}
