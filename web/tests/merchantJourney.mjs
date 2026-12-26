import assert from 'node:assert/strict'
import { action, goLogin, register, signIn } from './accounts.mjs'

export async function newMerchant(lab, email, lang = 'zh-CN') {
  const context = await lab.browser.newContext({ viewport: { width: 1440, height: 900 } })
  context.setDefaultTimeout(12000)
  const page = await context.newPage()
  await page.goto(lab.origins.merchant)
  await page.locator('select').selectOption(lang)
  await action(page, 'join').click()
  await register(page, email, lab.password, () => lab.mail(email))
  await goLogin(page)
  await signIn(page, email, lab.password)
  await action(page, 'workspace').click()
  return page
}

export async function apply(page, version, category, proof, legalName = 'Sample Studio') {
  const form = key => page.getByTestId('apply-' + key)
  if (version === 1) await form('name').fill(legalName)
  await form('contact').fill('Sample Desk ' + version)
  await form(category).check()
  await form('proof').fill(proof)
  await form('submit').click()
  await outcome(page, version, 'PENDING')
}
export async function outcome(page, version, status) {
  if (status !== 'PENDING') await page.getByTestId('apply-refresh').click()
  await page.locator('[data-testid=apply-status][data-version="' + version + '"][data-status="' + status + '"]').waitFor()
}

export async function openStore(page, name) {
  await page.locator('[data-tab=stores]').click()
  await page.locator('#store-name').fill(name)
  await page.locator('input[name=store-category][value=DIGITAL]').check()
  await page.locator('[data-open-review]').click()
  await page.locator('[data-open-confirm]').click()
  const row = page.locator('[data-store][data-relationship=OWNER]').filter({ hasText: name })
  await row.waitFor()
  return row
}

export async function onboarding(lab, page, decide) {
  await apply(page, 1, 'DIGITAL', 'PROOF-V1')
  await page.locator('[data-tab=stores]').click()
  await page.locator('.stores section[aria-busy=false]').first().waitFor()
  assert.equal(await page.locator('#store-name').count(), 0)
  await page.locator('[data-tab=applications]').click()
  await outcome(page, 1, 'PENDING')
  await decide(false, 1)
  await outcome(page, 1, 'REJECTED')
  assert.match(await page.getByTestId('apply-reason').innerText(), /Revise proof/)
  await page.getByTestId('apply-notice-1').waitFor()
  await apply(page, 2, 'DIGITAL', 'PROOF-V2')
  await decide(true, 2)
  await outcome(page, 2, 'APPROVED')
  await page.getByTestId('apply-history-1').click()
  await page.getByTestId('apply-detail').getByText(/PROOF-V1/).first().waitFor()
  await page.getByTestId('apply-detail-back').click()
  lab.count('historical-proof', 1)
  const a = await openStore(page, 'Sample A')
  assert.equal(await page.locator('input[name=store-category][value=FOOD]').count(), 0)
  const c = await openStore(page, 'Sample C')
  assert.notEqual(await a.getAttribute('data-store'), await c.getAttribute('data-store'))
  assert.equal(await a.getAttribute('data-business'), await c.getAttribute('data-business'))
  await page.locator('[data-tab=applications]').click()
  await apply(page, 3, 'FOOD', 'PROOF-V3')
  await decide(true, 3)
  await outcome(page, 3, 'APPROVED')
  await page.getByTestId('apply-notice-3').waitFor()
}

export async function merchantJourney(lab) {
  const owner = await newMerchant(lab, 'owner@example.invalid')
  await onboarding(lab, owner, approved => lab.control(approved ? 'approve' : 'reject', 'decided'))
  await owner.context().close()
}
