import assert from 'node:assert/strict'
import { setTimeout as delay } from 'node:timers/promises'
import { TOTP } from 'otpauth'

export const field = (page, name) => page.locator('input[name="' + name + '"]')
export const action = (page, name) => page.locator('[data-action="' + name + '"]')
export const submit = page => page.locator('button[type=submit]').click()
export const active = page => page.locator('[data-session=active]').waitFor()
export const finish = (page, step) => page.locator('[data-complete="' + step + '"]').waitFor()
export const goLogin = page => page.locator('[data-go=login]').click()
export const details = async (page, email, password) => {
  await field(page, 'email').fill(email)
  await field(page, 'password').fill(password)
}
export async function signIn(page, email, password, totp) {
  await details(page, email, password)
  await submit(page)
  if (totp) {
    await field(page, 'otp').fill(await totp())
    await submit(page)
  }
  await active(page)
}
export async function mailLogin(page, email, mail) {
  await page.locator('[data-method=mail]').click()
  await field(page, 'email').fill(email)
  await submit(page)
  await field(page, 'code').waitFor()
  const letter = await mail()
  assert.equal(letter.purpose, 'LOGIN')
  await field(page, 'code').fill(letter.token)
  await submit(page)
  await active(page)
}
export async function bind(page, email, password) {
  await page.locator('[data-step=enroll]').waitFor()
  await details(page, email, password)
  await submit(page)
  const secret = await page.locator('[data-seed]').textContent()
  const app = new TOTP({ secret: secret.replaceAll(' ', ''), period: 30, digits: 6, algorithm: 'SHA1' })
  let last = -1
  const next = async () => {
    if (app.counter() === last) await delay(app.remaining() + 300)
    last = app.counter()
    return app.generate()
  }
  await field(page, 'otp').fill(await next())
  await submit(page)
  await finish(page, 'bind')
  assert.equal(await page.locator('[data-seed]').count(), 0)
  return next
}
export async function register(page, email, password, mail) {
  await field(page, 'email').fill(email)
  await submit(page)
  await page.locator('[data-step=activate]').waitFor()
  const activation = await mail()
  assert.equal(activation.purpose, 'ACTIVATE')
  await field(page, 'token').fill(activation.token)
  await field(page, 'password').fill(password)
  await submit(page)
  await finish(page, 'activate')
}
export async function accounts(lab) {
  const { browser, origins, issuer, email, password, mail, count } = lab
  const context = await browser.newContext()
  context.setDefaultTimeout(12000)
  const { watch } = await import('./privacy.mjs')
  const monitor = await watch(context, origins)
  const pages = {}
  for (const [area, lang] of Object.entries({ platform: 'en', buyer: 'ja', merchant: 'en' })) {
    const page = pages[area] = await context.newPage()
    await page.goto(origins[area])
    await page.locator('select').selectOption(lang)
    await action(page, 'join').click()
    assert.equal(await page.locator('html').getAttribute('lang'), lang)
  }
  const { platform, buyer, merchant } = pages
  count('account-stage', 1)
  const invitation = await mail()
  assert.equal(invitation.purpose, 'INVITE')
  await field(platform, 'token').fill(invitation.token)
  await field(platform, 'password').fill(password)
  await submit(platform)
  await platform.locator('[data-step=enroll]').waitFor()
  const unbound = await context.newPage()
  await unbound.goto(issuer + '/account/platform/en/login')
  assert.equal(await unbound.locator('[data-method=mail]').count(), 0)
  await details(unbound, email, password)
  const blocked = unbound.waitForResponse(r => r.url().endsWith('/auth/platform/password'))
  await submit(unbound)
  assert.equal((await blocked).status(), 401)
  await unbound.close()
  count('unbound', 401)
  const next = await bind(platform, email, password)
  count('account-stage', 2)
  for (const page of [buyer, merchant]) {
    await register(page, email, password, mail)
    await goLogin(page)
    await mailLogin(page, email, mail)
    count('mail-login', 1)
  }
  count('account-stage', 3)
  await goLogin(platform)
  await signIn(platform, email, password, next)
  for (const [area, page] of Object.entries(pages)) {
    assert.equal(page.url(), origins[area] + '/session')
    await action(page, 'check').click()
    await active(page)
    count(area + '-active', 1)
  }
  const devices = await context.newPage()
  await devices.goto(await action(platform, 'devices').getAttribute('href'))
  await devices.locator('a[href$="/invite"]').waitFor()
  await field(devices, 'label').fill('Desk-1')
  await action(devices, 'rename').click()
  await devices.locator('.device-current strong').filter({ hasText: 'Desk-1' }).waitFor()
  await devices.locator('.device-history summary').click()
  await devices.locator('.device-history .device-row').first().waitFor()
  count('renamed', 1)
  await devices.locator('a[href$="/invite"]').click()
  const staff = 'staff-admin@example.invalid'
  await field(devices, 'email').fill(staff)
  await submit(devices)
  await finish(devices, 'invite')
  assert.equal((await mail(staff)).purpose, 'INVITE')
  count('invited', 1)
  await devices.close()
  if (process.env.PC_MODE === 'full') {
    const { journey } = await import('./journey.mjs')
    await journey({ ...lab, pages, context, monitor })
    for (const [name, total] of Object.entries(monitor.stats())) count(name, total)
  }
  await context.close()
}
