<script setup lang="ts">
import { computed, nextTick, onUnmounted, ref, shallowRef } from 'vue'
import { useI18n } from 'vue-i18n'
import { Plus, RefreshCw } from '@lucide/vue'
import type { BusinessApi } from '../../shared/business'
import type { Locale } from '../../shared/language'
import { failure, intent, read, statusOf } from '../../shared/requests'
import { relevant, type Role, type Shop } from './team'
import { roleCopy } from './roleCopy'
import { storeCopy } from './storeCopy'

const props = defineProps<{ api: BusinessApi, shop: Shop }>()
const { locale } = useI18n()
const lang = computed(() => locale.value as Locale)
const t = computed(() => roleCopy[lang.value])
const common = computed(() => storeCopy[lang.value])
const actions = ['VIEW', 'PAUSE', 'RESUME', 'INVITE'] as const
const rights = (values: string[]) => actions.filter(a => values.includes(a)).map(a => common.value[a]).join(' · ')
function label(role: Role) {
  if (!role.template) return role.name
  const preset = (['READER', 'OPERATOR', 'ADMIN'] as const).find(key => key === role.name)
  return preset ? t.value[preset] : t.value.preset
}

const owner = computed(() => props.shop.relationship === 'OWNER')
const list = shallowRef<Role[]>([])
const visible = computed(() => list.value.filter(item => relevant(item, props.shop)))
const page = ref(0)
const busy = ref(false)
const loadError = shallowRef<unknown>()
const writeError = shallowRef<unknown>()
const receipt = shallowRef<Role>()
const current = computed(() => visible.value.find(row => row.id === receipt.value?.id))
const operation = intent(props.api)
const dialog = ref<HTMLDialogElement>()
const input = ref<HTMLInputElement>()
const source = shallowRef<Role>()
const mode = ref<'create' | 'copy' | 'edit' | 'disable'>('create')
const name = ref('')
const scope = ref<'shop' | 'shared'>('shop')
const selected = ref<string[]>(['VIEW'])
const checked = ref(false)
const invalid = computed(() => !name.value || name.value.length > 60 || name.value !== name.value.trim() ||
  /[\p{Cc}\p{Cs}]/u.test(name.value))
const unchanged = computed(() => mode.value === 'edit' && actions.every(a =>
  source.value?.actions.includes(a) === selected.value.includes(a)))
const impact = computed(() => {
  if (mode.value === 'edit' || mode.value === 'disable') return scope.value === 'shop' ? t.value.here : t.value.all
  return scope.value === 'shop' ? t.value.localHint : t.value.sharedHint
})

let mounted = true
onUnmounted(() => { mounted = false })

function changed() {
  operation.clear()
  writeError.value = undefined
  receipt.value = undefined
}

function reset() {
  changed()
  mode.value = 'create'
  name.value = ''
  checked.value = false
  source.value = undefined
  scope.value = 'shop'
  selected.value = ['VIEW']
}

async function load(index: number) {
  list.value = []
  page.value = index
  loadError.value = undefined
  try {
    list.value = await read<Role[]>(props.api, '/roles/page/' + index)
  } catch (error) {
    loadError.value = error
    if ([401, 403, 404].includes(statusOf(error))) reset()
  }
}
async function refresh(index: number) {
  if (!owner.value || busy.value) return
  busy.value = true
  await load(index)
  busy.value = false
}

async function start(action: typeof mode.value, row?: Role) {
  if (busy.value || !owner.value) return
  if (action === 'disable' && mode.value === action && row &&
      row.id === source.value?.id && row.version === source.value.version) {
    review()
    return
  }
  reset()
  mode.value = action
  source.value = row
  if (row) {
    selected.value = [...row.actions]
    if (!row.template) {
      name.value = row.name
      scope.value = row.shop ? 'shop' : 'shared'
    }
  }
  await nextTick()
  if (action === 'disable') review()
  else input.value?.focus()
}

function review() {
  checked.value = true
  if (busy.value || !owner.value || invalid.value || unchanged.value) return
  dialog.value?.showModal()
}

async function commit() {
  if (busy.value || !owner.value || invalid.value || unchanged.value || !checked.value) return
  const row = source.value
  const revise = row && !row.template
  const path = revise ? '/roles/' + row.id : '/roles'
  const grants = actions.filter(a => selected.value.includes(a))
  const body = revise
    ? { version: row.version, enabled: mode.value !== 'disable', actions: grants }
    : { name: name.value, ...(scope.value === 'shop' ? { shop: props.shop.id } : {}),
        ...(row ? { template: row.id } : { actions: grants }) }
  dialog.value?.close()
  busy.value = true
  writeError.value = undefined
  try {
    const result = await operation.send<Role>(path, body)
    reset()
    receipt.value = result
  } catch (error) {
    if ([401, 403, 404].includes(statusOf(error)) || (revise && statusOf(error) === 409)) reset()
    writeError.value = error
  } finally {
    // A replay can return a historical revision. Only label a fresh list result as current.
    if (mounted) await load(page.value)
    busy.value = false
  }
}

void refresh(0)
</script>

<template>
  <section v-if="owner" class="surface roles" :aria-busy="busy">
    <div class="bar">
      <h2>{{ t.title }}</h2>
      <div class="controls">
        <button class="quiet" data-role-refresh :disabled="busy" @click="refresh(page)">
          <RefreshCw :size="15" />{{ common.refresh }}
        </button>
        <button class="quiet" data-role-new :disabled="busy || !!loadError" @click="start('create')">
          <Plus :size="15" />{{ t.create }}
        </button>
      </div>
    </div>
    <p v-if="loadError" class="error" role="alert">{{ failure(loadError, lang) }}</p>
    <p v-if="writeError" class="error" role="alert" :data-role-error="statusOf(writeError)">
      {{ statusOf(writeError) === 409 && mode !== 'edit' && name ? t.taken : failure(writeError, lang) }}
    </p>
    <p v-if="current" class="verified" role="status" :data-role-current="current.id"
       :data-role-version="current.version" :data-role-enabled="current.enabled">
      <strong><bdi>{{ label(current) }}</bdi></strong> · {{ t.current }} {{ current.version }} ·
      {{ current.enabled ? t.enabled : t.disabled }} <span v-if="current.enabled">· {{ rights(current.actions) }}</span>
    </p>
    <p v-else-if="receipt" role="status" class="muted">{{ receipt.name }} · {{ t.pending }}</p>
    <div class="columns">
      <div>
        <p v-if="!visible.length && !loadError" class="muted" role="status">{{ busy ? t.loading : t.empty }}</p>
        <article v-for="role in visible" :key="role.id" class="bar" :data-role-id="role.id"
                 :data-role-version="role.version" :data-role-enabled="role.enabled">
          <div>
            <div class="controls">
              <h3><bdi>{{ label(role) }}</bdi></h3>
              <span v-if="role.template" class="pill">{{ t.preset }}</span>
              <span v-if="!role.enabled" class="pill off">{{ t.disabled }}</span>
              <small class="muted">{{ role.shop ? t.local : t.shared }} · {{ common.version }} {{ role.version }}</small>
            </div>
            <p v-if="role.enabled" class="muted">{{ rights(role.actions) }}</p>
          </div>
          <button v-if="role.template" class="quiet" :data-role-copy="role.name" :disabled="busy"
                  @click="start('copy', role)">{{ t.copy }}</button>
          <div v-else-if="role.enabled" class="controls">
            <button class="quiet" :disabled="busy" data-role-edit @click="start('edit', role)">{{ t.edit }}</button>
            <button class="quiet danger" :disabled="busy" data-role-disable @click="start('disable', role)">{{ t.disable }}</button>
          </div>
        </article>
        <div v-if="page || list.length === 20" class="bar pager">
          <button class="quiet" :disabled="busy || !page" data-role-prev @click="refresh(page - 1)">{{ common.previous }}</button>
          {{ common.page }} {{ page + 1 }}
          <button class="quiet" :disabled="busy || list.length !== 20 || page >= 9999" data-role-next
                  @click="refresh(page + 1)">{{ common.next }}</button>
        </div>
      </div>
      <form v-if="!loadError" @submit.prevent="review">
        <fieldset class="fields" :disabled="busy">
          <h3>{{ t[mode] }}<span v-if="source"> · <bdi>{{ label(source) }}</bdi> · {{ common.version }} {{ source.version }}</span></h3>
          <template v-if="mode === 'create' || mode === 'copy'">
            <div>
              <label for="role-name" class="bar">{{ t.name }}<small>{{ name.length }}/60</small></label>
              <input ref="input" id="role-name" v-model="name" autocomplete="off" maxlength="60"
                     :aria-invalid="checked && invalid" @input="changed">
              <p v-if="checked && invalid" class="error" role="alert">{{ t.invalid }}</p>
            </div>
            <label>{{ t.scope }}
              <select id="role-scope" v-model="scope" @change="changed">
                <option value="shop">{{ t.local }} · {{ shop.name }}</option>
                <option value="shared">{{ t.shared }}</option>
              </select>
            </label>
          </template>
          <fieldset v-if="mode !== 'disable'">
            <legend>{{ t.rights }}</legend>
            <label v-for="action in actions" :key="action" class="option">
              <input v-model="selected" type="checkbox" name="role-action" :value="action"
                     :disabled="action === 'VIEW' || mode === 'copy'" @change="changed">{{ common[action] }}
            </label>
            <p v-if="mode === 'copy'" class="muted">{{ t.copyHint }}</p>
          </fieldset>
          <p v-else class="error">{{ t.none }}</p>
          <p class="muted">{{ impact }}</p>
          <p v-if="unchanged" class="muted">{{ t.unchanged }}</p>
          <div class="controls">
            <button class="primary" data-role-review :disabled="unchanged">{{ t.review }}</button>
            <button v-if="source" type="button" class="quiet" @click="reset">{{ common.back }}</button>
          </div>
        </fieldset>
      </form>
    </div>
    <dialog ref="dialog" aria-labelledby="role-confirm-title">
      <h2 id="role-confirm-title">{{ t[mode] }} · <bdi>{{ name }}</bdi></h2>
      <div>
        <p>{{ common.merchant }} · <code>{{ shop.business }}</code></p>
        <p v-if="scope === 'shop'">{{ t.local }} · <bdi>{{ shop.name }}</bdi> · <code>{{ shop.id }}</code></p>
        <p v-else>{{ t.shared }}</p>
        <p v-if="source && !source.template">{{ common.version }} {{ source.version }} · {{ rights(source.actions) }}</p>
      </div>
      <strong :class="{ error: mode === 'disable' }">{{ mode === 'disable' ? t.none : t.rights + ' · ' + rights(selected) }}</strong>
      <p>{{ impact }} <span v-if="source && !source.template">{{ t.union }}</span></p>
      <div class="bar">
        <button class="quiet" autofocus @click="dialog?.close()">{{ common.back }}</button>
        <button class="primary" :class="{ danger: mode === 'disable' }" :disabled="busy" data-role-confirm @click="commit">
          {{ mode === 'disable' ? t.disable : t.save }}
        </button>
      </div>
    </dialog>
  </section>
</template>

<style scoped>
.roles { display: grid; gap: 18px }
.columns { display: grid; gap: 26px; grid-template-columns: minmax(0, 1.8fr) minmax(300px, 1fr); align-items: start }
.controls, .option { display: flex; flex-wrap: wrap; align-items: center; gap: 7px 12px }
article { padding: 16px 0; border-top: 1px solid var(--border) }
article p, input, select { margin-top: 5px }
.pager { padding-top: 12px }
form { padding: 20px; background: #f5f6fc; border-radius: 14px; min-width: 0 }
.option { display: inline-flex; gap: 6px; margin: 0 16px 6px 0 }
.option input { margin: 0 }
.verified { color: #056654; background: #eaf8f4; border-radius: 10px; padding: 12px 16px }
.roles .quiet.danger, .roles .off { color: #a52739 }
.roles .off { background: #fbeaec }
.roles .primary.danger { background: #a52739 }
@media (max-width: 850px) { .columns { grid-template-columns: minmax(0, 1fr) } }
</style>
