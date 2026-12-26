<script setup lang="ts">
import { computed, nextTick, onUnmounted, ref, shallowRef } from 'vue'
import { useI18n } from 'vue-i18n'
import { RefreshCw } from '@lucide/vue'
import type { BusinessApi } from '../../shared/business'
import type { Locale } from '../../shared/language'
import { read, failure, intent, statusOf } from '../../shared/requests'
import type { Shop } from './team'
import { roleCopy } from './roleCopy'
import { storeCopy } from './storeCopy'
import { historyCopy } from './historyCopy'

type Grant = { shop: string, shopName: string, role: string, roleName: string, version: number, template: boolean }
type Invitation = {
  id: string, business: string, version: number, status: 'PENDING' | 'EXPIRED' | 'REVOKED' | 'ACCEPTED',
  recipient: string, expiresAt: string, canCancel: boolean, canResend: boolean, grants: Grant[]
}
type Action = 'resend' | 'cancel'
const { api, shop } = defineProps<{ api: BusinessApi, shop: Shop }>()
const { locale } = useI18n()
const lang = computed(() => locale.value as Locale)
const t = computed(() => historyCopy[lang.value])
const common = computed(() => storeCopy[lang.value])
const date = computed(() => new Intl.DateTimeFormat(lang.value, { dateStyle: 'medium', timeStyle: 'short' }))
const role = (g: Grant) => g.template && ['READER', 'OPERATOR', 'ADMIN'].includes(g.roleName)
  ? roleCopy[lang.value][g.roleName as 'READER' | 'OPERATOR' | 'ADMIN'] : g.roleName
const rows = shallowRef<Invitation[]>([])
const page = ref(0)
const busy = ref(false)
const problem = shallowRef<unknown>()
const command = intent(api)
const dialog = ref<HTMLDialogElement>()
const selected = shallowRef<{ row: Invitation, action: Action }>()
const receipt = ref<Action>()
let active = true
onUnmounted(() => { active = false })

async function refresh(index = page.value) {
  if (busy.value || !active) return
  busy.value = true
  receipt.value = problem.value = undefined
  page.value = index
  rows.value = []
  try {
    const list = await read<Invitation[]>(api, '/shops/' + shop.id + '/invitations/page/' + index)
    if (list.some(r => r.business !== shop.business || !r.grants.some(g => g.shop === shop.id) ||
      !/^.[*]{3}$/u.test(r.recipient) || !Number.isFinite(Date.parse(r.expiresAt)))) throw new Error()
    if (active) rows.value = list
  } catch (error) {
    problem.value = error
  } finally { busy.value = false }
}

function allowed(row: Invitation, action: Action) {
  return rows.value.includes(row) && (row.status === 'PENDING' || row.status === 'EXPIRED') &&
    (action === 'resend' ? row.canResend : row.canCancel)
}

async function review(row: Invitation, action: Action) {
  if (busy.value || !allowed(row, action)) return
  selected.value = { row, action }
  await nextTick()
  dialog.value?.showModal()
}

async function commit() {
  if (busy.value || !selected.value) return
  const { row, action } = selected.value
  selected.value = undefined
  dialog.value?.close()
  if (!allowed(row, action)) return
  busy.value = true
  receipt.value = problem.value = undefined
  let failed: unknown
  try {
    const result = await command.send<Pick<Invitation, 'id' | 'status' | 'version'>>(
      '/invitations/' + row.id + '/' + action, { version: row.version })
    if (result.id !== row.id || result.version !== row.version + 1 ||
      result.status !== (action === 'resend' ? 'PENDING' : 'REVOKED')) throw new Error()
  } catch (error) {
    failed = error
  } finally { busy.value = false }
  // Resending changes the expiry and moves the invitation back to the first page.
  await refresh(!failed && action === 'resend' ? 0 : page.value)
  if (failed) problem.value ??= failed
  else receipt.value = action
}

void refresh()
</script>

<template>
  <section class="surface fields history" :data-invite-history="shop.id" :aria-busy="busy">
    <div class="bar">
      <h2>{{ t.title }} · <bdi>{{ shop.name }}</bdi></h2>
      <button class="quiet" data-history-refresh :disabled="busy" @click="refresh()">
        <RefreshCw :size="15" aria-hidden="true" />{{ common.refresh }}
      </button>
    </div>
    <small>{{ common.merchant }} {{ shop.business }} · {{ common.store }} {{ shop.id }}</small>
    <p v-if="busy" class="muted" role="status">{{ t.loading }}</p>
    <p v-if="receipt" role="status" class="pill" :data-history-receipt="receipt">{{ t[receipt] }} · {{ t.receipt }}</p>
    <p v-if="problem" class="error" role="alert" :data-history-error="statusOf(problem)">
      {{ statusOf(problem) === 409 ? t.conflict : failure(problem, lang) }}
    </p>
    <p v-if="!busy && !problem && !rows.length" class="muted" data-history-empty>{{ t.empty }}</p>
    <article v-for="row in rows" :key="row.id" :data-history-row="row.id" :data-status="row.status" :data-version="row.version">
      <div>
        <strong><bdi>{{ row.recipient }}</bdi></strong>
        <span class="pill">{{ t[row.status] }}</span> V{{ row.version }}
        <small>{{ t.expires }} <time :datetime="row.expiresAt">{{ date.format(new Date(row.expiresAt)) }}</time></small>
        <details>
          <summary>{{ t.reference }}</summary>
          <code>{{ row.id }}</code>
          <small v-for="g in row.grants" :key="g.shop + g.role">{{ g.shopName }} · {{ g.shop }} / {{ role(g) }} · {{ g.role }}</small>
        </details>
      </div>
      <div>
        <p v-for="g in row.grants" :key="g.shop + g.role">
          <bdi>{{ g.shopName }}</bdi> · <bdi>{{ role(g) }}</bdi> <small>V{{ g.version }}</small>
        </p>
      </div>
      <div class="controls">
        <button v-if="allowed(row,'resend')" class="quiet" :data-invite-resend="row.id" :disabled="busy"
                @click="review(row,'resend')">{{ t.resend }}</button>
        <button v-if="allowed(row,'cancel')" class="quiet revoke" :data-invite-cancel="row.id" :disabled="busy"
                @click="review(row,'cancel')">{{ t.cancel }}</button>
      </div>
    </article>
    <div v-if="page || rows.length === 20" class="bar">
      <button class="quiet" data-history-prev :disabled="busy || !page" @click="refresh(page-1)">{{ common.previous }}</button>
      {{ common.page }} {{ page + 1 }}
      <button class="quiet" data-history-next :disabled="busy || rows.length !== 20" @click="refresh(page+1)">{{ common.next }}</button>
    </div>
    <dialog ref="dialog" :aria-label="selected && t[selected.action]" @cancel="selected = undefined">
      <template v-if="selected">
        <h2>{{ t[selected.action] }} · <bdi>{{ selected.row.recipient }}</bdi></h2>
        <small>{{ t.reference }} {{ selected.row.id }} · V{{ selected.row.version }}</small>
        <div v-for="g in selected.row.grants" :key="g.shop + g.role">
          <bdi>{{ g.shopName }}</bdi> · <bdi>{{ role(g) }}</bdi> V{{ g.version }}
          <small>{{ g.shop }} / {{ g.role }}</small>
        </div>
        <p>{{ selected.action === 'resend' ? t.resendNote : t.cancelNote }}</p>
        <div class="bar">
          <button class="quiet" autofocus data-history-back @click="dialog?.close(); selected = undefined">{{ common.back }}</button>
          <button class="primary" data-history-confirm :disabled="busy" @click="commit">{{ t[selected.action] }}</button>
        </div>
      </template>
    </dialog>
  </section>
</template>

<style scoped>
.history { grid-column: 1 / -1 }
article { display: grid; grid-template-columns: 1fr 1.3fr auto; align-items: center; gap: 14px; border-top: 1px solid var(--border); padding-top: 16px }
small, summary { color: var(--muted); font-size: 13px }
div > small { display: block }
summary { cursor: pointer; width: fit-content }
strong { margin-right: 8px }
[data-status=ACCEPTED] .pill { color: #176247; background: #def7ee }
:is([data-status=EXPIRED], [data-status=REVOKED]) .pill { color: var(--muted); background: #f1f2f6 }
.controls { display: flex; flex-wrap: wrap; gap: 8px }
.controls .revoke { color: #a52739 }
@media (max-width: 1050px) {
  article { grid-template-columns: minmax(0, 1fr) minmax(0, 1fr) }
  .controls { grid-column: 1 / -1 }
}
</style>
