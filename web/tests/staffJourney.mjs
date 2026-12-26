import assert from 'node:assert/strict'
import { newMerchant, apply, openStore, outcome } from './merchantJourney.mjs'
import { changeStore } from './reviewJourney.mjs'
import { gatewayOrigin } from '../scripts/ports.mjs'

const by = (page, key) => page.getByTestId('team-' + key)
async function openTeam(page, shop) {
  await page.locator('[data-tab=team]').click()
  await by(page, 'select').selectOption(shop)
  await page.locator('[data-current-shop="' + shop + '"]').waitFor()
}
async function owner(lab, email, name, lang) {
  const page = await newMerchant(lab, email, lang)
  await apply(page, 1, 'DIGITAL', 'DEMO-STAFF', name)
  await lab.control('approve', 'decided')
  await outcome(page, 1, 'APPROVED')
  const a = await openStore(page, 'Sample A')
  return { page, id: await a.getAttribute('data-store'), business: await a.getAttribute('data-business') }
}

async function defineRoles(page) {
  await by(page, 'roles').click()
  async function save(name, version = 1, enabled = true) {
    if (enabled) await page.locator('[data-role-review]').click()
    await page.locator('[data-role-confirm]').click()
    const row = page.locator('[data-role-id][data-role-version="' + version + '"][data-role-enabled="' + enabled + '"]').filter({hasText:name})
    await row.waitFor()
    const id = await row.getAttribute('data-role-id')
    await page.locator('[data-role-current="' + id + '"][data-role-version="' + version + '"]').waitFor()
    return id
  }
  await page.locator('[data-role-copy=READER]').click()
  await page.locator('#role-name').fill('Observer')
  await page.locator('#role-scope').selectOption('shared')
  const observer = await save('Observer')
  await page.locator('[data-role-new]').click()
  await page.locator('#role-name').fill('Control')
  await page.locator('[name=role-action][value=PAUSE]').check()
  const control = await save('Control')
  await page.locator('[data-role-id="' + control + '"] [data-role-edit]').click()
  await page.locator('[name=role-action][value=RESUME]').check()
  assert.equal(await save('Control', 2), control)
  await page.locator('[data-role-copy=OPERATOR]').click()
  await page.locator('#role-name').fill('Spare')
  const spare = await save('Spare')
  await page.locator('[data-role-id="' + spare + '"] [data-role-disable]').click()
  assert.equal(await save('Spare', 2, false), spare)
  return { observer, control, spare }
}

async function issue(lab, page, shop, role, recipient) {
  await page.locator('[data-tab=invitations]').click()
  await page.locator('[data-invite-shop="' + shop + '"]').click()
  await page.locator('[data-invite-role="' + role + '"]').check()
  await page.locator('[data-invite-email]').fill(recipient)
  await page.locator('[data-invite-review]').click()
  await page.locator('[data-invite-confirm]').click()
  await page.locator('[data-invited]').waitFor()
  const letter = await lab.mail(recipient)
  assert.equal(letter.purpose, 'STAFF')
  return letter.token
}
async function join(page, token, status = 200, generation = 1) {
  await page.locator('[data-tab=invitations]').click()
  const code = page.locator('[data-invite-code]')
  await code.fill(token)
  const ack = page.waitForResponse(r => r.url().startsWith(gatewayOrigin + '/api/merchant/invitations/') &&
    r.url().endsWith('/accept') && r.request().method() === 'POST')
  await page.locator('[data-invite-accept]').click()
  assert.equal((await ack).status(), status)
  assert.equal(await code.inputValue(), '')
  await page.locator(status === 200 ? '[data-joined="' + generation + '"]' : '[data-accept-error="' + status + '"]').waitFor()
}
async function assign(page, role) {
  await page.locator('button[data-member]').click()
  await page.locator('[data-grant="' + role + '"]').click()
  await page.locator('[data-member-confirm]').click()
  await page.locator('[data-member-receipt=grant]').waitFor()
  await page.locator('[data-source="' + role + '"][data-version="2"]').waitFor()
}

async function dualAccess(lab, staff, principal, roles) {
  const {page} = staff
  await openTeam(page, principal.id)
  await page.locator('[data-source="' + roles.control + '"]').waitFor()
  assert.equal(await page.locator('[data-source]').count(), 2)
  assert.equal(await page.locator('[data-leave],[data-role-edit],[data-grant],[data-remove],[data-testid=team-roles]').count(), 0)
  await by(page,'select').selectOption(staff.id)
  await by(page,'roles').waitFor()
  assert.equal(await page.locator('[data-source]').count(),0)
  assert.equal(await page.locator('[data-current-business]').getAttribute('data-current-business'),staff.business)
  await page.locator('[data-tab=stores]').click()
  const row = page.locator('[data-store="' + principal.id + '"][data-relationship=STAFF]')
  await row.locator('[data-store-detail]').click()
  await row.locator('[data-store-version="1"]').waitFor()
  assert.equal(await row.locator('[data-store-action=CLOSE]').count(),0)
  for (const [action,version] of [['PAUSE',2],['RESUME',3]]) {
    await changeStore(page, action, principal.id)
    await row.locator('[data-store-version="' + version + '"]').waitFor()
  }
  const own = page.locator('[data-store="' + staff.id + '"][data-relationship=OWNER]')
  await own.locator('[data-store-detail]').click()
  await own.locator('[data-store-version="1"]').waitFor()
  lab.count('same-name-isolated',2)
}
export async function staffJourney(lab) {
  const principal = await owner(lab, 'principal@example.invalid','Team North','zh-CN')
  const recipient = 'employee@example.invalid'
  const staff = await owner(lab, recipient, 'Team South','ja')
  assert.notEqual(staff.business,principal.business)
  await openTeam(principal.page,principal.id)
  const roles = await defineRoles(principal.page)
  const token = await issue(lab,principal.page,principal.id,roles.observer,recipient)
  await join(staff.page,token)
  await openTeam(staff.page, principal.id)
  await staff.page.locator('[data-source="' + roles.observer + '"]').waitFor()
  assert.equal(await staff.page.locator('[data-source]').count(),1)
  await openTeam(principal.page,principal.id)
  await assign(principal.page,roles.control)
  await staff.page.locator('[data-tab=stores]').click()
  await dualAccess(lab,staff,principal,roles)
  await staff.page.context().close()
  await principal.page.context().close()
}
