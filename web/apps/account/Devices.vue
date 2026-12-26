<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ArrowLeft, History, Laptop, LogOut, RefreshCw } from '@lucide/vue'
import type { Area } from '../../shared/types'
import { submit, sessionChanged } from './session'
import './devices.css'

interface Device {
  id: string
  label: string
  method: string
  created: string
  seen: string
  current_device: boolean
  revoked: boolean
}

const props = defineProps<{ area: Area; portal: string }>()
const { t, locale } = useI18n()
const account = computed(() => '/account/' + props.area + '/' + locale.value)
const path = '/auth/' + props.area + '/'
const devices = ref<Device[]>([])
const history = ref<Device[]>([])
const current = computed(() => devices.value.find(d => d.current_device))
const others = computed(() => devices.value.filter(d => !d.current_device))
const canInvite = ref(false)
const label = ref('')
const busy = ref(false)
const error = ref('')
const notice = ref('')
let hidden = false
const changed = ref(false)
const channel = new BroadcastChannel('nexamall.identity.' + props.area)
channel.onmessage = () => {
  changed.value = true
  clear()
  busy.value = false
  notice.value = ''
  error.value = 'deviceChanged'
}

function timestamp(raw: string) {
  // PostgreSQL timestamptz text can end with a whole-hour offset such as +00.
  const date = new Date(raw.replace(' ', 'T').replace(/([+-]\d\d)$/, '$1:00'))
  return date.toLocaleString(locale.value)
}
function method(d: Device) {
  const first = t(d.method.startsWith('email') ? 'deviceMail' : 'devicePwd')
  return d.method.endsWith('+totp') ? first + ' + ' + t('deviceTotp') : first
}
function read(action: string) {
  return fetch(path + action, {
    credentials: 'same-origin', mode: 'same-origin', redirect: 'error',
    cache: 'no-store', signal: AbortSignal.timeout(8000),
  })
}
function check(response: Response) {
  if (response.status !== 200) throw response
}
async function load() {
  const list = await read('devices')
  check(list)
  const active: Device[] = await list.json()
  if (changed.value || hidden) return
  const session = active.find(d => d.current_device)
  const recent = await read('history')
  check(recent)
  const records: Device[] = await recent.json()
  if (changed.value || hidden) return
  if (!session || !records.some(d => d.current_device && d.id === session.id)) {
    error.value = 'deviceChanged'
    clear()
    return
  }
  if (props.area === 'platform') {
    const permission = await read('invite-permission')
    const allowed = permission.status === 200 && await permission.text() === 'ALLOWED'
    if (changed.value || hidden) return
    canInvite.value = allowed
  }
  devices.value = active
  history.value = records
  label.value = session.label
}
function clear() {
  devices.value = []
  history.value = []
  label.value = ''
  canInvite.value = false
}
async function run(action?: 'label' | 'revoke' | 'logout', fields: Record<string, string> = {}) {
  if (busy.value || changed.value || hidden) return
  notice.value = error.value = ''
  if (action === 'label' && (!label.value.trim() || !/^[a-zA-Z0-9 _-]{1,32}$/.test(label.value))) {
    error.value = 'deviceInvalid'
    return
  }
  busy.value = true
  canInvite.value = false
  try {
    if (action) {
      const response = await submit(path + action, fields)
      check(response)
      if (await response.text() !== 'OK') throw new Error()
      if (changed.value || hidden) return
      if (action === 'logout') {
        sessionChanged(props.area)
        clear()
        if (!hidden) location.replace(props.portal + '/signed-out#' + locale.value)
        return
      }
      notice.value = action === 'label' ? 'deviceRenamed' : 'deviceRemoved'
    }
    await load()
  } catch (failure) {
    if (changed.value || hidden) return
    clear()
    const status = failure instanceof Response ? failure.status : 0
    error.value = status === 401 ? 'deviceExpired' : status === 403 ? 'deviceForbidden'
      : status === 429 ? 'deviceLimited' : status === 404 ? 'deviceChanged' : 'deviceOffline'
  } finally {
    busy.value = false
    if (hidden) clear()
  }
}
function hide() {
  hidden = true
  channel.close()
  clear()
}
function restore(event: PageTransitionEvent) {
  if (event.persisted) location.reload()
}
onMounted(() => {
  window.addEventListener('pagehide', hide)
  window.addEventListener('pageshow', restore)
  void run()
})
onUnmounted(() => {
  hide()
  window.removeEventListener('pagehide', hide)
  window.removeEventListener('pageshow', restore)
})
</script>

<template>
  <section class="devices">
    <a class="device-back" :href="portal + '/connect#' + locale"><ArrowLeft :size="17" />{{ t('deviceReturn') }}</a>
    <div class="device-row">
      <h1>{{ t('deviceTitle') }}</h1>
      <button v-if="!changed" data-action="refresh" :disabled="busy" @click="run()"><RefreshCw :size="16" />{{ t('deviceRefresh') }}</button>
    </div>
    <p role="status">{{ busy ? t('deviceBusy') : notice ? t(notice) : '' }}</p>
    <p v-if="error && error !== 'deviceInvalid'" role="alert">{{ t(error) }}</p>
    <a v-if="changed || error === 'deviceExpired'" class="primary" :href="account + '/login'">{{ t('deviceLogin') }}</a>
    <template v-if="current">
      <div class="device-current">
        <div class="device-row">
          <span class="device-icon"><Laptop :size="28" /></span>
          <div class="device-info">
            <h2><strong>{{ current.label }}</strong> <span>{{ t('deviceCurrent') }}</span></h2>
            <p>{{ method(current) }} · {{ t('deviceCreated') }} {{ timestamp(current.created) }}</p>
          </div>
          <button data-action="logout" :disabled="busy" @click="run('logout')"><LogOut :size="17" />{{ t('deviceLogout') }}</button>
        </div>
        <form @submit.prevent="run('label', { label })">
          <label for="device-label">{{ t('deviceLabel') }}</label>
          <div class="device-row">
            <input id="device-label" v-model="label" name="label" autocomplete="off" :disabled="busy"
              aria-describedby="device-hint" :aria-invalid="error === 'deviceInvalid'" @input="error = ''">
            <button class="primary" data-action="rename" :disabled="busy">{{ t('deviceRename') }}</button>
          </div>
          <p id="device-hint">{{ t('deviceHint') }}</p>
          <p v-if="error === 'deviceInvalid'" role="alert">{{ t(error) }}</p>
        </form>
      </div>
      <h2>{{ t('deviceOthers') }}</h2>
      <p v-if="!others.length" class="device-empty">{{ t('deviceEmpty') }}</p>
      <div v-for="d in others" :key="d.id" class="device-row device-other">
        <div class="device-info">
          <strong>{{ d.label }}</strong>
          <p>{{ method(d) }} · {{ t('deviceCreated') }} {{ timestamp(d.created) }} · {{ t('deviceSeen') }} {{ timestamp(d.seen) }}</p>
        </div>
        <button data-action="revoke" :disabled="busy" :aria-label="t('deviceRevoke') + ' ' + d.label + ' ' + timestamp(d.created)"
          @click="run('revoke', { id: d.id })">{{ t('deviceRevoke') }}</button>
      </div>
      <details class="device-history">
        <summary><History :size="17" />{{ t('deviceHistory') }}</summary>
        <div v-for="d in history" :key="d.id" class="device-row">
          <strong>{{ d.label }}</strong>
          <span>{{ method(d) }}</span>
          <span>{{ timestamp(d.created) }}</span>
          <span v-if="d.revoked || d.current_device">{{ t(d.revoked ? 'deviceRevoked' : 'deviceCurrent') }}</span>
        </div>
      </details>
      <a v-if="canInvite" :href="account + '/invite'">{{ t('deviceInvite') }}</a>
      <a v-if="area !== 'platform'" :href="account + '/login'">{{ t('deviceSecurity') }}</a>
    </template>
  </section>
</template>
