<script setup lang="ts">
import { computed, ref, shallowRef } from 'vue'
import { useI18n } from 'vue-i18n'
import type { Locale } from '../../shared/language'
import type { BusinessApi } from '../../shared/business'
import { read, intent, failure, statusOf } from '../../shared/requests'
import { relevant, type Shop, type Role } from './team'
import { acceptance, credential, messages, target } from './invite'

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
const role = shallowRef<Role>()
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
  shop.value = role.value = undefined
  roles.value = stores.value = []
  shopPage.value = index
  more.value = false
  const page = await read<Shop[]>(api, '/shops/page/' + index)
  more.value = page.length === 20
  stores.value = page.filter(s => s.relationship === 'OWNER' && s.actions.includes('INVITE'))
}
async function choose(store: Shop, index = 0) {
  edit()
  shop.value = store
  role.value = undefined
  roles.value = []
  rolePage.value = index
  const rows = await read<Role[]>(api, '/shops/' + store.id + '/roles/page/' + index)
  if (rows.some(r => !r.enabled || !relevant(r, store))) throw new Error()
  roles.value = rows
}
async function issue() {
  if (!shop.value || !role.value || !confirm.value?.open) return
  confirm.value.close()
  const choice = {shop: shop.value, role: role.value}
  await send.send('/invitations', { email: email.value, grants: [target(choice)] })
  email.value = ''
  role.value = undefined
  issued.value = true
}
const code = ref<HTMLInputElement>()
const joining = ref(false)
const failed = shallowRef<unknown>()
const invalid = ref(false)
const joined = ref(0)
const accept = acceptance(api)
async function join() {
  if (joining.value || !code.value) return
  const text = code.value.value
  code.value.value = ''
  joined.value = 0
  failed.value = undefined
  invalid.value = !credential.test(text)
  if (invalid.value) return
  joining.value = true
  try { joined.value = (await accept(text)).generation }
  catch (e) { failed.value = e }
  finally { joining.value = false }
}
void run(() => list())
</script>
<template>
  <div class="offers">
    <section class="surface">
      <div class="line"><h2>{{ t.title }}</h2>
        <button class="quiet" data-invite-refresh :disabled="busy" @click="run(() => list(shopPage))">{{ t.retry }}</button>
      </div>
      <p v-if="error" role="alert" class="error" :data-invite-error="statusOf(error)">{{ failure(error,lang) }}</p>
      <p v-if="issued" role="status" data-invited class="pill">{{ t.sent }}</p>
      <p v-if="!stores.length && !busy && !error" class="muted" data-invite-empty>{{ t.empty }}</p>
      <form autocomplete="off" @submit.prevent="confirm?.showModal()">
        <fieldset :disabled="busy">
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
              <input type="radio" name="role" :data-invite-role="r.id" :checked="r.id===role?.id" @change="edit();role=r">
              <bdi>{{ show(r) }}</bdi> · V{{ r.version }} · {{ r.actions.map(label).join(' / ') }}
              <small>{{ r.id }}</small>
            </label>
            <div v-if="rolePage || roles.length===20" class="line">
              <button type="button" class="quiet" :disabled="!rolePage" @click="run(() => choose(shop!,rolePage-1))">{{ t.prev }}</button>
              <button type="button" class="quiet" :disabled="roles.length!==20" @click="run(() => choose(shop!,rolePage+1))">{{ t.next }}</button>
            </div>
            <label>{{ t.address }}
              <input v-model="email" type="email" required maxlength="254" data-invite-email @input="edit">
            </label>
            <small>{{ t.hint }}</small>
            <button class="primary" :disabled="!role" data-invite-review>{{ t.send }}</button>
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
        <button class="primary" :disabled="joining" data-invite-accept>{{ t.accept }}</button>
      </form>
      <p v-if="invalid" class="error" role="alert">{{ t.invalid }}</p>
      <p v-if="failed" class="error" role="alert" :data-accept-error="statusOf(failed)">
        {{ statusOf(failed)===404 ? t.wrong : statusOf(failed)===409 ? t.conflict : failure(failed,lang) }}
      </p>
      <p v-if="joined" role="status" class="pill" :data-joined="joined">{{ t.success }} {{ joined }}</p>
    </section>
    <dialog ref="confirm" :aria-label="t.confirm">
      <template v-if="shop && role">
        <h2>{{ t.confirm }}</h2>
        <bdi>{{ email }}</bdi>
        <p>{{ shop.name }} · {{ show(role) }} V{{ role.version }} · {{ role.actions.map(label).join(' / ') }}</p>
        <small>{{ shop.business }} / {{ shop.id }}</small>
        <div class="line">
          <button class="quiet" autofocus @click="confirm?.close()">{{ t.back }}</button>
          <button class="primary" :disabled="busy" data-invite-confirm @click="run(issue)">{{ t.confirm }}</button>
        </div>
      </template>
    </dialog>
  </div>
</template>
<style scoped>
.offers { display:grid; grid-template-columns:minmax(0,1.6fr) minmax(260px,1fr); gap:20px; align-items:start }
section,form,fieldset { display:grid; gap:14px; min-width:0 }
.line { display:flex; align-items:center; justify-content:space-between; gap:10px }
small { display:block; color:var(--muted); font-size:13px }
button[aria-pressed] { background:#f7f8fc; color:inherit; text-align:left; border:1px solid var(--border); border-radius:12px; padding:12px }
button[aria-pressed=true] { background:#eeedff; border-color:var(--brand) }
@media(max-width:960px){.offers{grid-template-columns:minmax(0,1fr)}}
</style>
