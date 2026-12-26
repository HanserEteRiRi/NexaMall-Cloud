<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ArrowLeft, ArrowRight, CircleCheck } from '@lucide/vue'
import { base32, base64 } from '@scure/base'
import type { Area } from '../../shared/types'
import { submit, sessionChanged } from './session'
import './credentials.css'

const props = defineProps<{ area: Area; step: string; portal: string }>()
const emit = defineEmits<{ go: [next: string] }>()
const { t } = useI18n()
const action = ref(props.step)
const title = ref<HTMLElement>()
const form = ref<HTMLFormElement>()
const email = ref('')
const password = ref('')
const otp = ref('')
const token = ref('')
const seed = ref('')
const busy = ref(false)
const complete = ref(false)
const canInvite = ref(false)
const error = ref('')
const notice = ref('')
const requestsMail = computed(() => ['register', 'forgot', 'invite'].includes(action.value))
const setsPassword = computed(() => ['activate', 'reset', 'accept'].includes(action.value))
let expiry: number | undefined
let generation = 0

function clear() {
  generation++
  window.clearTimeout(expiry)
  email.value = password.value = token.value = otp.value = seed.value = ''
  busy.value = false
}
async function checkPermission() {
  const current = ++generation
  busy.value = true
  error.value = ''
  try {
    const response = await fetch('/auth/platform/invite-permission', {
      mode: 'same-origin', credentials: 'same-origin', cache: 'no-store', redirect: 'error',
      signal: AbortSignal.timeout(8000),
    })
    const body = await response.text()
    if (generation !== current) return
    if (response.status === 200 && body === 'ALLOWED') canInvite.value = true
    else error.value = response.status === 403 ? 'credForbidden' : response.status === 429 ? 'limited' : 'offline'
  } catch {
    if (generation === current) error.value = 'offline'
  } finally {
    if (generation === current) busy.value = false
  }
}
onMounted(() => {
  window.addEventListener('pagehide', clear)
  if (action.value === 'invite') void checkPermission()
})
onBeforeUnmount(() => {
  window.removeEventListener('pagehide', clear)
  clear()
})
function change(next: string, message = '') {
  if (next !== 'bind') clear()
  notice.value = message
  error.value = ''
  action.value = next
  void nextTick(() => title.value?.focus())
}
function finish() {
  clear()
  notice.value = ''
  complete.value = true
  void nextTick(() => title.value?.focus())
}
function fields(): Record<string, string> {
  if (requestsMail.value) return { email: email.value }
  if (setsPassword.value) return { token: token.value, password: password.value }
  const account = { email: email.value, password: password.value }
  return action.value === 'enroll' ? account : { ...account, otp: otp.value }
}
function invalid() {
  if (!setsPassword.value && action.value !== 'bind') {
    const input = form.value?.querySelector<HTMLInputElement>('[name=email]')
    const local = email.value.split('@')[0] ?? ''
    if (!input?.validity.valid || !email.value.split('@')[1]?.includes('.') ||
        local.length > 64 || local.startsWith('.') || local.endsWith('.') || local.includes('..')) return 'credEmailError'
  }
  if (setsPassword.value && !token.value) return 'credTokenError'
  if (!requestsMail.value && action.value !== 'bind') {
    const length = Array.from(password.value).length
    if (!password.value.trim() || length < 15 || length > 128) return 'credRules'
  }
  if (['bind', 'disable'].includes(action.value) && !/^\d{6}$/.test(otp.value)) return 'credOtpError'
  return ''
}
async function send() {
  if (busy.value) return
  error.value = invalid()
  if (error.value) {
    const input = error.value === 'credEmailError' ? 'email' : error.value === 'credTokenError' ? 'token'
      : error.value === 'credOtpError' ? 'otp' : 'password'
    form.value?.querySelector<HTMLInputElement>('[name=' + input + ']')?.focus()
    return
  }
  const op = action.value
  const current = ++generation
  const auth = props.area === 'platform' || ['enroll', 'bind', 'disable'].includes(op)
  busy.value = true
  try {
    const response = await submit((auth ? '/auth/' : '/') + props.area + '/' + op, fields())
    const body = await response.text()
    if (generation !== current) return
    if (requestsMail.value && response.status === 202 && body === 'ACCEPTED') {
      if (op === 'invite') finish()
      else change(op === 'register' ? 'activate' : 'reset', 'credSent_' + op)
    } else if (op === 'enroll' && response.status === 200) {
      const bytes = base64.decode(body)
      if (bytes.length !== 20) throw new Error('Unexpected enrollment response')
      seed.value = base32.encode(bytes)
      bytes.fill(0)
      change('bind')
      expiry = window.setTimeout(() => {
        if (!busy.value) change('enroll', 'credExpired')
        else seed.value = ''
      }, 300000)
    } else if (!requestsMail.value && response.status === 200 && body === 'OK') {
      if (op === 'reset' || op === 'bind' || op === 'disable') sessionChanged(props.area)
      if (op === 'accept') change('enroll', 'credAccepted')
      else finish()
    } else if (response.status === 429) error.value = 'limited'
    else if (response.status === 403) {
      canInvite.value = false
      email.value = ''
      error.value = op === 'invite' ? 'credForbidden' : 'expired'
    }
    else if (body === 'INVALID_PASSWORD') error.value = 'credRules'
    else if (response.status === 400 || response.status === 401) {
      error.value = setsPassword.value ? 'credTokenError' : requestsMail.value ? 'credEmailError' : 'credDenied'
    } else error.value = 'offline'
  } catch {
    if (generation === current) error.value = 'offline'
  } finally {
    if (generation === current) {
      busy.value = false
      token.value = otp.value = ''
      if (action.value !== 'bind') password.value = ''
      else if (!seed.value) change('enroll', 'credExpired')
    }
  }
}
</script>

<template>
  <h1 ref="title" tabindex="-1">{{ t('credTitle_' + action) }}</h1>
  <p v-if="complete" class="cred-done" role="status" :data-complete="action">
    <CircleCheck :size="21" aria-hidden="true" />{{ t('credDone_' + action) }}
  </p>
  <template v-else-if="action === 'invite' && !canInvite">
    <p v-if="busy" role="status" class="cred-info">{{ t('checking') }}</p>
    <p v-else role="alert" class="cred-info">{{ t(error) }}</p>
    <button v-if="!busy && error !== 'credForbidden'" class="cred-link" @click="checkPermission">{{ t('check') }}</button>
  </template>
  <template v-else>
    <p v-if="notice" class="cred-info" role="status">{{ t(notice) }}</p>
    <p v-if="!notice && ['invite', 'enroll', 'disable'].includes(action)" class="cred-info">{{ t('credHint_' + action) }}</p>
    <form :key="action" ref="form" :data-step="action" novalidate method="post" @submit.prevent="send">
      <template v-if="action === 'bind'">
        <p class="cred-info">{{ t('credSetup') }}</p>
        <code v-if="seed" data-seed dir="ltr">{{ seed }}</code>
      </template>
      <label v-else-if="setsPassword">{{ t('credToken_' + action) }}
        <input v-model.trim="token" name="token" type="password" autocomplete="off" :readonly="busy" required>
      </label>
      <label v-else>{{ t('email') }}
        <input v-model.trim="email" name="email" type="email" maxlength="254" :autocomplete="requestsMail ? 'email' : 'username'" :readonly="busy" required>
      </label>
      <label v-if="!requestsMail && action !== 'bind'">{{ t(setsPassword ? 'credPassword' : 'password') }}
        <input v-model="password" name="password" type="password" :autocomplete="setsPassword ? 'new-password' : 'current-password'" :readonly="busy" required>
        <span v-if="setsPassword" class="cred-info">{{ t('credRules') }}</span>
      </label>
      <label v-if="action === 'bind' || action === 'disable'">{{ t('otp') }}
        <input v-model="otp" name="otp" inputmode="numeric" autocomplete="one-time-code" maxlength="6" :readonly="busy" required>
      </label>
      <p v-if="error" role="alert">{{ t(error) }}</p>
      <button :disabled="busy" class="primary" type="submit">{{ t(busy ? 'busy' : 'credSubmit_' + action) }}<ArrowRight :size="18" /></button>
    </form>
    <button v-if="action === 'register' || action === 'forgot'" class="cred-link" :disabled="busy"
      @click="change(action === 'register' ? 'activate' : 'reset')">{{ t('credHaveToken') }}</button>
    <button v-if="action === 'activate' || action === 'reset'" class="cred-link" :disabled="busy"
      @click="change(action === 'activate' ? 'register' : 'forgot')">{{ t('credAgain') }}</button>
    <button v-if="action === 'bind'" class="cred-link" :disabled="busy" @click="change('enroll')">{{ t('credRestart') }}</button>
  </template>
  <button type="button" data-go="login" :class="complete ? 'primary' : 'return cred-back'" @click="emit('go', 'login')">
    <ArrowLeft v-if="!complete" :size="16" />{{ t(complete ? 'signIn' : 'credBack') }}
  </button>
</template>
