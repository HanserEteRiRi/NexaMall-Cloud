<script setup lang="ts">
import { ArrowLeft, ChevronLeft, ChevronRight, CircleAlert, FlaskConical, ReceiptText, RefreshCw, Store } from '@lucide/vue'
import { computed, ref, shallowRef } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRoute } from 'vue-router'
import type { BusinessApi } from '../../shared/business'
import type { Locale } from '../../shared/language'
import { amount } from '../../shared/money'
import { orderCopy } from './orderCopy'
import { isOrderId, readOrder, readPage } from './orders'

const props = defineProps<{ api: BusinessApi }>()
const { locale } = useI18n()
const lang = computed(() => locale.value as Locale)
const copy = computed(() => orderCopy[lang.value])
function label(code: string) {
  const messages = copy.value
  return Object.hasOwn(messages, code) ? messages[code as keyof typeof messages] : code
}

const id = useRoute().params.id || undefined
const cursors = ref<string[]>([])
const page = shallowRef<ReturnType<typeof readPage>>()
const order = shallowRef<ReturnType<typeof readOrder>>()
type State = 'loading' | 'list' | 'detail' | 'empty' | 'missing' | 'denied' | 'limited' | 'unavailable'
const state = ref<State>('loading')

async function load() {
  page.value = undefined
  order.value = undefined
  state.value = 'loading'
  const before = cursors.value.at(-1)
  if (id !== undefined && !isOrderId(id)) {
    state.value = 'missing'
    return
  }
  try {
    const path = id ? '/' + id : before ? '/before/' + before : ''
    const response = await props.api('/orders' + path)
    if (response.status !== 200) {
      const errors: Record<number, State> = { 401: 'denied', 403: 'denied', 404: 'missing', 429: 'limited' }
      state.value = errors[response.status] ?? 'unavailable'
      return
    }
    const text = await response.text()
    if (id) {
      order.value = readOrder(text, id)
      state.value = 'detail'
    } else {
      page.value = readPage(text, before)
      state.value = page.value.items.length ? 'list' : 'empty'
    }
  } catch {
    state.value = 'unavailable'
  }
}

function move(forward: boolean) {
  if (forward && page.value?.next) cursors.value.push(page.value.next)
  else if (!forward && cursors.value.length) cursors.value.pop()
  else return
  void load()
}
void load()
</script>

<template>
  <section class="orders" :data-orders="state">
    <RouterLink v-if="id" class="return" to="/orders" data-action="back">
      <ArrowLeft :size="16" />{{ copy.back }}
    </RouterLink>
    <div class="headline">
      <h1>{{ id ? copy.detail : copy.list }}</h1>
      <span class="lab"><FlaskConical :size="15" />{{ copy.lab }}</span>
      <button v-if="page || order" class="control" data-action="refresh" @click="load">
        <RefreshCw :size="16" />{{ copy.refresh }}
      </button>
    </div>
    <div class="sheet" aria-live="polite" :aria-busy="state === 'loading'">
      <template v-if="order">
        <div class="summary" :data-order-id="order.id">
          <div>
            <span class="badge" :data-phase="order.phase">{{ label(order.phase) }}</span>
            <p>{{ copy.id }}</p>
            <code>{{ order.id }}</code>
          </div>
          <div class="grand">
            {{ copy.total }} · {{ order.currency }}
            <strong :data-total="order.total.toString()">{{ amount(order.total, order.currency, lang) }}</strong>
          </div>
        </div>
        <h2>{{ copy.shops }}</h2>
        <table>
          <thead><tr><th>{{ copy.shop }}</th><th>{{ copy.fulfillment }}</th><th>{{ copy.subtotal }}</th></tr></thead>
          <tbody>
            <tr v-for="shop in order.shops" :key="shop.shopId" :data-shop="shop.shopId">
              <th scope="row"><span class="store"><Store :size="18" />{{ shop.shopId }}</span></th>
              <td><span class="badge" :data-fulfillment="shop.fulfillment">{{ label(shop.fulfillment) }}</span></td>
              <td :data-subtotal="shop.total.toString()">{{ amount(shop.total, order.currency, lang) }}</td>
            </tr>
          </tbody>
        </table>
        <p class="note">{{ copy.note }}</p>
      </template>
      <template v-else-if="page?.items.length">
        <div class="grid heading"><span>{{ copy.id }}</span><span>{{ copy.phase }}</span><span>{{ copy.total }}</span></div>
        <RouterLink v-for="item in page.items" :key="item.id" class="grid row"
                    :data-order="item.id" :to="'/orders/' + item.id">
          <code>{{ item.id }}</code>
          <span class="badge" :data-phase="item.phase">{{ label(item.phase) }}</span>
          <strong :data-total="item.total.toString()">
            <small>{{ item.currency }}</small> {{ amount(item.total, item.currency, lang) }}
          </strong>
          <span class="view">{{ copy.view }}<ChevronRight :size="17" /></span>
        </RouterLink>
      </template>
      <div v-else-if="state === 'empty' || state === 'loading'" class="message" role="status">
        <ReceiptText :size="34" />{{ copy[state] }}
      </div>
      <div v-else class="message" role="alert">
        <CircleAlert :size="30" />{{ label(state) }}
        <button class="control" data-action="retry" @click="load"><RefreshCw :size="16" />{{ copy.retry }}</button>
      </div>
      <div v-if="page && (cursors.length || page.next)" class="pages">
        <button class="control" data-action="previous" :disabled="!cursors.length" @click="move(false)">
          <ChevronLeft :size="16" />{{ copy.previous }}
        </button>
        {{ copy.page.replace('{n}', String(cursors.length + 1)) }}
        <button class="control" data-action="next" :disabled="!page.next" @click="move(true)">
          {{ copy.next }}<ChevronRight :size="16" />
        </button>
      </div>
    </div>
  </section>
</template>

<style scoped>
.orders { width: min(100%, 1040px); margin-inline: auto; min-width: 0; overflow-wrap: anywhere; font-variant-numeric: tabular-nums; container-type: inline-size }
.headline, .return, .lab, .control, .pages, .store, .view, .badge { display: flex; align-items: center; gap: 7px }
.return { width: fit-content; margin-bottom: 18px; font-size: 14px }
.headline { gap: 16px; flex-wrap: wrap; margin-bottom: 22px }
h1 { font-size: 32px }
.lab, .pages, .note, .heading, thead { color: var(--muted); font-size: 14px }
.headline .control { margin-left: auto }
.control { background: white; border: 1px solid var(--border); border-radius: 10px; padding: 9px 14px; font-size: 14px; color: #392fbb; font-weight: 600 }
.control:hover:enabled { background: #f2f2ff; border-color: #bbb8fa }
.control:disabled { color: #878ba2; background: #f9faff; cursor: default }
.sheet { background: white; border: 1px solid var(--border); border-radius: 20px; overflow: hidden; box-shadow: 0 16px 34px -22px #252a6138 }
.grid { display: grid; grid-template-columns: minmax(0, 2fr) 1fr 1.22fr 118px; align-items: center; gap: 18px; padding: 16px 28px }
.grid > :nth-child(3) { text-align: end }
.heading, thead { font-weight: 600; background: #f9faff }
.row { color: inherit; border-top: 1px solid #ebeef6; min-height: 74px }
.row:hover, .row:focus-visible { background: #f6f6ff; text-decoration: none; outline-offset: -4px }
.view { color: var(--brand); font-size: 14px; font-weight: 600; justify-self: end }
code { font: 14px/1.55 Consolas, monospace; color: #383d5a; user-select: all }
small { font-size: 12px; color: var(--muted); margin-right: 5px; font-weight: 500 }
.pages { border-top: 1px solid #ebeef6; padding: 15px; justify-content: center; gap: 20px }
.summary { padding: 30px; display: flex; justify-content: space-between; flex-wrap: wrap; align-items: center; gap: 20px; color: #494f70; font-size: 14px; background: linear-gradient(110deg,#efeeff,#f2f6ff 65%,#e4f5fb) }
.summary p { margin: 16px 0 3px }
.grand { text-align: end }
.grand strong { display: block; font-size: clamp(28px,4cqi,40px); letter-spacing: -.03em; color: #191b46; margin-top: 5px }
h2 { padding: 24px 28px 16px; font-size: 20px }
table { width: 100%; table-layout: fixed; border-collapse: collapse }
th, td { padding: 16px 28px; text-align: start; border-bottom: 1px solid #ebeef6 }
thead th { font-weight: 500; padding-block: 12px }
tr > :last-child { text-align: end }
td:last-child { font-weight: 650; font-size: 18px }
.store { gap: 12px }
.store svg, .message > svg { color: var(--brand); flex-shrink: 0 }
.badge { width: fit-content; background: #eef0f7; color: #51566e; padding: 5px 11px; border-radius: 16px; font-size: 14px; font-weight: 600 }
[data-phase="PAID"], [data-fulfillment="READY"] { background: #d9f6ec; color: #046450 }
[data-phase="AWAITING_PAYMENT"], [data-fulfillment="REFUNDING"] { background: #fff0d3; color: #89500a }
[data-fulfillment="REFUNDED"] { background: #eeedff; color: #4236be }
.note { padding: 20px 28px; line-height: 1.6 }
.message { padding: 68px 20px; display: grid; justify-items: center; gap: 18px; text-align: center }
@container (max-width: 820px) {
  .heading { display: none }
  .row { grid-template-columns: 1fr 1fr; gap: 12px; padding: 18px }
  .row code { grid-column: 1 / -1 }
  .view { grid-column: 2; grid-row: 3 }
  .summary { padding: 22px }
  th, td { padding: 14px 12px }
}
@container (max-width: 570px) {
  .grand { text-align: start }
  .lab { order: 3; width: 100% }
  .pages { gap: 8px; padding-inline: 4px }
  .control { padding-inline: 8px }
  .store svg { display: none }
  td:last-child { font-size: 15px }
}
</style>
