import assert from 'node:assert/strict'
import { randomBytes } from 'node:crypto'
import { createInterface } from 'node:readline'
import { setTimeout as delay } from 'node:timers/promises'
import { chromium } from '@playwright/test'
import { gatewayOrigin } from '../scripts/ports.mjs'
import { action, mailLogin } from './accounts.mjs'
import { apply, newMerchant, openStore, outcome } from './merchantJourney.mjs'
import { changeStore, decide, platform, selectVersion } from './reviewJourney.mjs'
import { issue, join, openTeam, revoke } from './staffJourney.mjs'

const origins = {
  buyer: 'http://127.0.0.1:9101',
  merchant: 'http://127.0.0.1:9102',
  platform: 'http://127.0.0.1:9103',
}
const orders = 'orders@example.invalid'
const employee = 'employee@example.invalid'
const counts = { businessWrites: 0, orderReads: 0 }
let stage = 'init'
const input = createInterface({ input: process.stdin, crlfDelay: Infinity })
const replies = input[Symbol.asyncIterator]()

// The runner owns the two isolated mailboxes and service lifecycle. Never echo replies.
async function ask(cmd, params = {}) {
  process.stdout.write(JSON.stringify({ cmd, ...params }) + '\n')
  const { value } = JSON.parse((await replies.next()).value)
  if (cmd !== 'mail') assert.equal(value, true)
  return value
}
async function letter(email, purpose) {
  const box = purpose === 'STAFF' ? 'merchant' : 'identity'
  const token = await ask('mail', { email, box })
  assert.ok(typeof token === 'string' && token.length > 0)
  return { purpose, token }
}

function measure(page) {
  page.on('request', request => {
    if (!request.url().startsWith(gatewayOrigin + '/api/')) return
    if (request.method() === 'POST') counts.businessWrites++
    if (request.method() === 'GET' && request.url().startsWith(gatewayOrigin + '/api/buyer/orders')) {
      counts.orderReads++
    }
  })
}

async function http(page, name, method, path, perform, expected = 200) {
  stage = name
  const url = path.startsWith('/auth/') ? 'http://127.0.0.1:9081' + path : gatewayOrigin + '/api/' + path
  const [reply, result] = await Promise.all([
    page.waitForResponse(r => r.request().method() === method && r.url() === url),
    perform(),
  ])
  assert.equal(reply.status(), expected)
  counts[name] = reply.status()
  return result
}

async function detail(page, id) {
  await page.locator('[data-orders=detail] [data-order-id="' + id + '"]').waitFor()
  assert.equal(await page.locator('[data-shop]').count(), 2)
  for (const [shop, value] of [[1, 12000], [2, 7500]]) {
    const amount = page.locator('[data-shop="' + shop + '"] [data-subtotal="' + value + '"]')
    assert.equal((await amount.innerText()).replace(/\D/g, ''), String(value))
  }
  assert.equal((await page.locator('[data-total]').innerText()).replace(/\D/g, ''), '19500')
  counts.orderChecks = (counts.orderChecks ?? 0) + 1
}

async function buyer(page, prefix) {
  stage = prefix + 'Login'
  await page.goto(origins.buyer)
  await page.locator('select').selectOption('ja')
  await action(page, 'login').click()
  await mailLogin(page, orders, () => letter(orders, 'LOGIN'))
  await http(page, prefix + 'List', 'GET', 'buyer/orders', () => action(page, 'workspace').click())
  await page.locator('[data-orders=list] [data-total="19500"]').waitFor()
  const row = page.locator('[data-order]')
  assert.equal(await row.count(), 1)
  const id = await row.getAttribute('data-order')
  await http(page, prefix + 'Detail', 'GET', 'buyer/orders/' + id, () => row.click())
  await detail(page, id)
  return id
}

async function outage(page, id) {
  const path = 'buyer/orders/' + id
  stage = 'stopTrade'
  await ask('stop-trade')
  await http(page, 'unavailable', 'GET', path, () => action(page, 'refresh').click(), 503)
  await page.locator('[data-orders=unavailable]').waitFor()
  assert.equal(await page.locator('[data-order-id],[data-shop],[data-total],[data-subtotal]').count(), 0)
  stage = 'startTrade'
  await ask('start-trade')
  await http(page, 'retry', 'GET', path, () => action(page, 'retry').click())
  await detail(page, id)
}

async function stores(page, a, c) {
  await page.locator('[data-tab=stores]').click()
  await page.locator('.stores section[aria-busy=false]').waitFor()
  assert.equal(await page.locator('[data-store]').count(), 2)
  for (const [id, intent, version] of [[a, 'PAUSED', 2], [c, 'OPEN', 1]]) {
    const row = page.locator('[data-store="' + id + '"][data-relationship=OWNER]')
    await row.locator('[data-store-detail]').click()
    await row.locator('[data-store-intent=' + intent + '][data-store-version="' + version + '"]').waitFor()
  }
}

async function staffing(lab, owner, a, c) {
  // Keep VIEW via READER so a stale write must be refused with 403, not hidden with 404.
  const token = await http(owner, 'invite', 'POST', 'merchant/invitations',
    () => issue({ ...lab, mail: email => letter(email, 'STAFF') }, owner, a, 'OPERATOR', employee, [[a, 'READER']]))
  stage = 'employee'
  const staff = await newMerchant(lab, employee, 'en')
  measure(staff)
  await join(staff, token)
  counts.accept = 200 // join checks the actual POST response and employment generation.
  const row = staff.locator('[data-store="' + a + '"][data-relationship=STAFF]')
  const show = async () => {
    await staff.locator('[data-tab=stores]').click()
    await row.locator('[data-store-detail]').click()
    assert.equal(await staff.locator('[data-store]').count(), 1)
    assert.equal(await staff.locator('[data-store="' + c + '"]').count(), 0)
  }
  await show()
  await row.locator('[data-store-action=PAUSE]').waitFor()
  const path = 'merchant/shops/' + a + '/state'
  await http(staff, 'pause', 'POST', path, () => changeStore(staff, 'PAUSE'))
  await row.locator('[data-store-action=RESUME]').waitFor()

  stage = 'permissions'
  await openTeam(owner, a)
  const member = await owner.locator('button[data-member]').getAttribute('data-member')
  await owner.locator('button[data-member]').click()
  const op = owner.locator('[data-source]').filter({ hasText: 'OPERATOR' })
  const role = await op.getAttribute('data-source')
  assert.equal(await owner.locator('[data-source]').count(), 2)
  await http(owner, 'remove', 'POST', 'merchant/staff/' + member + '/remove', () => revoke(owner, member, role))
  await owner.locator('[data-source]').filter({ hasText: 'READER' }).waitFor()
  assert.equal(await owner.locator('[data-source]').count(), 1)
  await http(staff, 'staleResume', 'POST', path, () => changeStore(staff, 'RESUME'), 403)
  await row.locator('[data-store-error="403"]').waitFor()
  await row.locator('[data-store-intent=PAUSED][data-store-version="2"]').waitFor()
  assert.equal(await row.locator('[data-store-action]').count(), 0)
  await staff.reload({ waitUntil: 'commit' })
  await show()
  await row.locator('[data-store-intent=PAUSED][data-store-version="2"]').waitFor()
  assert.equal(await row.locator('[data-store-action]').count(), 0)
  await stores(owner, a, c)
}

async function run(browser) {
  assert.equal(gatewayOrigin, 'http://127.0.0.1:9080')
  const lab = { browser, origins, password: randomBytes(24).toString('base64url'),
    mail: email => letter(email, 'ACTIVATE') }
  const page = await browser.newPage()
  measure(page)
  page.setDefaultTimeout(15000)
  const id = await buyer(page, 'first')
  const nextCode = Date.now() + 61000 // Login.send enforces one request per account per minute.
  await outage(page, id)

  stage = 'owner'
  const owner = await newMerchant(lab, 'owner@example.invalid')
  measure(owner)
  await http(owner, 'apply', 'POST', 'merchant/applications', () => apply(owner, 1, 'DIGITAL', 'PROOF-V1'))
  stage = 'platform'
  const admin = await platform({ ...lab, mail: email => letter(email, 'INVITE') }, 'review@example.invalid')
  measure(admin)
  await action(admin, 'workspace').click()
  await selectVersion(admin, 1)
  await decide(admin, true, 200)
  counts.approve = 200
  await outcome(owner, 1, 'APPROVED')
  const open = async name => {
    const row = await http(owner, 'open' + name, 'POST', 'merchant/shops', () => openStore(owner, 'Sample ' + name))
    return row.getAttribute('data-store')
  }
  const a = await open('A')
  const c = await open('C')
  assert.notEqual(a, c)
  await staffing(lab, owner, a, c)

  stage = 'devices'
  await action(page, 'devices').click()
  await http(page, 'logout', 'POST', '/auth/buyer/logout', () => action(page, 'logout').click())
  await page.waitForURL(origins.buyer + '/signed-out')
  stage = 'restart'
  await ask('restart')
  for (const [area, tab] of [['platform', admin], ['merchant', owner]]) {
    await http(tab, area + 'Session', 'GET', area + '/status', () => tab.reload({ waitUntil: 'commit' }))
  }
  await admin.locator('[data-tab=businesses]').click()
  await admin.getByTestId('review-business').filter({ hasText: 'Sample Studio' }).click()
  await admin.getByTestId('review-archive').click()
  await admin.locator('[data-testid=review-detail][data-status=APPROVED][data-version="1"]').waitFor()
  await owner.locator('[data-testid=apply-status][data-status=APPROVED][data-version="1"]').waitFor()
  await stores(owner, a, c)
  if (Date.now() < nextCode) await delay(nextCode - Date.now())
  assert.equal(await buyer(page, 'second'), id)
  stage = 'totals'
  assert.equal(counts.orderReads, 6) // Two lists, two details, one outage, one manual retry.
  assert.equal(counts.businessWrites, 10) // Includes material upload and the rejected resume.
}

function failed(error) {
  // Playwright errors may contain field values, selectors, URLs and tokens.
  const line = String(error?.stack).match(/imageJourney\.mjs:(\d+):\d+/)?.[1] ?? '0'
  process.stderr.write('imageJourney ' + stage + ' line ' + line + '\n')
  process.exitCode = 1
}
process.on('unhandledRejection', failed)
try {
  const browser = await chromium.launch()
  try { await run(browser) } finally { await browser.close() }
  if (!process.exitCode) process.stdout.write(JSON.stringify({ cmd: 'done', counts }) + '\n')
} catch (error) {
  failed(error)
} finally {
  input.close()
}
