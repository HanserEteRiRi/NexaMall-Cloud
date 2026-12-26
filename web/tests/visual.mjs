import { distinctGlyphs } from './glyphs.mjs'
import { mkdir } from 'node:fs/promises'
import assert from 'node:assert/strict'
import { expect } from '@playwright/test'

const output = new URL('../reports/views/', import.meta.url)
const sizes = [[1280, 800], [1440, 900], [1024, 768], [640, 400]]
const languages = ['zh-CN', 'ja', 'en']
export async function visual(browser, origins, count) {
  await mkdir(output, { recursive: true })
  // Fresh, signed-out context. No account, label, token or session in these screenshots.
  const context = await browser.newContext({ reducedMotion: 'reduce' })
  const page = await context.newPage()
  page.setDefaultTimeout(8000)
  let glyphs = 0
  let checks = 0
  let images = 0
  const errors = []
  page.on('pageerror', () => errors.push('page'))
  page.on('console', m => { if (m.type() === 'error') errors.push('console') })
  for (const [i, [area, origin]] of Object.entries(origins).entries()) {
    for (const lang of languages) {
      await page.goto(origin)
      await page.locator('select').selectOption(lang)
      for (const screen of ['entry', 'login']) {
        if (screen === 'login') {
          await page.setViewportSize({ width: 1280, height: 800 })
          await page.locator('[data-action=login]').click()
          await page.locator('input[name=email]').waitFor()
          await page.locator('input[name=password]').waitFor()
          await page.keyboard.press('Tab')
          assert.equal(await page.evaluate(() => document.activeElement.tagName), 'SELECT')
          await page.locator('h1').click()
          assert.ok(await page.locator('input[autocomplete=current-password]').getAttribute('name'))
          for (const name of ['email', 'password']) {
            await expect(page.locator('input[name=' + name + ']')).toHaveAccessibleName(/.+/)
          }
        }
        assert.equal(await page.locator('html').getAttribute('lang'), lang)
        if (lang !== 'en') {
          const sample = lang === 'zh-CN' ? '买账登录' : 'あかログ'
          assert.ok(await page.evaluate(distinctGlyphs, sample), 'Missing glyphs for ' + lang)
          glyphs++
        }
        for (const [width, height] of sizes) {
          await page.setViewportSize({ width, height })
          await page.evaluate(async () => {
            await document.fonts.ready
            window.scrollTo(0, 0)
          })
          const ok = await page.evaluate(() => {
            const items = document.querySelectorAll('h1, button, label, input, a, summary')
            return document.documentElement.scrollWidth <= innerWidth && Array.from(items).every(el => {
              if (!el.getClientRects().length) return true
              const box = el.getBoundingClientRect()
              return box.left >= 0 && box.right <= innerWidth + 1 && el.scrollWidth <= el.clientWidth + 2
            })
          })
          assert.ok(ok, 'Content out of bounds at ' + area + '/' + lang + '/' + screen + '/' + width)
          checks++
          if (width === 1280 && screen === 'login' && lang === languages[i] ||
              width === 1440 && screen === 'entry' && lang === languages[i]) {
            assert.equal(await page.locator('input').evaluateAll(nodes => nodes.some(node => node.value)), false)
            await page.screenshot({ path: 'reports/views/' + area + '-' + lang + '-' + screen + '.png',
              fullPage: true, animations: 'disabled' })
            images++
          }
        }
        if (screen === 'login') {
          await page.locator('button[type=submit]').click()
          await page.getByRole('alert').waitFor()
          const old = await page.getByRole('alert').innerText()
          await page.locator('select').selectOption(lang === 'en' ? 'ja' : 'en')
          assert.notEqual(await page.getByRole('alert').innerText(), old)
        }
      }
    }
  }
  assert.equal(errors.length, 0)
  assert.equal(glyphs, 12)
  count('glyphs', glyphs)
  count('layouts', checks)
  count('safe-images', images)
  await context.close()
}
