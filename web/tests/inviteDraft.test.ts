// @vitest-environment jsdom
import { expect, it, onTestFinished, vi } from 'vitest'
import { createApp, nextTick } from 'vue'
import Invitations from '../apps/merchant-pc/Invitations.vue'
import { language } from '../shared/language'
import type { BusinessApi } from '../shared/business'

async function mount() {
  const writes: { key:string,body:object }[] = []
  const stores = ['a','b','c'].map(id => ({ id, business:id==='b'?'south':'north',
    name:'Same',relationship:id==='b'?'STAFF':'OWNER',actions:['VIEW','INVITE'] }))
  const api:BusinessApi = async (path,write) => {
    if (write) {
      writes.push(write)
      return Response.json({}, {status:writes.length===1 ? 503 : 200})
    }
    if (path==='/shops/page/0') return Response.json(stores)
    const id = path.split('/')[2]
    if (path.endsWith('/roles/page/0')) return Response.json(Array.from({length:20},(_,i) => ({
      id:id+'-'+i,name:'View',version:1,shop:id,template:false,enabled:true,actions:['VIEW'],
    })))
    return Response.json([])
  }
  const root = document.createElement('div')
  document.body.append(root)
  const app = createApp(Invitations,{api}).use(language('merchant','en').i18n)
  app.mount(root)
  onTestFinished(() => { app.unmount(); root.remove() })
  const dialog = root.querySelector('dialog')!
  dialog.showModal = () => { dialog.open=true }
  dialog.close = () => { dialog.open=false }
  const el = (q:string) => root.querySelector<HTMLInputElement>(q)!
  const click = (q:string) => el(q).click()
  async function idle() {
    await nextTick()
    await vi.waitFor(() => expect(el('[data-invite-refresh]').disabled).toBe(false))
  }
  const select = async (id:string) => { click('[data-invite-shop='+ id +']'); await idle() }
  const email = () => el('[data-invite-email]')
  const fill = () => {
    email().value='demo@example.invalid'
    email().dispatchEvent(new Event('input',{bubbles:true}))
  }
  const attempt = async () => {
    await nextTick()
    click('[data-invite-review]')
    await nextTick()
    expect(dialog.open).toBe(true)
    click('[data-invite-confirm]')
    await idle()
  }
  await idle()
  return {el,click,select,idle,fill,email,writes,attempt}
}

it.each(['empty','uncheck','refresh','selected'])('clears another business draft after %s',async mode => {
  const {select,email,fill,click,idle,el} = await mount()
  await select('a')
  fill()
  if (mode==='selected' || mode==='uncheck') click('[data-invite-role=a-0]')
  if (mode==='uncheck') click('[data-invite-role=a-0]')
  if (mode==='refresh') { click('[data-invite-refresh]'); await idle() }
  await select('b')
  expect(email().value).toBe('')
  expect(el('[data-invite-review]').disabled).toBe(true)
  await select('a')
  expect(email().value).toBe('')
  expect(el('[data-invite-role=a-0]').checked).toBe(false)
})

it('reuses the uncertain multi-store request across same-shop navigation and refresh',async () => {
  const {select,fill,click,attempt,writes,idle,email,el} = await mount()
  await select('a')
  fill()
  click('[data-invite-role=a-0]')
  await select('c')
  expect(email().value).toBe('demo@example.invalid')
  click('[data-invite-role=c-0]')
  await attempt()
  expect(el('[data-invite-error="503"]')).toBeTruthy()
  await select('c')
  click('[data-role-next]')
  await idle()
  click('[data-role-prev]')
  await idle()
  click('[data-invite-refresh]')
  await idle()
  await select('c')
  await attempt()
  expect(writes).toHaveLength(2)
  expect(writes[0]).toEqual(writes[1])
  expect(writes[0]?.body).toMatchObject({grants:[{shop:'a'},{shop:'c'}]})
})

it('starts a new intent after crossing shops and returning',async () => {
  const {select,fill,click,attempt,writes} = await mount()
  await select('a')
  fill()
  click('[data-invite-role=a-0]')
  await attempt()
  await select('c')
  await select('a')
  await attempt()
  expect(writes[0]?.body).toEqual(writes[1]?.body)
  expect(writes[0]?.key).not.toBe(writes[1]?.key)
})
