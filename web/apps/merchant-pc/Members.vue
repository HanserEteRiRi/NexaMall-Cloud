<script setup lang="ts">
import { computed, nextTick, onUnmounted, ref, shallowRef } from 'vue'
import { useI18n } from 'vue-i18n'
import { RefreshCw } from '@lucide/vue'
import type { BusinessApi } from '../../shared/business'
import type { Locale } from '../../shared/language'
import { failure, intent, read, statusOf } from '../../shared/requests'
import { relevant, type Shop, type Role } from './team'
import { memberCopy } from './memberCopy'
import { storeCopy } from './storeCopy'

type Member = { id: string, subject: string, generation: number }
type Change = { operation: 'leave', role?: never } | { operation: 'grant' | 'remove', role: Role }
const props = defineProps<{ api: BusinessApi, shop: Shop }>()
const { locale } = useI18n()
const lang = computed(() => locale.value as Locale)
const t = computed(() => memberCopy[lang.value])
const common = computed(() => storeCopy[lang.value])
const label = (action: string) => common.value[action as keyof typeof common.value] ?? action
const owner = computed(() => props.shop.relationship === 'OWNER')
const members = shallowRef<Member[]>([])
const member = shallowRef<Member>()
const page = ref(0)
const rolePage = ref(0)
const sources = shallowRef<Role[]>([])
const catalogue = shallowRef<Role[]>([])
const actions = computed(() => [...new Set(sources.value.flatMap(r => r.enabled ? r.actions : []))].sort())
const available = computed(() => catalogue.value.filter(r => relevant(r, props.shop) && r.enabled &&
  !sources.value.some(s => s.id === r.id)))
const problem = shallowRef<unknown>()
const readBusy = ref(false)
const sending = ref(false)
const busy = computed(() => readBusy.value || sending.value)
const missing = ref(false)
const command = intent(props.api)
const receipt = ref<Change['operation']>()
const writeProblem = shallowRef<unknown>()
const target = shallowRef<Change>()
const dialog = ref<HTMLDialogElement>()
let sequence = 0
onUnmounted(() => { ++sequence })

// Read the complete set for this store and employment before calculating the union.
// A later page can contain another grant for the same action.
async function load(id = member.value?.id, refreshList = true) {
  const request = ++sequence
  readBusy.value = true
  missing.value = false
  problem.value = undefined
  sources.value = []
  catalogue.value = []
  if (refreshList) members.value = []
  try {
    const base = '/shops/' + props.shop.id
    if (owner.value) {
      if (refreshList) {
        const rows = await read<Member[]>(props.api, '/staff/page/' + page.value)
        if (request !== sequence) return
        members.value = rows
      }
      member.value = members.value.find(row => row.id === id)
      if (!member.value) {
        missing.value = !!id
        return
      }
    }
    const path = base + (owner.value ? '/staff/' + id : '/sources') + '/page/'
    const rows = new Map<string, Role>()
    for (let n = 0; ; n++) {
      const batch = await read<Role[]>(props.api, path + n)
      if (request !== sequence) return
      for (const role of batch) {
        if (!relevant(role, props.shop) || rows.has(role.id) || (!owner.value && !role.enabled)) throw new Error()
        rows.set(role.id, role)
      }
      if (batch.length < 20) break
      if (n >= 9999) throw new Error()
    }
    if (owner.value) {
      const roles = await read<Role[]>(props.api, '/roles/page/' + rolePage.value)
      if (request !== sequence) return
      catalogue.value = roles
    }
    sources.value = [...rows.values()]
  } catch (error) {
    if (request === sequence) problem.value = error
  } finally {
    if (request === sequence) readBusy.value = false
  }
}

function select(row?: Member, index = page.value) {
  if (sending.value) return
  if (member.value?.id !== row?.id) command.clear()
  receipt.value = writeProblem.value = target.value = undefined
  page.value = index
  rolePage.value = 0
  member.value = row
  void load(row?.id, !row)
}

function browse(index: number) {
  rolePage.value = index
  void load(member.value?.id, false)
}

async function prepare(change: Change) {
  if (!owner.value || !member.value || busy.value || problem.value) return
  target.value = change
  await nextTick()
  dialog.value?.showModal()
}

async function commit() {
  if (!owner.value || !member.value || !target.value || busy.value || problem.value) return
  const { operation, role } = target.value
  const { id, generation } = member.value
  const request = sequence
  const body = role ? { shop: props.shop.id, role: role.id, version: role.version } : { generation }
  sending.value = true
  receipt.value = writeProblem.value = target.value = undefined
  dialog.value?.close()
  try {
    await command.send('/staff/' + id + '/' + operation, body)
    receipt.value = operation
    if (operation === 'leave') member.value = undefined
  } catch (error) {
    writeProblem.value = error
  } finally {
    if (sequence === request) await load()
    sending.value = false
  }
}
void load()
</script>

<template>
  <section class="surface fields" :aria-busy="busy">
    <div class="bar">
      <h2>{{ owner ? t.members : t.mine }}</h2>
      <button class="quiet" data-member-refresh :disabled="busy" @click="load()">
        <RefreshCw :size="15" />{{ common.refresh }}
      </button>
    </div>
    <p v-if="writeProblem" role="alert" class="error" :data-member-error="statusOf(writeProblem)">
      {{ failure(writeProblem, lang) }}
    </p>
    <p v-if="receipt" role="status" class="ack" :data-member-receipt="receipt">{{ t.result }}</p>
    <p v-if="problem" class="error" role="alert">{{ failure(problem, lang) }}</p>
    <p v-if="missing" class="error" role="alert">{{ t.missing }}</p>
    <div :class="{ split: owner }">
      <aside v-if="owner" class="fields">
        <button v-for="row in members" :key="row.id" class="member"
                :data-member="row.id" :data-subject="row.subject" :aria-pressed="member?.id === row.id"
                :disabled="sending" @click="select(row)">
          <span>{{ t.subject }} · {{ t.generation }} {{ row.generation }}</span>
          <code>{{ row.subject }}</code>
        </button>
        <p v-if="!members.length && !busy && !problem" class="muted">{{ page ? t.end : t.empty }}</p>
        <div v-if="page || members.length === 20" class="bar">
          <button class="quiet" :disabled="busy || !page" @click="select(undefined, page-1)">{{ common.previous }}</button>
          {{ page + 1 }}
          <button class="quiet" :disabled="busy || page >= 9999 || members.length < 20"
                  @click="select(undefined, page+1)">{{ common.next }}</button>
        </div>
      </aside>
      <p v-if="busy" class="muted" role="status">{{ sending ? common.sending : t.loading }}</p>
      <template v-else-if="!problem">
        <p v-if="owner && !member && members.length" class="muted">{{ t.select }}</p>
        <div v-else-if="member || !owner" class="fields">
          <div v-if="member" class="bar">
            <div>
              <h3>{{ t.sources }}</h3>
              <small class="muted">{{ t.employment }} · <code>{{ member.id }}</code></small>
            </div>
            <button class="quiet danger" data-leave @click="prepare({ operation: 'leave' })">{{ t.leave }}</button>
          </div>
          <div>
            <div v-if="actions.length" class="permissions">
              <span class="pill" v-for="action in actions" :key="action" :data-permission="action">{{ label(action) }}</span>
            </div>
            <strong v-else>{{ t.none }}</strong>
            <p class="muted">{{ t.union }}</p>
          </div>
          <article v-for="role in sources" :key="role.id" class="bar" :data-source="role.id" :data-version="role.version">
            <div>
              <strong><bdi>{{ role.name }}</bdi></strong> · v{{ role.version }}
              <small class="muted"> · {{ role.template ? t.template : role.shop ? t.exclusive : t.shared }}</small>
              <p v-if="role.enabled">{{ role.actions.map(label).join(' · ') }}</p>
              <p v-else class="error">{{ t.disabled }}</p>
            </div>
            <button v-if="owner" class="quiet danger" :data-remove="role.id"
                    @click="prepare({ operation: 'remove', role })">{{ t.remove }}</button>
          </article>
          <template v-if="owner">
            <h3>{{ t.available }}</h3>
            <p v-if="!available.length" class="muted">{{ t.noRoles }}</p>
            <article v-for="role in available" :key="role.id" class="bar">
              <div>
                <strong><bdi>{{ role.name }}</bdi></strong> · v{{ role.version }}
                <small class="muted"> · {{ role.template ? t.template : role.shop ? t.exclusive : t.shared }}</small>
                <p>{{ role.actions.map(label).join(' · ') }}</p>
              </div>
              <button class="quiet" :data-grant="role.id" @click="prepare({ operation: 'grant', role })">{{ t.grant }}</button>
            </article>
            <div v-if="rolePage || catalogue.length === 20" class="bar">
              <button class="quiet" :disabled="!rolePage" @click="browse(rolePage-1)">{{ common.previous }}</button>
              {{ rolePage + 1 }}
              <button class="quiet" :disabled="rolePage >= 9999 || catalogue.length < 20"
                      @click="browse(rolePage+1)">{{ common.next }}</button>
            </div>
          </template>
        </div>
      </template>
    </div>
    <dialog v-if="owner" ref="dialog" aria-labelledby="member-change">
      <template v-if="target && member">
        <h2 id="member-change">{{ t[target.operation] }}</h2>
        <div>
          <p>{{ common.merchant }} · <code>{{ shop.business }}</code></p>
          <p v-if="target.role">{{ common.store }} · <bdi>{{ shop.name }}</bdi> · <code>{{ shop.id }}</code></p>
          <p>{{ t.subject }} · <code>{{ member.subject }}</code></p>
          <p>{{ t.employment }} · <code>{{ member.id }}</code></p>
        </div>
        <p>{{ t[target.operation === 'leave' ? 'leaveNote' : target.operation === 'grant' ? 'grantNote' : 'removeNote'] }}</p>
        <div v-if="target.role">
          <strong><bdi>{{ target.role.name }}</bdi> · v{{ target.role.version }}</strong>
          <p>{{ target.role.enabled ? target.role.actions.map(label).join(' · ') : t.disabled }}</p>
          <code class="muted">{{ target.role.id }}</code>
        </div>
        <div class="bar">
          <button class="quiet" autofocus @click="dialog?.close()">{{ common.back }}</button>
          <button class="primary" :class="{ danger: target.operation !== 'grant' }" data-member-confirm
                  :disabled="busy" @click="commit">{{ t.confirm }}</button>
        </div>
      </template>
    </dialog>
  </section>
</template>

<style scoped>
.split { display: grid; grid-template-columns: minmax(230px, 1fr) minmax(0, 2fr); gap: 28px; align-items: start }
aside.fields { gap: 8px }
.member { display: grid; text-align: start; gap: 4px; border: 1px solid var(--border); border-radius: 12px;
  font-size: 14px; padding: 14px; color: inherit; background: white; overflow-wrap: anywhere }
.member:hover, .member[aria-pressed=true] { color: var(--brand); background: #f4f3ff; border-color: #9288f8 }
.permissions { display: flex; flex-wrap: wrap; gap: 6px; margin-bottom: 8px }
article { border-top: 1px solid var(--border); padding-top: 14px }
article > div { min-width: 0 }
article p { font-size: 14px; margin-top: 3px }
article + h3 { margin-top: 14px }
.ack { color: #056654 }
.quiet.danger { color: #a52739 }
.primary.danger { background: #a52739 }
@media (max-width: 800px) { .split { grid-template-columns: minmax(0, 1fr) } }
</style>
