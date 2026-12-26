<script setup lang="ts">
import { computed, nextTick, onUnmounted, ref, shallowRef } from 'vue'
import { useI18n } from 'vue-i18n'
import { ChevronDown, RefreshCw, Store } from '@lucide/vue'
import type { BusinessApi } from '../../shared/business'
import type { Locale } from '../../shared/language'
import { failure, intent, read, statusOf } from '../../shared/requests'
import type { Submission } from './apply'
import { storeCopy } from './storeCopy'

type Shop = { id: string, name: string, business: string, relationship: 'OWNER' | 'STAFF', actions: string[] }
type State = { version: number, intent: string, restriction: string, reason: string, closed: boolean, refundUnshipped: boolean }
type Action = 'PAUSE' | 'RESUME' | 'CLOSE'
const props = defineProps<{ api: BusinessApi }>()
const { locale } = useI18n()
const lang = computed(() => locale.value as Locale)
const copy = computed(() => storeCopy[lang.value])
const label = (key: string) => Object.hasOwn(copy.value, key) ? copy.value[key as keyof typeof copy.value] : key

const rows = ref<Shop[]>([])
const page = ref(0)
const busy = ref(false)
const listError = shallowRef<unknown>()
const selected = ref('')
const detail = ref<{ categories: string[], state: State }>()
const detailError = shallowRef<unknown>()
let active = true
let selection = 0
onUnmounted(() => { active = false; ++selection })

async function list(index: number) {
  resetChange()
  ++selection
  selected.value = ''
  detail.value = undefined
  rows.value = []
  page.value = index
  listError.value = undefined
  try {
    rows.value = await read<Shop[]>(props.api, '/shops/page/' + index)
  } catch (error) { listError.value = error }
}

async function inspect(row: Shop, reload = false) {
  if (!reload) resetChange()
  const request = ++selection
  detail.value = undefined
  detailError.value = undefined
  selected.value = !reload && selected.value === row.id ? '' : row.id
  if (!selected.value) return
  const path = '/shops/' + row.id
  try {
    const [current, state] = await Promise.all([
      read<Shop & { categories: string[] }>(props.api, path),
      read<State>(props.api, path + '/state'),
    ])
    if (selection !== request) return
    if (current.id !== row.id || current.business !== row.business) throw new Error()
    rows.value = rows.value.map(item => item.id === row.id ? current : item)
    detail.value = { categories: current.categories, state }
  } catch (error) {
    if (selection !== request) return
    if ([403, 404].includes(statusOf(error))) {
      resetChange()
      rows.value = rows.value.filter(item => item.id !== row.id)
      selected.value = ''
      listError.value = error
    } else detailError.value = error
  }
}

function recheck(row: Shop) {
  received.value = false
  changeError.value = undefined
  void inspect(row, true)
}

const change = intent(props.api)
const changeDialog = ref<HTMLDialogElement>()
const target = ref<{ row: Shop, state: State, action: Action }>()
const changeError = shallowRef<unknown>()
const received = ref(false)
const reason = ref('')
const acknowledged = ref(false)
const validReason = computed(() => reason.value.length > 0 && reason.value.length <= 200 &&
  reason.value.trim() === reason.value && !/[\p{Cc}\p{Cs}]/u.test(reason.value))

function resetChange() {
  change.clear()
  changeError.value = undefined
  received.value = false
  target.value = undefined
  reason.value = ''
}

function actions(row: Shop, state: State) {
  const options: Action[] = []
  if (state.closed !== false || state.reason === 'CLOSED' || !row.actions.includes('VIEW')) return options
  if (state.intent === 'OPEN' && row.actions.includes('PAUSE')) options.push('PAUSE')
  if (state.intent === 'PAUSED' && row.actions.includes('RESUME')) options.push('RESUME')
  if (row.relationship === 'OWNER' && row.actions.includes('CLOSE')) options.push('CLOSE')
  return options
}

async function prepare(row: Shop, action: Action) {
  if (busy.value || !detail.value || selected.value !== row.id) return
  const state = detail.value.state
  if (!actions(row, state).includes(action)) return
  if (target.value?.action !== action || target.value.state.version !== state.version) resetChange()
  target.value = { row, state, action }
  acknowledged.value = false
  await nextTick()
  if (selected.value === row.id && !busy.value) changeDialog.value?.showModal()
}

async function commit() {
  if (busy.value || !validReason.value || !target.value || !detail.value) return
  const { row, state, action } = target.value
  if (row.id !== selected.value || detail.value.state.version !== state.version ||
    !actions(row, state).includes(action) || (action === 'CLOSE' && !acknowledged.value)) return
  busy.value = true
  changeDialog.value?.close()
  changeError.value = undefined
  received.value = false
  try {
    await change.send('/shops/' + row.id + '/state', { action, version: state.version, reason: reason.value })
    reason.value = ''
    received.value = true
  } catch (error) {
    changeError.value = error
  } finally {
    // A receipt may be historical. Also recheck grants after conflicts or a lost reply.
    if (active) await inspect(row, true)
    busy.value = false
  }
}

const owner = ref('')
const authorized = ref<string[]>([])
const accessError = shallowRef<unknown>()
const name = ref('')
const codes = ref<string[]>([])
const invalidName = computed(() => !name.value || name.value.length > 60 || name.value.trim() !== name.value ||
  /[\p{Cc}\p{Cs}]/u.test(name.value))
const invalidCodes = computed(() => !codes.value.length || codes.value.length > 3 ||
  codes.value.some(code => !authorized.value.includes(code)))
const checked = ref(false)
const dialog = ref<HTMLDialogElement>()
const receipt = ref<{ id: string, name: string }>()
const writeError = shallowRef<unknown>()
const opening = intent(props.api)
const sending = ref(false)
function edited() {
  writeError.value = undefined
  receipt.value = undefined
  opening.clear()
}

async function access() {
  accessError.value = undefined
  owner.value = ''
  authorized.value = []
  try {
    const grants = await read<string[]>(props.api, '/entitlements')
    if (!active) return
    const history = await read<Submission[]>(props.api, '/applications/page/0')
    // Extensions carry the same legal name even when onboarding has left page one.
    const application = history.find(item => item.purpose === 'EXTEND' || item.status === 'APPROVED')
    if (!application) throw new Error()
    owner.value = application.legalName
    authorized.value = grants
    if (codes.value.some(code => !grants.includes(code))) {
      codes.value = []
      edited()
    }
  } catch (error) {
    if (statusOf(error) !== 403) accessError.value = error
  }
}

async function refresh(index: number, permissions = true) {
  if (busy.value) return
  busy.value = true
  await Promise.all([list(index), permissions && access()])
  busy.value = false
}

function review() {
  checked.value = true
  if (invalidName.value || invalidCodes.value || busy.value) return
  dialog.value?.showModal()
}

async function openShop() {
  if (invalidName.value || invalidCodes.value || busy.value || !owner.value) return
  sending.value = true
  busy.value = true
  dialog.value?.close()
  writeError.value = undefined
  try {
    receipt.value = await opening.send('/shops', { name: name.value, categories: [...codes.value].sort() })
    checked.value = false
    name.value = ''
    codes.value = []
    if (active) await list(0)
  } catch (error) {
    writeError.value = error
    if (active && statusOf(error) === 403) await access()
  } finally {
    sending.value = false
    busy.value = false
  }
}
void refresh(0)
</script>

<template>
  <div class="stores">
    <section class="surface" :aria-busy="busy">
      <div class="bar">
        <h1>{{ copy.stores }}</h1>
        <button class="quiet" :disabled="busy" @click="refresh(page)">
          <RefreshCw :size="15" />{{ copy.refresh }}
        </button>
      </div>
      <p v-if="listError" class="error notice" role="alert">{{ failure(listError, lang) }}</p>
      <div v-if="!rows.length && !listError" class="empty muted" role="status">
        <Store :size="32" />{{ busy ? copy.loading : page ? copy.end : copy.empty }}
      </div>
      <article v-for="row in rows" :key="row.id" :data-store="row.id"
               :data-business="row.business" :data-relationship="row.relationship">
        <div class="bar">
          <h2>{{ row.name }}</h2>
          <span class="pill">{{ copy[row.relationship] }}</span>
        </div>
        <dl class="muted">
          <dt>{{ copy.merchant }}</dt><dd><code>{{ row.business }}</code></dd>
          <dt>{{ copy.store }}</dt><dd><code>{{ row.id }}</code></dd>
          <dt>{{ copy.rights }}</dt><dd>{{ row.actions.map(label).join(' · ') }}</dd>
        </dl>
        <button v-if="row.actions.includes('VIEW')" class="link" data-store-detail :disabled="busy"
                :aria-expanded="selected === row.id" @click="inspect(row)">
          {{ selected === row.id ? copy.hide : copy.show }}<ChevronDown :size="16" />
        </button>
        <div v-if="selected === row.id" class="detail" aria-live="polite">
          <p v-if="detailError" class="error">{{ failure(detailError, lang) }}</p>
          <p v-if="changeError" role="alert" class="error" :data-store-error="statusOf(changeError)">
            {{ target?.action === 'CLOSE' && statusOf(changeError) === 409 ? copy.blocked : failure(changeError, lang) }}
          </p>
          <p v-if="received" role="status" class="muted">{{ copy.result }}</p>
          <dl v-if="detail" :data-store-state="detail.state.reason" :data-store-version="detail.state.version"
              :data-store-intent="detail.state.intent" :data-store-restriction="detail.state.restriction">
            <dt>{{ copy.categories }}</dt><dd>{{ detail.categories.map(label).join(' · ') }}</dd>
            <dt>{{ copy.intent }}</dt><dd>{{ label(detail.state.intent) }}</dd>
            <dt>{{ copy.restriction }}</dt><dd>{{ label(detail.state.restriction) }}</dd>
            <dt>{{ copy.version }}</dt><dd>{{ detail.state.version }}</dd>
          </dl>
          <p v-else-if="!detailError">{{ copy.loading }}</p>
          <strong v-if="detail?.state.closed || detail?.state.reason === 'CLOSED'">{{ copy.CLOSED }}</strong>
          <p v-else-if="detail?.state.refundUnshipped" class="error">{{ copy.riskNote }}</p>
          <div v-if="detail || detailError" class="controls">
            <button class="quiet" data-store-refresh :disabled="busy" @click="recheck(row)">
              <RefreshCw :size="15" />{{ copy.refresh }}
            </button>
            <button v-for="action in detail ? actions(row, detail.state) : []" :key="action"
                    :class="action === 'CLOSE' ? 'quiet danger' : 'primary'" :data-store-action="action"
                    :disabled="busy" @click="prepare(row, action)">{{ copy[action] }}</button>
          </div>
        </div>
      </article>
      <div v-if="page || rows.length === 20" class="bar pager">
        <button class="quiet" :disabled="busy || !page" @click="refresh(page - 1, false)">{{ copy.previous }}</button>
        {{ copy.page }} {{ page + 1 }}
        <button class="quiet" :disabled="busy || rows.length !== 20 || page >= 9999" @click="refresh(page + 1, false)">{{ copy.next }}</button>
      </div>
    </section>
    <aside class="surface fields">
      <h2>{{ copy.newStore }}</h2>
      <p v-if="writeError" class="error" role="alert">
        {{ failure(writeError, lang) }}
        <span v-if="!statusOf(writeError) || statusOf(writeError) >= 500">{{ copy.check }}</span>
      </p>
      <p v-if="receipt" class="receipt" role="status" :data-open-receipt="receipt.id">
        {{ copy.receipt }} · {{ receipt.name }}<br><code>{{ receipt.id }}</code>
      </p>
      <template v-if="accessError">
        <p class="error" role="alert">{{ failure(accessError, lang) }}</p>
        <button class="quiet" :disabled="busy" @click="refresh(page)">{{ copy.retry }}</button>
      </template>
      <form v-else-if="owner" class="fields" @submit.prevent="review">
        <p class="muted">{{ copy.merchant }} · <strong>{{ owner }}</strong></p>
        <div>
          <label for="store-name" class="bar">{{ copy.name }}<small class="muted">{{ name.length }}/60</small></label>
          <input id="store-name" v-model="name" autocomplete="off" maxlength="60" :disabled="busy"
                 :aria-invalid="checked && invalidName" @input="edited">
          <p v-if="checked && invalidName" role="alert" class="error">{{ copy.invalid }}</p>
        </div>
        <fieldset :disabled="busy">
          <legend>{{ copy.authorized }}</legend>
          <label v-for="code in authorized" :key="code" class="category">
            <input v-model="codes" type="checkbox" name="store-category" :value="code" @change="edited">
            {{ label(code) }}
          </label>
          <p v-if="checked && invalidCodes" role="alert" class="error">{{ copy.choose }}</p>
        </fieldset>
        <p class="muted">{{ copy.help }}</p>
        <button class="primary" data-open-review :disabled="busy">{{ sending ? copy.sending : copy.review }}</button>
      </form>
      <p v-else class="muted">{{ busy ? copy.loading : copy.noAccess }}</p>
    </aside>
    <dialog ref="dialog" aria-labelledby="store-review">
      <h2 id="store-review">{{ copy.review }}</h2>
      <p class="muted">{{ copy.destination }}</p>
      <dl>
        <dt>{{ copy.merchant }}</dt><dd>{{ owner }}</dd>
        <dt>{{ copy.name }}</dt><dd>{{ name }}</dd>
        <dt>{{ copy.categories }}</dt><dd>{{ codes.map(label).join(' · ') }}</dd>
      </dl>
      <div class="bar">
        <button autofocus class="quiet" @click="dialog?.close()">{{ copy.cancel }}</button>
        <button class="primary" data-open-confirm :disabled="busy" @click="openShop">{{ copy.confirm }}</button>
      </div>
    </dialog>
    <dialog ref="changeDialog" aria-labelledby="store-change" data-store-dialog>
      <template v-if="target">
        <h2 id="store-change">{{ copy[target.action] }} · {{ target.row.name }}</h2>
        <dl>
          <dt>{{ copy.merchant }}</dt><dd><code>{{ target.row.business }}</code></dd>
          <dt>{{ copy.store }}</dt><dd><code>{{ target.row.id }}</code></dd>
          <dt>{{ copy.intent }}</dt><dd>{{ label(target.state.intent) }}</dd>
          <dt>{{ copy.restriction }}</dt><dd>{{ label(target.state.restriction) }}</dd>
          <dt>{{ copy.version }}</dt><dd>{{ target.state.version }}</dd>
        </dl>
        <p>{{ target.action === 'CLOSE' ? copy.closeNote : target.action === 'PAUSE' ? copy.pauseNote : copy.resumeNote }}</p>
        <div>
          <label class="bar" for="store-reason">{{ copy.reason }}<small>{{ reason.length }}/200</small></label>
          <input id="store-reason" v-model="reason" autocomplete="off" required maxlength="200" autofocus
                 aria-describedby="reason-hint" :aria-invalid="!!reason && !validReason" @input="change.clear()">
          <p id="reason-hint" :class="reason && !validReason ? 'error' : 'muted'">{{ copy.reasonHint }}</p>
        </div>
        <label v-if="target.action === 'CLOSE'" class="error">
          <input type="checkbox" v-model="acknowledged" data-close-ack> {{ copy.acknowledge }}
        </label>
        <div class="bar">
          <button class="quiet" @click="changeDialog?.close()">{{ copy.back }}</button>
          <button class="primary" data-store-confirm :class="{ danger: target.action === 'CLOSE' }"
                  :disabled="busy || !validReason || (target.action === 'CLOSE' && !acknowledged)"
                  @click="commit">{{ copy[target.action] }}</button>
        </div>
      </template>
    </dialog>
  </div>
</template>

<style scoped>
.stores { display: grid; grid-template-columns: minmax(0, 1.7fr) minmax(310px, 1fr); align-items: start; gap: 24px }
article, .pager { margin-top: 22px; padding-top: 22px; border-top: 1px solid var(--border) }
article h2 { min-width: 0; max-width: 100% }
dl { margin: 14px 0; display: grid; grid-template-columns: auto minmax(0,1fr); gap: 6px 18px; align-items: baseline }
dt { color: var(--muted); font-size: 14px }
dd { margin: 0; color: #282c46 }
.link { font-size: 14px; font-weight: 600 }
.link[aria-expanded=true] svg { transform: rotate(180deg) }
.detail, .receipt { padding: 16px; border-radius: 12px; background: #f5f6fc; margin-top: 12px }
.detail dl, dialog dl { margin: 0 }
.detail p { margin-bottom: 10px }
.controls { display: flex; gap: 10px; flex-wrap: wrap; margin-top: 16px }
.controls .quiet.danger { margin-inline-start: auto; color: #a52739 }
dialog .primary.danger { background: #a52739 }
.receipt { margin: 0; color: #056654; background: #eaf8f4 }
.empty { display: grid; gap: 16px; justify-items: center; padding: 80px 8px }
.notice { margin-top: 20px }
label.bar { margin-bottom: 6px; font-weight: 550 }
.category { display: inline-flex; align-items: center; gap: 5px; cursor: pointer; margin: 4px 14px 4px 0 }
.category input { margin: 0 2px }
@media (max-width: 850px) { .stores { grid-template-columns: minmax(0, 1fr) } }
</style>
