<script setup lang="ts">
import { computed, nextTick, ref, shallowRef } from 'vue'
import { useI18n } from 'vue-i18n'
import { ClipboardCheck, Store, RefreshCw, ChevronRight, Files, History } from '@lucide/vue'
import type { BusinessApi } from '../../shared/business'
import { read, failure, statusOf } from '../../shared/requests'
import type { Locale } from '../../shared/language'
import '../../shared/desk.css'
import Pager from './Pager.vue'
import { useCopy, actions, command, dossier, validReason, type Policy, type Submission, type Shop, type Business, type Action } from './review'

const { api } = defineProps<{ api: BusinessApi }>()
const { locale } = useI18n()
const t = useCopy()
const write = command(api)
const busy = ref(false)
const denied = ref(false)
const ready = ref(false)
const error = shallowRef<unknown>()
const tab = ref<'applications' | 'businesses'>('applications')
const queue = shallowRef<Submission[]>([])
const businesses = shallowRef<Business[]>([])
const page = ref(0)
const detail = shallowRef<Awaited<ReturnType<typeof dossier>>>()
const app = computed(() => detail.value?.application)
const history = shallowRef<Submission[]>([])
const pastPage = ref(0)
const owner = shallowRef<Business>()
const shops = shallowRef<Shop[]>([])
const shopPage = ref(0)
const shop = shallowRef<Shop>()
const state = shallowRef<Policy>()
const mismatch = ref(false)
const reason = ref('')
const reasonField = ref<HTMLInputElement>()
const invalid = ref(false)
const action = ref<Action | ''>('')
const decision = ref<'APPROVED' | 'REJECTED'>()
const risk = ref(false)
const dialog = ref<HTMLDialogElement>()
const receipt = ref<'conflict' | 'updated'>()
const focus = ref<HTMLElement>()
const effects = ['publish','newOrders','pay','ship','history','refund','support'] as const
const impact = computed(() => action.value === 'FREEZE_RISK' ? t.value.riskEffect :
  action.value === 'FREEZE_BUSINESS' ? t.value.businessEffect :
    state.value?.intent === 'OPEN' ? t.value.restore : t.value.paused)

function category(key: string) {
  return Object.hasOwn(t.value, key) ? t.value[key as keyof typeof t.value] : key
}

function edit() {
  invalid.value = false
  receipt.value = undefined
  write.clear()
}
function reset() {
  edit()
  reason.value = ''
  action.value = ''
  decision.value = undefined
  mismatch.value = false
}
async function run(task: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = undefined
  try { await task() }
  catch (e) {
    if (statusOf(e) === 403 || statusOf(e) === 404) {
      denied.value = statusOf(e) === 403
      if (!denied.value) error.value = e
      ready.value = false
      detail.value = owner.value = shop.value = state.value = undefined
      history.value = queue.value = businesses.value = shops.value = []
      reset()
    } else error.value = e
  } finally { busy.value = false }
}
async function list(n: number) {
  if (tab.value === 'applications') queue.value = await read(api, '/applications/page/' + n)
  else businesses.value = await read(api, '/businesses/page/' + n)
  page.value = n
}
async function load(target = tab.value, n = 0) {
  tab.value = target
  denied.value = ready.value = false
  detail.value = owner.value = shop.value = state.value = undefined
  reset()
  if (!(await read<{ authorized: boolean }>(api, '/reviewer')).authorized) {
    denied.value = true
    return
  }
  await list(n)
  ready.value = true
}
async function readHistory(item: Pick<Submission, 'id' | 'applicant'>, n: number) {
  const rows = await read<Submission[]>(api, '/applications/' + item.id + '/history/page/' + n)
  if (rows.some(row => row.applicant !== item.applicant)) throw new Error('Unexpected applicant')
  return rows
}
async function past(item: Submission, n: number) {
  history.value = await readHistory(item, n)
  pastPage.value = n
}
async function inspect(item: Pick<Submission, 'id' | 'applicant' | 'version'>, n = 0, checking = false) {
  if (!checking) {
    reset()
    detail.value = undefined
  }
  // A late history read must not repaint a different applicant after a failed detail read.
  const [data, rows] = await Promise.all([dossier(api, item), readHistory(item, n)])
  if (checking && data.application.status !== app.value?.status) reset()
  history.value = rows
  pastPage.value = n
  detail.value = data
  await nextTick()
  focus.value?.focus()
}
async function stores(b: Business, n = 0, checking = false) {
  if (!checking) {
    reset()
    detail.value = undefined
    history.value = []
    shop.value = state.value = owner.value = undefined
  }
  const rows = await read<Shop[]>(api, '/businesses/' + b.business + '/shops/page/' + n)
  if (rows.some(row => row.business !== b.business)) throw new Error('Unexpected merchant')
  shops.value = rows
  owner.value = b
  shopPage.value = n
}
async function select(s: Shop, checking = false) {
  if (!checking) {
    reset()
    shop.value = state.value = undefined
  }
  const policy = await read<Policy>(api, '/shops/' + s.id + '/state')
  if (s.version !== policy.version || s.business !== owner.value?.business) {
    shop.value = state.value = undefined
    mismatch.value = true
    return
  }
  if (checking && state.value?.version !== policy.version) reset()
  shop.value = s
  state.value = policy
  await nextTick()
  focus.value?.focus()
}
async function reloadStore(b: Business, s: Shop, checking = false) {
  await stores(b, shopPage.value, checking)
  const row = shops.value.find(x => x.id === s.id)
  if (row) await select(row, checking)
  else {
    shop.value = state.value = undefined
    mismatch.value = true
  }
}
async function refresh() {
  const selected = app.value
  const b = owner.value
  const s = shop.value
  if (!ready.value) return load()
  await list(page.value)
  if (selected) await inspect(selected, pastPage.value, true)
  else if (b && s) await reloadStore(b,s,true)
  else if (b) await stores(b, shopPage.value)
}
function preview(choice?: 'APPROVED' | 'REJECTED') {
  if (busy.value) return
  invalid.value = !validReason(reason.value, choice === 'APPROVED')
  if (invalid.value) return reasonField.value?.focus()
  decision.value = choice
  risk.value = false
  dialog.value?.showModal()
}
async function submit() {
  if (!dialog.value?.open || (action.value === 'FREEZE_RISK' && !risk.value)) return
  dialog.value.close()
  const item = app.value
  const b = owner.value
  const s = shop.value
  const policy = state.value
  const note = reason.value
  let conflict: boolean
  if (item?.status === 'PENDING' && decision.value) {
    conflict = await write.execute('/applications/' + item.id + '/decision',
      { version: item.version, decision: decision.value, reason: note }, async () => {
        queue.value = queue.value.filter(row => row.id !== item.id)
        await inspect(item)
        await list(page.value)
      })
  } else if (s && b && policy && action.value && actions(policy).includes(action.value)) {
    conflict = await write.execute('/shops/' + s.id + '/state',
      { version: policy.version, action: action.value, reason: note }, () => reloadStore(b, s))
  } else return
  if (!mismatch.value) receipt.value = conflict ? 'conflict' : 'updated'
}
void run(() => load())
</script>

<template>
  <div class="desk review" :aria-busy="busy">
    <nav class="desk-tabs">
      <button data-tab="applications" :aria-current="tab === 'applications' ? 'page' : undefined" :disabled="busy" @click="run(() => load('applications'))">
        <ClipboardCheck :size="18"/>{{ t.applications }}
      </button>
      <button data-tab="businesses" :aria-current="tab === 'businesses' ? 'page' : undefined" :disabled="busy" @click="run(() => load('businesses'))">
        <Store :size="18"/>{{ t.businesses }}
      </button>
      <button class="refresh" data-testid="review-refresh" :disabled="busy" @click="run(refresh)">
        <RefreshCw :size="16"/>{{ busy ? t.loading : t.refresh }}
      </button>
    </nav>
    <p v-if="denied" class="surface" role="alert" data-testid="review-denied">{{ t.denied }}</p>
    <p v-if="error || mismatch" class="error banner" role="alert">
      {{ error ? failure(error, locale as Locale) : t.mismatch }}
      <button class="link" :disabled="busy" @click="run(refresh)">{{ t.retry }}</button>
    </p>
    <div v-if="ready" class="board">
      <aside class="surface">
        <h2>{{ tab === 'applications' ? t.applications : t.directory }}</h2>
        <template v-if="tab === 'applications'">
          <p v-if="!queue.length" class="muted">{{ page ? t.end : t.empty }}</p>
          <button v-for="row in queue" :key="row.id" class="row" :disabled="busy" :aria-pressed="row.applicant === app?.applicant"
            data-testid="review-item" :data-version="row.version" @click="run(() => inspect(row))">
            <span><bdi>{{ row.legalName }}</bdi><small>V{{ row.version }} · {{ t[row.purpose] }}</small>
              <small>{{ row.applicant }}</small></span><ChevronRight :size="17"/>
          </button>
        </template>
        <template v-else>
          <p v-if="!businesses.length" class="muted">{{ page ? t.end : t.noBusiness }}</p>
          <button v-for="b in businesses" :key="b.business" class="row" :disabled="busy" :aria-pressed="owner?.business === b.business"
            data-testid="review-business" @click="run(() => stores(b))">
            <span><bdi>{{ b.legalName }}</bdi><small>{{ b.business }}</small></span><ChevronRight :size="17"/>
          </button>
        </template>
        <Pager :busy="busy" :page="page" :size="tab === 'applications' ? queue.length : businesses.length" @change="run(() => load(tab, $event))"/>
      </aside>
      <section class="surface detail" ref="focus" tabindex="-1">
        <p v-if="receipt" role="status" class="banner" :data-testid="'review-' + receipt">{{ t[receipt] }}</p>
        <button v-if="app && detail && owner" class="link" :disabled="busy"
          @click="run(() => stores(owner!))">{{ owner.legalName }} · {{ t.directory }}</button>
        <div v-if="app && detail" class="split" data-testid="review-detail" :data-status="app.status" :data-version="app.version">
          <article class="fields">
            <div class="bar">
              <span class="pill">{{ t[app.purpose] }} · V{{ app.version }}</span>
              <strong :class="app.status">{{ t[app.status] }}</strong>
            </div>
            <h1><bdi>{{ app.legalName }}</bdi></h1>
            <p v-if="app.reason" class="banner">{{ t.reason }} · {{ app.reason }}</p>
            <dl>
              <dt>{{ t.categories }}</dt><dd>{{ detail.categories.map(category).join(' · ') }}</dd>
              <dt>{{ t.contact }}</dt><dd><bdi>{{ app.contact }}</bdi></dd>
              <dt>{{ t.submitted }}</dt><dd>{{ app.submittedAt }}</dd>
            </dl>
            <details><summary>{{ t.applicant }} · {{ t.application }}</summary>
              <code>{{ app.applicant }}</code><code>{{ app.id }}</code>
            </details>
            <h3><Files :size="18"/>{{ t.materials }}</h3>
            <code v-for="proof in detail.proofs" :key="proof.id" class="proof">{{ proof.content }}</code>
          </article>
          <aside class="fields">
            <form v-if="tab === 'applications' && app.status === 'PENDING'" @submit.prevent autocomplete="off">
              <fieldset :disabled="busy" class="fields">
                <h3>{{ t.decision }} · V{{ app.version }}</h3>
                <label>{{ t.note }}
                  <input ref="reasonField" v-model="reason" data-testid="review-reason" :aria-invalid="invalid" @input="edit">
                </label>
                <p v-if="invalid" class="error" role="alert">{{ t.invalid }}</p>
                <div class="bar">
                  <button type="button" class="quiet" data-testid="review-reject" @click="preview('REJECTED')">{{ t.reject }}</button>
                  <button type="button" class="primary" data-testid="review-approve" @click="preview('APPROVED')">{{ t.approve }}</button>
                </div>
              </fieldset>
            </form>
            <section>
              <h3><History :size="18"/>{{ t.history }}</h3>
              <button v-for="item in history" :key="item.id" class="row" :aria-pressed="app.id === item.id" :disabled="busy"
                :data-testid="'review-history-' + item.version" @click="run(() => inspect(item,pastPage))">
                <span>V{{ item.version }} · {{ t[item.status] }}<small>{{ t[item.purpose] }}</small>
                  <small v-if="item.reason">{{ item.reason }}</small></span><ChevronRight :size="16"/>
              </button>
              <Pager :busy="busy" :page="pastPage" :size="history.length" @change="run(() => past(app!, $event))"/>
            </section>
          </aside>
        </div>

        <article v-else-if="owner" class="fields">
          <header>
            <p class="muted">{{ t.merchant }}</p>
            <h2><bdi>{{ owner.legalName }}</bdi></h2>
            <code>{{ owner.business }}</code>
            <button class="quiet" data-testid="review-archive" :disabled="busy"
              @click="run(() => inspect({ id: owner!.application, version: owner!.version, applicant: owner!.applicant }))">
              <History :size="16"/>{{ t.history }}
            </button>
          </header>
          <p v-if="!shops.length" class="muted">{{ shopPage ? t.end : t.noShop }}</p>
          <div class="stores">
            <button v-for="s in shops" :key="s.id" class="row" :disabled="busy" :aria-pressed="shop?.id === s.id"
              data-testid="review-shop" @click="run(() => select(s))">
              <span><bdi>{{ s.name }}</bdi><small>{{ s.id }}</small></span>
            </button>
          </div>
          <Pager :page="shopPage" :size="shops.length" :busy="busy" @change="run(() => stores(owner!, $event))"/>
          <section v-if="state && shop" class="split store" data-testid="review-state" :data-intent="state.intent"
            :data-restriction="state.restriction" :data-version="state.version">
            <div class="fields">
              <div class="bar">
                <h2><bdi>{{ shop.name }}</bdi> · V{{ state.version }}</h2><span class="pill">{{ t[state.reason] }}</span>
              </div>
              <dl>
                <dt>{{ t.intent }}</dt><dd>{{ t[state.intent] }}</dd>
                <dt>{{ t.restriction }}</dt><dd>{{ t[state.restriction] }}</dd>
                <template v-if="shop.restrictionReason">
                  <dt>{{ t.restrictionReason }}</dt><dd>{{ shop.restrictionReason }}</dd>
                </template>
              </dl>
              <h3>{{ t.effects }}</h3>
              <div class="rules">
                <p v-for="key in effects" :key="key" :class="state[key] ? 'APPROVED' : 'REJECTED'">
                  {{ t[key === 'history' ? 'historyAccess' : key] }} · {{ state[key] ? t.allow : t.block }}
                </p>
              </div>
              <strong v-if="state.refundUnshipped" class="REJECTED">{{ t.warning }}</strong>
              <p class="muted">{{ t.boundary }}</p>
            </div>
            <form v-if="!state.closed" autocomplete="off" @submit.prevent="preview()">
              <fieldset class="fields" :disabled="busy">
                <label>{{ t.adjust }}
                  <select v-model="action" required data-testid="review-action" @change="edit">
                    <option disabled value="">{{ t.select }}</option>
                    <option v-for="choice in actions(state)" :key="choice" :value="choice">{{ t[choice] }}</option>
                  </select>
                </label>
                <label>{{ t.reason }}
                  <input ref="reasonField" v-model="reason" data-testid="review-reason" :aria-invalid="invalid" @input="edit">
                </label>
                <p v-if="invalid" class="error" role="alert">{{ t.invalid }}</p>
                <p v-if="action" class="muted">{{ impact }} {{ t.retained }}</p>
                <button type="submit" class="primary" data-testid="review-change">{{ t.review }}</button>
              </fieldset>
            </form>
          </section>
        </article>
        <div v-else class="placeholder muted">
          <Files v-if="tab === 'applications'" :size="40"/><Store v-else :size="40"/>
          {{ busy ? t.loading : tab === 'applications' ? (queue.length ? t.choose : t.empty) : (businesses.length ? t.selectBusiness : t.noBusiness) }}
        </div>
      </section>
    </div>
    <dialog ref="dialog" aria-labelledby="decision-title">
      <template v-if="decision && app && detail">
        <h2 id="decision-title">{{ decision === 'APPROVED' ? t.approve : t.reject }} · {{ t[app.purpose] }} · V{{ app.version }}</h2>
        <strong><bdi>{{ app.legalName }}</bdi> · {{ detail.categories.map(category).join(' / ') }}</strong>
        <p>{{ t.applicant }}<code>{{ app.applicant }}</code></p>
        <p>{{ t.application }}<code>{{ app.id }}</code></p>
      </template>
      <template v-else-if="action && state && owner && shop">
        <h2 id="decision-title">{{ t[action] }} · V{{ state.version }}</h2>
        <p>{{ t.merchant }} · <bdi>{{ owner.legalName }}</bdi><code>{{ owner.business }}</code></p>
        <p>{{ t.shop }} · <bdi>{{ shop.name }}</bdi><code>{{ shop.id }}</code></p>
        <p>{{ t.intent }} · {{ t[state.intent] }}<br>{{ t.restriction }} · {{ t[state.restriction] }}</p>
        <p class="banner">{{ impact }} {{ t.retained }} {{ t.boundary }}</p>
        <label v-if="action === 'FREEZE_RISK'" class="REJECTED">
          <input type="checkbox" data-testid="review-risk" v-model="risk"> {{ t.risk }}
        </label>
      </template>
      <p v-if="reason">{{ t.reason }} · {{ reason }}</p>
      <div class="bar">
        <button class="quiet" autofocus @click="dialog?.close()">{{ t.cancel }}</button>
        <button class="primary" data-testid="review-confirm" :disabled="busy || (action === 'FREEZE_RISK' && !risk)" @click="run(submit)">
          {{ t.confirm }}
        </button>
      </div>
    </dialog>
  </div>
</template>

<style scoped>
.refresh { margin-left: auto }
.board, .split { display: grid; grid-template-columns: minmax(235px, 1fr) minmax(0, 3.1fr); gap: 20px; align-items: start }
.split { grid-template-columns: minmax(0, 1.55fr) minmax(240px, 1fr); gap: clamp(20px, 2.2vw, 34px) }
.split > :last-child { border-left: 1px solid var(--border); padding-left: 22px }
.fields { align-content: start; grid-template-columns: minmax(0, 1fr) }
.store { border-top: 1px solid var(--border); padding-top: 22px }
.review .surface:first-child { padding: 18px }
h3 { display: flex; align-items: center; gap: 9px }
svg { flex: none }
h3 svg, .placeholder svg { color: var(--brand) }
h2 + .muted, .row:first-of-type { margin-top: 12px }
.row { display: flex; gap: 8px; align-items: center; justify-content: space-between; text-align: left; width: 100%; padding: 12px; background: transparent; border: 1px solid transparent; border-radius: 11px; font-weight: 600; min-width: 0 }
.row:hover { background: #f7f8ff }
.row[aria-pressed=true] { color: #4237ba; background: #f1efff; border-color: #d7d2fb }
.row span { min-width: 0 }
small, code { display: block; color: var(--muted); font-size: 13px; font-weight: 400; margin-top: 4px }
summary { color: var(--brand); font-size: 14px; cursor: pointer }
.proof { background: #f6f7fc; padding: 14px; white-space: pre-wrap; border-radius: 10px; color: #252749; max-height: 200px; overflow: auto }
.APPROVED { color: #07604d }
.REJECTED { color: #a12735 }
.banner { padding: 12px 14px; border-radius: 10px; background: #fff3dc; font-size: 14px; margin-bottom: 16px }
.banner[data-testid=review-updated] { background: #e4f8ee; color: #07604d }
dl { display: grid; grid-template-columns: 34% 1fr; gap: 10px; margin: 0; font-size: 14px }
dt { color: var(--muted) }
dd { margin: 0; min-width: 0 }
fieldset label { font-weight: 600; font-size: 14px }
input, select { margin-top: 7px; font-weight: 400 }
.review input[aria-invalid=true] { border-color: #b93442 }
.review .primary { width: fit-content }
.placeholder { display: grid; justify-items: center; align-content: center; gap: 15px; min-height: 240px; text-align: center }
.stores { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(205px,100%),1fr)); gap: 8px }
.stores .row { margin: 0; border-color: var(--border) }
.rules { display: flex; flex-wrap: wrap; gap: 8px; font-size: 13px }
.rules p { background: #ecfaf4; border-radius: 8px; padding: 5px 9px }
.rules .REJECTED { background: #fff0ed }
@media (max-width: 980px) {
  .split { grid-template-columns: minmax(0,1fr) }
  .split > :last-child { border: 0; border-top: 1px solid var(--border); padding: 20px 0 0 }
}
@media (max-width: 720px) { .board { grid-template-columns: minmax(0,1fr) } }
</style>
