<script setup lang="ts">
import { ArrowLeft, Bell, ChevronRight, FileText, FlaskConical, RefreshCw } from '@lucide/vue'
import { computed, nextTick, onBeforeUnmount, ref, shallowRef } from 'vue'
import { useI18n } from 'vue-i18n'
import type { BusinessApi } from '../../shared/business'
import type { Locale } from '../../shared/language'
import { failure, read, statusOf } from '../../shared/requests'
import { applicationWriter, dossier, problems, type Draft, type Notice, type Submission } from './apply'
import { applyCopy } from './applyCopy'

const props = defineProps<{ api: BusinessApi }>()
const { locale } = useI18n()
const lang = computed(() => locale.value as Locale)
const t = computed(() => applyCopy[lang.value])
function category(code: string) {
  return Object.hasOwn(t.value, code) ? t.value[code as keyof typeof t.value] : code
}
function date(raw: string) {
  const value = new Date(raw.replace(' ', 'T').replace(/([+-]\d\d)$/, '$1:00'))
  return Number.isNaN(value.getTime()) ? raw : value.toLocaleString(lang.value, { dateStyle: 'medium', timeStyle: 'short' })
}

const writer = applicationWriter(props.api)
const busy = ref(false)
const sending = ref(false)
const received = ref(false)
const ready = ref(false)
const error = shallowRef<unknown>()
const attempted = ref(false)
const selected = shallowRef<Awaited<ReturnType<typeof dossier>>>()
const current = shallowRef<Submission>()
const history = shallowRef<Submission[]>([])
const inbox = shallowRef<Notice[]>([])
const historyPage = ref(0)
const inboxPage = ref(0)
const catalog = ref<string[]>([])
const granted = ref<string[]>([])
const available = computed(() => catalog.value.filter(code => !granted.value.includes(code)))
const extend = computed(() => granted.value.length > 0)
const pending = computed(() => current.value?.status === 'PENDING')
const rejected = computed(() => current.value?.status === 'REJECTED')
const draft = ref<Draft>({ legalName: '', contact: '', categories: [], proof: '' })
const invalid = computed(() => problems(draft.value, available.value, extend.value))
const panel = ref<HTMLElement>()
let active = true
onBeforeUnmount(() => { active = false })

async function run(task: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = undefined
  try { await task() }
  catch (cause) { error.value = cause }
  finally { busy.value = false }
}

const submissions = (page: number) => read<Submission[]>(props.api, '/applications/page/' + page)
const notices = (page: number) => read<Notice[]>(props.api, '/notifications/page/' + page)
async function page(inHistory: boolean, number: number) {
  if (inHistory) {
    history.value = await submissions(number)
    historyPage.value = number
  } else {
    inbox.value = await notices(number)
    inboxPage.value = number
  }
}

async function load() {
  ready.value = false
  selected.value = undefined
  const [rows, messages, codes] = await Promise.all([submissions(0), notices(0), read<string[]>(props.api, '/categories')])
  // Only owners can have an approved application or request an extension.
  const latest = rows[0]
  const owner = latest?.status === 'APPROVED' || latest?.purpose === 'EXTEND'
  const authorized = owner ? await read<string[]>(props.api, '/entitlements') : []
  if (latest?.id !== current.value?.id || latest?.status !== current.value?.status || received.value) {
    const previous = latest?.status === 'REJECTED' ? await dossier(props.api, latest.id) : undefined
    const proof = previous?.proofs[0]
    draft.value = {
      legalName: latest?.legalName ?? '', contact: latest?.contact ?? '',
      categories: previous?.categories.filter(code => !authorized.includes(code)) ?? [],
      proof: proof?.content.slice('SYNTHETIC-'.length) ?? ''
    }
    writer.reset(proof)
    attempted.value = false
  }
  current.value = latest
  history.value = rows
  inbox.value = messages
  inboxPage.value = historyPage.value = 0
  catalog.value = codes
  granted.value = authorized
  ready.value = true
  received.value = false
}

async function inspect(id: string) {
  selected.value = await dossier(props.api, id)
  await nextTick()
  panel.value?.focus()
}

async function submit() {
  if (busy.value || pending.value || !ready.value) return
  attempted.value = true
  if (Object.values(invalid.value).some(Boolean)) {
    await nextTick()
    panel.value?.querySelector<HTMLElement>('[aria-invalid="true"]')?.focus()
    return
  }
  await run(async () => {
    sending.value = true
    try { await writer.send(draft.value, extend.value, () => active) }
    finally { sending.value = false }
    if (!active) return
    received.value = true
    await load()
  })
}
void run(load)
</script>

<template>
  <section class="applications" :aria-busy="busy">
    <div ref="panel" class="surface sheet" tabindex="-1">
      <header class="bar">
        <h2>{{ selected ? t.history : extend ? t.EXTEND : t.ONBOARD }}</h2>
        <button class="quiet" data-testid="apply-refresh" :disabled="busy" @click="run(load)">
          <RefreshCw :size="15" /> {{ t.refresh }}
        </button>
      </header>
      <div v-if="error" role="alert" class="error">
        {{ failure(error, lang) }}
        <p v-if="received">{{ t.sending }}</p>
        <p v-else-if="statusOf(error) === 409">{{ t.check }}</p>
        <button v-if="!ready" class="link" @click="run(load)">{{ t.retry }}</button>
      </div>
      <p v-if="!ready && busy" role="status">{{ t.loading }}</p>
      <div v-if="selected" data-testid="apply-detail">
        <button class="link" data-testid="apply-detail-back" :disabled="busy" @click="selected = undefined">
          <ArrowLeft :size="16" />{{ t.back }}
        </button>
        <h3>V{{ selected.application.version }} · {{ t[selected.application.purpose] }} · {{ t[selected.application.status] }}</h3>
        <dl>
          <template v-if="selected.application.reason">
            <dt>{{ t.reason }}</dt><dd>{{ selected.application.reason }}</dd>
          </template>
          <dt>{{ t.date }}</dt><dd>{{ date(selected.application.submittedAt) }}</dd>
          <dt>{{ t.legal }}</dt><dd>{{ selected.application.legalName }}</dd>
          <dt>{{ t.contact }}</dt><dd>{{ selected.application.contact }}</dd>
          <dt>{{ t.categories }}</dt><dd>{{ selected.categories.map(category).join(' · ') }}</dd>
          <dt>{{ t.proof }}</dt><dd><p v-for="item in selected.proofs" :key="item.id" class="proof">{{ item.content }}</p></dd>
        </dl>
      </div>
      <template v-else-if="ready">
        <div v-if="current" class="summary" :class="current.status" role="status" data-testid="apply-status"
          :data-version="current.version" :data-status="current.status">
          <strong>V{{ current.version }} · {{ t[current.purpose] }} · {{ t[current.status] }}</strong>
          <p v-if="pending">{{ t.pending }}</p>
          <template v-if="rejected">
            <p data-testid="apply-reason">{{ t.reason }} · {{ current.reason }}</p><p>{{ t.revise }}</p>
          </template>
          <p v-if="extend">{{ current.legalName }} · {{ t.granted }} · {{ granted.map(category).join(' / ') }}</p>
          <p v-if="extend">{{ t.open }}</p>
        </div>
        <p v-if="!available.length">{{ t.all }}</p>
        <form v-else-if="!pending" autocomplete="off" novalidate @submit.prevent="submit" @input="writer.edited">
          <p class="help"><FlaskConical :size="18" />{{ t.caution }}</p>
          <fieldset :disabled="busy" class="editor">
            <div class="pair" :class="{ single: extend }">
              <label v-if="!extend">{{ t.legal }}
                <input v-model="draft.legalName" required data-testid="apply-name" :aria-invalid="attempted && invalid.legalName">
                <small :class="{ over: draft.legalName.length > 100 }">{{ draft.legalName.length }} / 100</small>
                <span v-if="attempted && invalid.legalName" class="invalid" role="alert">{{ t.invalid }}</span>
              </label>
              <label>{{ t.contact }}
                <input v-model="draft.contact" required data-testid="apply-contact" :aria-invalid="attempted && invalid.contact">
                <small :class="{ over: draft.contact.length > 100 }">{{ draft.contact.length }} / 100</small>
                <span v-if="attempted && invalid.contact" class="invalid" role="alert">{{ t.invalid }}</span>
              </label>
            </div>
            <fieldset>
              <legend>{{ t.categories }}</legend>
              <div class="choices">
                <label v-for="code in available" :key="code">
                  <input v-model="draft.categories" type="checkbox" :value="code" :data-testid="'apply-' + code"
                    :aria-invalid="attempted && invalid.categories">{{ category(code) }}
                </label>
              </div>
              <span v-if="attempted && invalid.categories" class="invalid" role="alert">{{ t.select }}</span>
            </fieldset>
            <label>{{ t.proof }}
              <span class="reference"><span>SYNTHETIC-</span><input v-model="draft.proof" required data-testid="apply-proof"
                :aria-invalid="attempted && invalid.proof" placeholder="DOC-001" spellcheck="false"></span>
              <small>{{ t.proofHint }}</small>
              <small v-if="rejected">{{ t.one }}</small>
              <span v-if="attempted && invalid.proof" class="invalid" role="alert">{{ t.format }}</span>
            </label>
            <button type="submit" class="primary" data-testid="apply-submit">
              {{ sending ? t.submitting : rejected ? t.resubmit : t.submit }}<ChevronRight :size="18" />
            </button>
          </fieldset>
        </form>
      </template>
    </div>

    <aside v-if="ready" class="surface ledger">
      <section>
        <h3><Bell :size="18" />{{ t.inbox }}</h3>
        <p v-if="!inbox.length" class="muted">{{ t.quiet }}</p>
        <button v-for="notice in inbox" :key="notice.application" class="row" :disabled="busy"
          :data-testid="'apply-notice-' + notice.version" @click="run(() => inspect(notice.application))">
          <span>V{{ notice.version }} · {{ t[notice.decision] }}
            <small v-if="notice.reason">{{ notice.reason }}</small>
            <small>{{ date(notice.decidedAt) }}</small>
          </span><ChevronRight :size="16" />
        </button>
        <div v-if="inboxPage || inbox.length === 20" class="bar">
          <button class="link" :disabled="busy || !inboxPage" @click="run(() => page(false, inboxPage - 1))">{{ t.previous }}</button>
          {{ inboxPage + 1 }}
          <button class="link" :disabled="busy || inbox.length < 20 || inboxPage >= 9999" @click="run(() => page(false, inboxPage + 1))">{{ t.next }}</button>
        </div>
      </section>
      <section>
        <h3><FileText :size="18" />{{ t.history }}</h3>
        <p v-if="!history.length" class="muted">{{ t.empty }}</p>
        <button v-for="item in history" :key="item.id" class="row" :disabled="busy" :data-testid="'apply-history-' + item.version"
          @click="run(() => inspect(item.id))">
          <span>V{{ item.version }} · {{ t[item.purpose] }} · {{ t[item.status] }}<small>{{ date(item.submittedAt) }}</small></span>
          <ChevronRight :size="16" />
        </button>
        <div v-if="historyPage || history.length === 20" class="bar">
          <button class="link" :disabled="busy || !historyPage" @click="run(() => page(true, historyPage - 1))">{{ t.previous }}</button>
          {{ historyPage + 1 }}
          <button class="link" :disabled="busy || history.length < 20 || historyPage >= 9999" @click="run(() => page(true, historyPage + 1))">{{ t.next }}</button>
        </div>
      </section>
    </aside>
  </section>
</template>

<style scoped>
.applications { display: grid; grid-template-columns: minmax(0, 1.9fr) minmax(290px, 1fr); gap: 22px; align-items: start; line-height: 1.6; overflow-wrap: anywhere }
.sheet, .ledger { min-width: 0; padding: clamp(20px, 2.3vw, 32px) }
.sheet { display: grid; gap: 18px; grid-template-columns: minmax(0, 1fr) }
h2 { font-size: 23px }
h3, .help { display: flex; align-items: center; gap: 9px }
svg { flex: none }
h3 { font-size: 16px; margin: 0 0 12px }
.link + h3 { margin-top: 18px }
.ledger section + section { margin-top: 24px; padding-top: 24px; border-top: 1px solid var(--border) }
.ledger h3 svg { color: var(--brand) }
.row { display: flex; align-items: center; justify-content: space-between; width: 100%; background: transparent; border: 0; padding: 12px 0; text-align: left; font-size: 15px }
.row:hover { color: var(--brand) }
.row + .row { border-top: 1px dashed var(--border) }
.help, .ledger p, .summary, .invalid { font-size: 14px }
.help { color: var(--muted); margin-bottom: 20px }
.summary { background: #eeefff; color: #403ba0; padding: 14px 18px; border-radius: 12px }
.summary p { margin-top: 4px }
.APPROVED { background: #e6f8f1; color: #07604d }
.REJECTED { background: #fff4e5; color: #85390c }
fieldset { border: 0; padding: 0; margin: 0; min-width: 0 }
.editor { display: grid; gap: 20px }
.pair { display: grid; gap: 16px; grid-template-columns: repeat(2, minmax(0, 1fr)) }
.single { grid-template-columns: 1fr }
label, legend { display: block; font-size: 15px; font-weight: 600; padding: 0; min-width: 0 }
small, .invalid { display: block; margin-top: 4px; font-weight: 400; color: var(--muted); font-size: 13px }
.invalid, .over { color: #ac2c27 }
input:not([type=checkbox]), .choices label { padding: 10px 12px; border-radius: 9px; border: 1px solid #cdd0df; margin-top: 7px; font-weight: 400 }
input:not([type=checkbox]) { width: 100%; display: block; min-width: 0 }
input[aria-invalid=true]:not([type=checkbox]) { border-color: #b83431 }
.choices, .choices label, .reference { display: flex; gap: 9px; align-items: center }
.choices { flex-wrap: wrap }
.choices label { cursor: pointer; padding: 8px 16px }
.choices label:has(:checked) { color: #4238bc; background: #f1efff; border-color: var(--brand) }
input[type=checkbox] { margin: 0; width: 16px; height: 16px; accent-color: var(--brand) }
.reference span { font-family: monospace; padding-top: 7px; color: var(--muted) }
.applications .primary { width: fit-content; justify-self: end }
dl { display: grid; grid-template-columns: 32% 1fr; gap: 16px }
dt { color: var(--muted) }
dd { margin: 0; min-width: 0 }
.proof { white-space: pre-wrap; font-family: monospace }
@media (max-width: 870px) { .applications { grid-template-columns: minmax(0, 1fr) } }
@media (max-width: 580px) { .pair { grid-template-columns: 1fr } }
</style>
