import assert from 'node:assert/strict'
import { action, bind, field, finish, goLogin, signIn, submit } from './accounts.mjs'
import { apply, newMerchant, onboarding, outcome } from './merchantJourney.mjs'
import { inspectWorkspace, dialogFocus, businessPrivacy } from './businessVisual.mjs'
import { gatewayOrigin } from '../scripts/ports.mjs'

const test = (page, key) => page.getByTestId('review-' + key)
export async function platform(lab, email) {
  const context = await lab.browser.newContext({ viewport: { width: 1440, height: 900 } })
  context.setDefaultTimeout(12000)
  const page = await context.newPage()
  await page.goto(lab.origins.platform)
  await page.locator('select').selectOption('en')
  await action(page, 'join').click()
  const invite = await lab.mail(email)
  assert.equal(invite.purpose, 'INVITE')
  await field(page, 'token').fill(invite.token)
  await field(page, 'password').fill(lab.password)
  await submit(page)
  const next = await bind(page, email, lab.password)
  await goLogin(page)
  await signIn(page, email, lab.password, next)
  return page
}
async function invite(lab, admin, email) {
  const page = await admin.context().newPage()
  await page.goto(await action(admin, 'devices').getAttribute('href'))
  await page.locator('a[href$="/invite"]').click()
  await field(page, 'email').fill(email)
  await submit(page)
  await finish(page, 'invite')
  await page.close()
}

export async function selectVersion(page, version, name = 'Sample Studio') {
  await test(page, 'refresh').click()
  await page.locator('[data-testid=review-item][data-version="' + version + '"]').filter({ hasText: name }).click()
  await page.locator('[data-testid=review-detail][data-version="' + version + '"][data-status=PENDING]').waitFor()
}
export async function decide(page, approved, status) {
  if (!approved) await test(page, 'reason').fill('Revise proof')
  await test(page, approved ? 'approve' : 'reject').click()
  const response = page.waitForResponse(r => r.url().startsWith(gatewayOrigin + '/api/platform/applications/') &&
    r.url().endsWith('/decision') && r.request().method() === 'POST')
  await dialogFocus(page)
  await test(page, 'confirm').press('Enter')
  assert.equal((await response).status(), status)
  if (status === 409) await test(page, 'conflict').waitFor()
}

export async function changeStore(page, command, label = 'Sample A') {
  const row = page.locator('[data-store]').filter({ hasText: label })
  if (!await row.locator('[data-store-state]').count()) await row.locator('[data-store-detail]').click()
  await row.locator('[data-store-action="' + command + '"]').click()
  await page.locator('#store-reason').fill('Sample reason')
  if (command === 'CLOSE') await page.locator('[data-close-ack]').check()
  await page.locator('[data-store-confirm]').click()
}
async function restrictions(owner, admin, count) {
  await owner.locator('[data-tab=stores]').click()
  await owner.locator('#store-name').fill(' ')
  await owner.locator('[data-open-review]').press('Enter')
  await owner.locator('#store-name[aria-invalid=true]').waitFor()
  await inspectWorkspace(owner, 'merchant-validation', 'ja', count)
  await owner.locator('#store-name').fill('')
  await owner.locator('[data-tab=applications]').click()
  await owner.locator('[data-tab=stores]').click()
  const shop = owner.locator('[data-store]').filter({ hasText: 'Sample A' })
  await shop.waitFor()
  await inspectWorkspace(owner, 'merchant-stores', 'zh-CN', count)
  await changeStore(owner, 'PAUSE')
  await shop.locator('[data-store-state=PAUSED][data-store-version="2"]').waitFor()
  await admin.locator('[data-tab=businesses]').click()
  await test(admin, 'business').filter({ hasText: 'Sample Studio' }).click()
  await test(admin, 'shop').filter({ hasText: 'Sample A' }).click()
  await admin.locator('[data-testid=review-state][data-version="2"][data-intent=PAUSED]').waitFor()
  for (const [command, expected, version] of [
    ['FREEZE_BUSINESS', 'BUSINESS', 3], ['FREEZE_RISK', 'RISK', 4], ['UNFREEZE', 'NONE', 5],
  ]) {
    await test(admin, 'action').selectOption(command)
    const reason = command === 'FREEZE_RISK'
      ? '演练记录 · 确认暂停期间的经营限制。テスト店舗の審査中です。Verify the store before reopening. ' +
        'Store access remains restricted while the review team checks the submitted evidence.'
      : 'Sample ' + command
    await test(admin, 'reason').fill(reason)
    await test(admin, 'change').click()
    if (command === 'FREEZE_RISK') await test(admin, 'risk').check()
    await test(admin, 'confirm').click()
    await admin.locator('[data-testid=review-state][data-intent=PAUSED][data-restriction="' + expected +
      '"][data-version="' + version + '"]').waitFor()
    if (expected === 'RISK') {
      assert.ok((await test(admin,'state').innerText()).includes(reason))
      await inspectWorkspace(admin, 'platform-risk', 'en', count)
    }
    await shop.locator('[data-store-refresh]').click()
    await shop.locator('[data-store-restriction="' + expected + '"][data-store-version="' + version + '"]').waitFor()
  }
  await changeStore(owner, 'CLOSE')
  await owner.locator('[data-store-error="409"]').waitFor()
  await test(admin, 'shop').filter({ hasText: 'Sample C' }).click()
  await admin.locator('[data-testid=review-state][data-version="1"][data-intent=OPEN][data-restriction=NONE]').waitFor()
  count('settlement-unknown', 409)
  count('paused-after-unfreeze', 1)
}
export async function reviewJourney(lab) {
  const admin = await platform(lab, lab.email)
  const privacy = businessPrivacy(admin.context())
  const second = 'second-review@example.invalid'
  await invite(lab, admin, second)
  await lab.control('second-reviewer', 'assigned')
  const reviewer = await platform(lab, second)
  const ordinary = 'ordinary@example.invalid'
  await invite(lab, admin, ordinary)
  const basic = await platform(lab, ordinary)
  await action(basic, 'workspace').click()
  await test(basic, 'denied').waitFor()
  assert.equal(await test(basic, 'detail').count(), 0)
  await inspectWorkspace(basic, 'platform-denied', 'zh-CN', lab.count)
  lab.count('ordinary-denied', 1)
  await basic.context().close()
  for (const page of [admin, reviewer]) {
    await action(page, 'workspace').click()
    await test(page, 'refresh').waitFor()
  }
  const owner = await newMerchant(lab, 'owner@example.invalid')
  await onboarding(lab, owner, async (approved, version) => {
    await selectVersion(admin, version)
    if (version === 1) await selectVersion(reviewer, version)
    if (version === 2) await test(admin, 'history-1').waitFor()
    await decide(admin, approved, 200)
    if (version === 1) {
      await decide(reviewer, true, 409)
      await reviewer.locator('[data-testid=review-detail][data-status=REJECTED]').waitFor()
      lab.count('review-conflict', 409)
    }
  })
  await restrictions(owner, admin, lab.count)
  const twin = await newMerchant(lab, 'twin@example.invalid', 'ja')
  await apply(twin, 1, 'DIGITAL', 'SECOND-SAMPLE', 'Sample Twin')
  await admin.locator('[data-tab=applications]').click()
  await selectVersion(admin, 1, 'Sample Twin')
  await decide(admin, true, 200)
  await outcome(twin, 1, 'APPROVED')
  await twin.context().close()
  admin.on('response', r => {
    if (r.url().startsWith(gatewayOrigin + '/api/platform/') && r.status() >= 400) lab.count('archive-status', r.status())
  })
  await admin.reload({ waitUntil: 'commit' })
  await admin.locator('.review[aria-busy=false]').waitFor()
  assert.equal(await test(admin, 'item').count(), 0)
  await admin.locator('[data-tab=businesses]').click()
  await test(admin, 'business').filter({ hasText: 'Sample Studio' }).click()
  await test(admin, 'archive').click()
  await admin.locator('[data-testid=review-detail][data-status=APPROVED][data-version="2"]').waitFor()
  await test(admin, 'history-1').click()
  await admin.locator('[data-testid=review-detail][data-status=REJECTED][data-version="1"]').waitFor()
  assert.match(await test(admin, 'detail').innerText(), /PROOF-V1/)
  await test(admin, 'business').filter({ hasText: 'Sample Twin' }).click()
  await test(admin, 'archive').click()
  await admin.locator('[data-testid=review-detail][data-status=APPROVED][data-version="1"]').waitFor()
  assert.doesNotMatch(await test(admin, 'detail').innerText(), /PROOF-V1|Revise proof|Sample Studio/)
  assert.match(await test(admin, 'detail').innerText(), /SECOND-SAMPLE/)
  await privacy()
  lab.count('archive-switch', 2)
  for (const page of [owner, reviewer, admin]) await page.context().close()
}
