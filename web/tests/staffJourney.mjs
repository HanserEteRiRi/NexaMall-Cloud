import { action, goLogin, register, signIn } from './accounts.mjs'
import assert from 'node:assert/strict'
import { newMerchant, apply, openStore, outcome } from './merchantJourney.mjs'
import { changeStore } from './reviewJourney.mjs'
import { businessPrivacy } from './businessVisual.mjs'
import { gatewayOrigin } from '../scripts/ports.mjs'

const by = (page, key) => page.getByTestId('team-' + key)
export async function openTeam(page, shop) {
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

export async function issue(lab, page, shop, role, recipient, extra = []) {
  await page.locator('[data-tab=invitations]').click()
  for (const [store,id] of [[shop,role], ...extra]) {
    await page.locator('[data-invite-shop="' + store + '"]').click()
    await page.locator(/^[A-Z]+$/.test(id) ? '[data-template="' + id + '"]' : '[data-invite-role="' + id + '"]').check()
  }
  await page.locator('[data-invite-email]').fill(recipient)
  await page.locator('[data-invite-review]').click()
  await page.locator('[data-invite-confirm]').click()
  await page.locator('[data-invited]').waitFor()
  const letter = await lab.mail(recipient)
  assert.equal(letter.purpose, 'STAFF')
  return letter.token
}
export async function join(page, token, status = 200, generation = 1) {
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
  // Delay a real response without replacing the payload or authentication.
  const url = gatewayOrigin + '/api/merchant/shops/' + principal.id + '/sources/page/0'
  const delayed = Promise.withResolvers()
  const resume = Promise.withResolvers()
  await page.route(url,async route => {
    if (route.request().method() !== 'GET') return route.continue()
    const response = await route.fetch()
    delayed.resolve(response.status())
    await resume.promise
    await route.fulfill({ response })
  })
  await page.locator('[data-member-refresh]').click()
  assert.equal(await delayed.promise,200)
  assert.ok(await page.locator('[data-member-refresh]').isDisabled())
  assert.equal(await page.locator('[data-source]').count(),0)
  await by(page,'select').selectOption(staff.id)
  await by(page,'roles').waitFor()
  const late = page.waitForResponse(r => r.url() === url && r.request().method()==='GET')
  resume.resolve()
  assert.equal((await late).status(),200)
  await page.unroute(url)
  lab.count('late-sources',1)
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
  const privacy = [staff,principal].map(s => businessPrivacy(s.page.context()))
  const token = await issue(lab,principal.page,principal.id,roles.observer,recipient)
  await join(staff.page,token)
  await openTeam(staff.page, principal.id)
  await staff.page.locator('[data-source="' + roles.observer + '"]').waitFor()
  assert.equal(await staff.page.locator('[data-source]').count(),1)
  await openTeam(principal.page,principal.id)
  await assign(principal.page,roles.control)
  await staff.page.locator('[data-tab=stores]').click()
  await dualAccess(lab,staff,principal,roles)
  const member = await principal.page.locator('[data-member]').getAttribute('data-member')
  await lab.control('check-team','checked')
  await rerun(lab,principal,staff,roles,recipient,member)
  for (const check of privacy) await check()
  lab.count('invitation-privacy',2)
  await staff.page.context().close()
  await principal.page.context().close()
}
async function another(lab,email) {
  const context = await lab.browser.newContext({ viewport:{width:1280,height:820} })
  context.setDefaultTimeout(12000)
  const page = await context.newPage()
  await page.goto(lab.origins.merchant)
  await page.locator('select').selectOption('en')
  await action(page,'login').click()
  await signIn(page,email,lab.password)
  await action(page,'workspace').click()
  return page
}
async function buyerSession(lab, email, context) {
  const page = await context.newPage()
  await page.goto(lab.origins.buyer)
  await action(page,'join').click()
  await register(page,email,lab.password,() => lab.mail(email))
  await goLogin(page)
  await signIn(page,email,lab.password)
  return page
}
const history = (page, token) => page.locator('[data-history-row="' + token.slice(0,36) + '"]')
async function update(page, token, command, expected) {
  const row = history(page,token)
  await row.locator('[data-invite-' + command + ']').click()
  await page.locator('[data-history-confirm]').click()
  await page.locator('[data-history-receipt="' + command + '"]').waitFor()
  await page.locator('[data-history-row="' + token.slice(0,36) + '"][data-status="' + expected + '"][data-version="2"]').waitFor()
}
export async function revoke(page, member, role) {
  await page.locator('[data-member="' + member + '"]').click()
  await page.locator(role ? '[data-remove="' + role + '"]' : '[data-leave]').click()
  await page.locator('[data-member-confirm]').click()
  await page.locator('[data-member-receipt="' + (role ? 'remove' : 'leave') + '"]').waitFor()
}
async function rerun(lab,principal,staff,roles,recipient,member) {
  const a = principal.id
  const primary = principal.page
  const employee = staff.page
  const c = await (await openStore(primary,'Sample C')).getAttribute('data-store')
  const owner = await another(lab,'principal@example.invalid')
  const other = await another(lab,recipient)
  const buyer = await buyerSession(lab,recipient,other.context())
  const old = await issue(lab,owner,a,roles.observer,recipient,[[c,'ADMIN']])
  await owner.locator('[data-tab=stores]').click()
  await owner.locator('[data-tab=invitations]').click()
  await owner.locator('[data-invite-shop="' + c + '"]').click()
  await update(owner, old, 'resend','PENDING')
  const token = (await lab.mail(recipient)).token
  await join(employee, old,404)
  await join(primary, token,404)
  await join(employee, token)
  await join(other, token,409)
  lab.count('resend-old',404)
  lab.count('wrong-recipient',404)
  lab.count('accepted-twice',409)

  const newAddress = 'novice@example.invalid'
  lab.count('invite-step',1)
  const delegated = await issue(lab,employee,c,'READER',newAddress)
  assert.equal(await employee.locator('[data-invite-shop="' + a + '"],[data-template=ADMIN]').count(),0)
  const novice = await newMerchant(lab,newAddress,'en')
  await join(novice,delegated)
  await openTeam(novice,c)
  await novice.locator('[data-permission=VIEW]').waitFor()
  assert.equal(await novice.locator('[data-permission]').count(),1)
  lab.count('invite-step',2)
  const cancelled = await issue(lab,owner,c,'READER',newAddress)
  await update(owner,cancelled,'cancel','REVOKED')
  await join(novice,cancelled,409)
  lab.count('invite-step',3)
  const stale = await issue(lab,owner,a,roles.control,recipient)
  lab.count('invite-step',4)
  const delayed = await issue(lab,employee,c,'READER',newAddress)
  await openTeam(other,c)
  await other.locator('[data-permission=INVITE]').waitFor()
  await employee.locator('[data-tab=stores]').click()
  const row = employee.locator('[data-store="' + a + '"]')
  await row.locator('[data-store-detail]').click()
  await row.locator('[data-store-action=PAUSE]').waitFor()
  await openTeam(owner,a)
  await revoke(owner,member,roles.control)
  const result = employee.waitForResponse(r => r.url() === gatewayOrigin + '/api/merchant/shops/' + a + '/state' && r.request().method() === 'POST')
  await changeStore(employee,'PAUSE',a)
  assert.equal((await result).status(),403)
  await row.locator('[data-store-error="403"]').waitFor()
  await row.locator('[data-store-version="3"]').waitFor()
  assert.equal(await row.locator('[data-store-action]').count(),0)
  await join(employee,stale,409)
  await openTeam(employee,a)
  await employee.locator('[data-permission=VIEW]').waitFor()
  assert.equal(await employee.locator('[data-source]').count(),1)
  lab.count('stale-write',403)
  await revoke(owner,member)
  for (const page of [employee,other]) {
    await by(page,'refresh').click()
    await by(page,'removed').waitFor()
    assert.equal(await page.locator('[data-current-business],[data-source]').count(),0)
    await by(page,'select').selectOption(staff.id)
    await by(page,'roles').waitFor()
  }
  await join(novice,delayed,409)
  await openTeam(novice,c)
  await novice.locator('[data-permission=VIEW]').waitFor()
  const checked = buyer.waitForResponse(r => r.url() === gatewayOrigin + '/api/buyer/status' && r.request().method()==='GET')
  await action(buyer,'check').click()
  assert.equal((await checked).status(),200)
  lab.count('ended-devices',2)
  const changed = await issue(lab,owner,a,roles.control,newAddress)
  await openTeam(primary,a)
  await by(primary,'roles').click()
  await primary.locator('[data-role-id="' + roles.control + '"] [data-role-disable]').click()
  await primary.locator('[data-role-confirm]').click()
  await primary.locator('[data-role-current="' + roles.control + '"][data-role-enabled=false]').waitFor()
  await join(novice,changed,409)
  await owner.locator('[data-history-refresh]').click()
  await owner.locator('[data-invite-history][aria-busy=false]').waitFor()
  assert.equal(await history(owner,changed).locator('[data-invite-resend]').count(),0)
  await update(owner,changed,'cancel','REVOKED')
  lab.count('role-changed',409)
  const again = await issue(lab,owner,a,roles.observer,recipient)
  await join(employee,again,200,2)
  await openTeam(employee,a)
  await employee.locator('[data-permission=VIEW]').waitFor()
  assert.equal(await employee.locator('[data-permission]').count(),1)
  assert.equal(await by(employee,'select').locator('option[value="' + c + '"]').count(),0)
  lab.count('rehired-generation',2)
  for (const page of [owner,other,novice]) await page.context().close()
}
