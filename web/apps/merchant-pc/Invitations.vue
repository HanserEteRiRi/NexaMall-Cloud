<script setup lang="ts">
import { computed, ref, shallowRef } from 'vue'
import { useI18n } from 'vue-i18n'
import type { Locale } from '../../shared/language'
import type { BusinessApi } from '../../shared/business'
import { read, intent, failure, statusOf } from '../../shared/requests'
import { relevant, type Shop, type Role } from './team'
import InvitationHistory from './InvitationHistory.vue'
import { acceptance, credential, messages, target, type Choice } from './invite'

const { api } = defineProps<{api: BusinessApi}>()
const { locale } = useI18n()
const lang = computed(() => locale.value as Locale)
const t = computed(() => messages[lang.value])
const label = (name: string) => Object.hasOwn(t.value, name) ? t.value[name as keyof typeof t.value] : name
const show = (role: Role) => role.template ? label(role.name) : role.name
const error = shallowRef<unknown>()
const busy = ref(false)
const issued = ref(false)
const email = ref('')
const stores = shallowRef<Shop[]>([])
const shop = shallowRef<Shop>()
const roles = shallowRef<Role[]>([])
// A refresh temporarily hides the selected shop. Keep the draft's scope even
// with no checked roles, and the last send intent while re-reading that scope.
const draftShop = shallowRef<Shop>()
const selected = shallowRef<Choice[]>([])
const serial = ref(0)
function has(r: Role) {
  return selected.value.some(c => c.shop.id === shop.value?.id && c.role.id === r.id)
}
function toggle(r: Role) {
  if (!shop.value) return
  edit()
  if (has(r)) selected.value = selected.value.filter(c => c.shop.id !== shop.value?.id || c.role.id !== r.id)
  else if (selected.value.length < 12) selected.value = [...selected.value, { shop: shop.value, role: r }]
}
function remove(item: Choice) {
  edit()
  selected.value = selected.value.filter(c => c !== item)
}
const shopPage = ref(0)
const rolePage = ref(0)
const more = ref(false)
const confirm = ref<HTMLDialogElement>()
const send = intent(api)
function edit() {
  issued.value = false
  error.value = undefined
  send.clear()
}
async function run(task: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = undefined
  try { await task() }
  catch (e) { error.value = e }
  finally { busy.value = false }
}
async function list(index = 0) {
  shop.value = undefined
  roles.value = stores.value = []
  shopPage.value = index
  more.value = false
  const page = await read<Shop[]>(api, '/shops/page/' + index)
  more.value = page.length === 20
  stores.value = page.filter(s => s.actions.includes('INVITE'))
}
async function choose(store: Shop, index = 0) {
  const prior = draftShop.value
  if (prior?.business !== store.business || prior.id !== store.id || prior.relationship !== store.relationship) edit()
  if (prior?.business !== store.business || prior.relationship !== store.relationship) {
    email.value = ''
    selected.value = []
    joined.value = 0
    invalid.value = false
    failed.value = undefined
    accept = acceptance(api)
    if (code.value) code.value.value = ''
  }
  draftShop.value = store
  shop.value = store
  roles.value = []
  rolePage.value = index
  const rows = await read<Role[]>(api, '/shops/' + store.id + '/roles/page/' + index)
  if (rows.some(r => !r.enabled || !relevant(r, store))) throw new Error()
  roles.value = rows
}
async function issue() {
  if (!shop.value || !selected.value.length || !confirm.value?.open) return
  confirm.value.close()
  try {
    await send.send('/invitations', { email: email.value, grants: selected.value.map(target) })
    email.value = ''
    selected.value = []
    issued.value = true
  } finally { ++serial.value }
}
const code = ref<HTMLInputElement>()
const joining = ref(false)
const failed = shallowRef<unknown>()
const invalid = ref(false)
const joined = ref(0)
let accept = acceptance(api)
async function join() {
  if (joining.value || busy.value || !code.value) return
  const text = code.value.value
  code.value.value = ''
  joined.value = 0
  failed.value = undefined
  invalid.value = !credential.test(text)
  if (invalid.value) return
  joining.value = true
  try {
    const accepted = await accept(text)
    edit()
    email.value = ''
    selected.value = []
    draftShop.value = undefined
    await run(() => list(0))
    joined.value = accepted.generation
  }
  catch (e) { failed.value = e }
  finally { joining.value = false }
}
void run(() => list())
</script>
<template>
  <div class="offers">
    <section class="surface">
      <div class="line"><h2>{{ t.title }}</h2>
        <button class="quiet" data-invite-refresh :disabled="busy || joining" @click="run(() => list(shopPage))">{{ t.retry }}</button>
      </div>
      <p v-if="error" role="alert" class="error" :data-invite-error="statusOf(error)">{{ failure(error,lang) }}</p>
      <p v-if="issued" role="status" data-invited class="pill">{{ t.sent }}</p>
      <p v-if="!stores.length && !busy && !error" class="muted" data-invite-empty>{{ t.empty }}</p>
      <form autocomplete="off" @submit.prevent="confirm?.showModal()">
        <fieldset :disabled="busy || joining">
          <legend v-if="stores.length">{{ t.store }}</legend>
          <button v-for="s in stores" :key="s.id" type="button" :data-invite-shop="s.id"
                  :aria-pressed="s.id===shop?.id" @click="run(() => choose(s))">
            <bdi>{{ s.name }}</bdi><small>{{ s.business }} · {{ s.id }}</small>
          </button>
          <div v-if="shopPage || more" class="line">
            <button type="button" class="quiet" :disabled="!shopPage" @click="run(() => list(shopPage-1))">{{ t.prev }}</button>
            <button type="button" class="quiet" :disabled="!more" @click="run(() => list(shopPage+1))">{{ t.next }}</button>
          </div>
          <template v-if="shop">
            <h3>{{ t.role }} · <bdi>{{ shop.name }}</bdi></h3>
            <label v-for="r in roles" :key="r.id">
              <input type="checkbox" :data-invite-role="r.id" :data-template="r.template ? r.name : undefined"
                     :checked="has(r)" :disabled="selected.length>=12 && !has(r)" @change="toggle(r)">
              <bdi>{{ show(r) }}</bdi> · V{{ r.version }} · {{ r.actions.map(label).join(' / ') }}
              <small>{{ r.id }}</small>
            </label>
            <div v-if="rolePage || roles.length===20" class="line">
              <button type="button" class="quiet" data-role-prev :disabled="!rolePage" @click="run(() => choose(shop!,rolePage-1))">{{ t.prev }}</button>
              <button type="button" class="quiet" data-role-next :disabled="roles.length!==20" @click="run(() => choose(shop!,rolePage+1))">{{ t.next }}</button>
            </div>
            <strong>{{ t.role }} · {{ selected.length }} / 12</strong>
            <button v-for="item in selected" :key="item.shop.id+item.role.id" type="button" class="quiet"
                    :aria-label="t.remove + ' ' + item.shop.name + ' ' + show(item.role)" @click="remove(item)">
              {{ item.shop.name }} · {{ show(item.role) }} V{{ item.role.version }} ×
            </button>
            <label>{{ t.address }}
              <input v-model="email" type="email" required maxlength="254" data-invite-email @input="edit">
            </label>
            <small>{{ t.hint }}</small>
            <button class="primary" :disabled="!selected.length" data-invite-review>{{ t.send }}</button>
          </template>
        </fieldset>
      </form>
    </section>
    <section class="surface">
      <h2>{{ t.join }}</h2><small>{{ t.explain }}</small>
      <form autocomplete="off" @submit.prevent="join">
        <label>{{ t.code }}
          <input ref="code" type="password" required autocomplete="off" data-invite-code :disabled="joining">
        </label>
        <button class="primary" :disabled="joining || busy" data-invite-accept>{{ t.accept }}</button>
      </form>
      <p v-if="invalid" class="error" role="alert">{{ t.invalid }}</p>
      <p v-if="failed" class="error" role="alert" :data-accept-error="statusOf(failed)">
        {{ statusOf(failed)===404 ? t.wrong : statusOf(failed)===409 ? t.conflict : failure(failed,lang) }}
      </p>
      <p v-if="joined" role="status" class="pill" :data-joined="joined">{{ t.success }} {{ joined }}</p>
    </section>
    <div v-if="shop" class="history">
      <InvitationHistory :key="shop.id+serial" :api="api" :shop="shop"/>
    </div>
    <dialog ref="confirm" :aria-label="t.confirm">
      <template v-if="shop && selected.length">
        <h2>{{ t.confirm }}</h2>
        <bdi>{{ email }}</bdi>
        <small>{{ shop.business }}</small>
        <div v-for="item in selected" :key="item.shop.id+item.role.id">
          <strong>{{ item.shop.name }} · {{ show(item.role) }} V{{ item.role.version }}</strong>
          <small>{{ item.shop.id }} / {{ item.role.id }}</small>
          {{ item.role.actions.map(label).join(' / ') }}
        </div>
        <div class="line">
          <button class="quiet" autofocus @click="confirm?.close()">{{ t.back }}</button>
          <button class="primary" :disabled="busy" data-invite-confirm @click="run(issue)">{{ t.confirm }}</button>
        </div>
      </template>
    </dialog>
  </div>
</template>
<style scoped>
.history { grid-column:1/-1; min-width:0 }
.offers { display:grid; grid-template-columns:minmax(0,1.6fr) minmax(260px,1fr); gap:20px; align-items:start }
section,form,fieldset { display:grid; gap:14px; min-width:0 }
.line { display:flex; align-items:center; justify-content:space-between; gap:10px }
small { display:block; color:var(--muted); font-size:13px }
button[aria-pressed] { background:#f7f8fc; color:inherit; text-align:left; border:1px solid var(--border); border-radius:12px; padding:12px }
button[aria-pressed=true] { background:#eeedff; border-color:var(--brand) }
@media(max-width:960px){.offers{grid-template-columns:minmax(0,1fr)}}
</style>
