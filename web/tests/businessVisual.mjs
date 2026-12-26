import assert from 'node:assert/strict'
import { mkdir } from 'node:fs/promises'
import { distinctGlyphs } from './glyphs.mjs'

const marker = /eyJ[A-Za-z0-9_-]{12,}\.|[a-f0-9-]{36}\.[a-zA-Z0-9_-]{43}|otpauth:|@example\.invalid|SYNTHETIC-|Bearer\s/i

export async function inspectWorkspace(page, view, lang, count) {
  const { width, height } = page.viewportSize()
  const language = page.locator('header select')
  const previous = await language.inputValue()
  let checked = 0
  for (const locale of ['zh-CN','ja','en']) {
    await language.selectOption(locale)
    assert.equal(await page.locator('html').getAttribute('lang'), locale)
    if (locale !== 'en') assert.ok(await page.evaluate(distinctGlyphs,locale === 'ja' ? 'かみせ' : '商户店'))
    for (const w of [1024, 1280, 1440]) {
      await page.setViewportSize({width:w,height:w === 1440 ? 900 : 800})
      const result = await page.evaluate(async source => {
        await document.fonts.ready
        window.scrollTo(0,0)
        const pattern = new RegExp(source,'i')
        if (pattern.test(document.body.innerText) || document.querySelector('input[type=password]')) return 1
        if (document.documentElement.scrollWidth > innerWidth + 1) return 2
        for (const el of document.querySelectorAll('.workspace :is(h1,h2,button,input,a,code)')) {
          if (!el.getClientRects().length) continue
          const rect = el.getBoundingClientRect()
          if (rect.left < -1 || rect.right > innerWidth+1 || (el.tagName==='BUTTON' && el.scrollWidth > el.clientWidth+3)) return 3
        }
        return 0
      },marker.source)
      if (result) {
        count('layout-' + view, w)
        count('layout-reason',result)
        throw new Error('Business layout failed')
      }
      if (locale === lang && w === 1440) {
        await mkdir('reports/business',{recursive:true})
        await page.screenshot({path:'reports/business/' + view + '.png',fullPage:true,animations:'disabled'})
      }
      checked++
    }
  }
  await language.selectOption(previous)
  await page.setViewportSize({width,height})
  count('views-' + view,checked)
}

export async function dialogFocus(page) {
  assert.ok(await page.evaluate(() => !!document.activeElement?.closest('dialog[open]')))
  await page.keyboard.press('Tab')
  assert.ok(await page.evaluate(() => !!document.activeElement?.closest('dialog[open]')))
}
export function businessPrivacy(context) {
  let errors = 0
  context.on('console', message => { if (marker.test(message.text())) errors++ })
  context.on('weberror', () => { errors++ })
  context.on('request', request => {
    const url = new URL(request.url())
    if (marker.test(request.url()) || (url.pathname.startsWith('/api/') && url.search)) errors++
  })
  return async () => {
    for (const page of context.pages()) {
      const cdp = await context.newCDPSession(page)
      try {
        const { entries } = await cdp.send('Page.getNavigationHistory')
        assert.ok(entries.every(e => !marker.test(e.url)))
      } finally { await cdp.detach() }
      assert.ok(await page.evaluate(source => {
        const data = [JSON.stringify(sessionStorage), JSON.stringify(localStorage), JSON.stringify(history.state),document.cookie]
        return !data.some(s => new RegExp(source,'i').test(s)) &&
          Array.from(document.querySelectorAll('input[type=password]')).every(input => !input.value)
      },marker.source))
    }
    assert.equal(errors,0)
  }
}
