import { chromium } from '@playwright/test'
import { start } from '../scripts/serve.mjs'
import assert from 'node:assert/strict'

import { readdir, readFile } from 'node:fs/promises'

// Inspect the deployable assets, not the test-only fixtures or package sources.
const sensitive = /example\.invalid|BEGIN (?:RSA )?PRIVATE KEY|eyJ[\w-]+\.[\w-]+\.[\w-]+|NM_(?:BUYER|MERCHANT|PLATFORM)=|[a-f0-9-]{36}\.[a-z0-9_-]{43}/i
let checked = 0
for (const app of ['buyer-pc', 'merchant-pc', 'platform-pc', 'account']) {
  const dist = new URL('../apps/' + app + '/dist/', import.meta.url)
  for (const file of await readdir(dist, { recursive: true, withFileTypes: true })) {
    if (!file.isFile()) continue
    const content = await readFile(file.parentPath + '/' + file.name, 'utf8')
    assert(!sensitive.test(content), 'Sensitive marker in web build')
    checked++
  }
}
console.log('Static files checked', checked, 'markers 0')

const sites = await start()
try {
  const browser = await chromium.launch()
  try {
    for (const [area, origin] of Object.entries(sites.origins)) {
      const page = await browser.newPage()
      page.setDefaultTimeout(5000)
      const errors = []
      page.on('pageerror', () => errors.push('pageerror'))
      page.on('request', req => { if (new URL(req.url()).origin !== origin) errors.push('external') })
      await page.goto(origin + '/missing')
      await page.locator('[data-area="' + area + '"] select').selectOption('en')
      await page.getByRole('link', { name: 'Back to home' }).click()
      await page.waitForURL(origin + '/')
      await page.reload()
      await page.getByRole('heading').waitFor()
      assert.equal(await page.locator('html').getAttribute('lang'), 'en')
      await page.goBack()
      await page.getByText('Page not found').waitFor()
      await page.goForward()
      await page.waitForURL(origin + '/')
      await page.goto(origin + '/callback?error=access_denied')
      await page.getByText('Sign-in interrupted').waitFor()
      assert.equal(page.url(), origin + '/callback')
      assert.deepEqual(errors, [])
      await page.close()
    }
    console.log('Chromium', browser.version(), 'portals=3 refresh=3 history=3 unknown=3 interrupted=3')
  } finally { await browser.close() }
} finally { await sites.close() }
