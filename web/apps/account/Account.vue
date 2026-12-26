<script setup lang="ts">
import { ref, onMounted, nextTick } from 'vue'
import { useI18n } from 'vue-i18n'
import { ArrowLeft, ArrowRight, ShieldCheck, Eye, EyeOff } from '@lucide/vue'
import Art from '../../shared/Art.vue'
import type { Area } from '../../shared/types'
import { submit, isPage, sessionChanged } from './session'
import Credentials from './Credentials.vue'
import Devices from './Devices.vue'
import './forms.css'

const props = defineProps<{ area: Area; page: string; portal: string; interrupted: boolean }>()
const { t, locale } = useI18n()
const email = ref('')
const password = ref('')
const otp = ref('')
const ticket = ref('')
const flow = ref('')
const code = ref('')
const busy = ref(false)
const reveal = ref(false)
const method = ref<'password' | 'mail'>('password')
const error = ref(props.interrupted ? 'expired' : '')
const visible = ref(true)
const form = ref<HTMLFormElement>()

function href(step: string) {
  if (!isPage(props.area, step)) throw new Error('Unknown account step')
  return '/account/' + props.area + '/' + locale.value + '/' + step
}
function go(step: string) {
  location.replace(href(step))
}
function clear() {
  password.value = otp.value = code.value = flow.value = ticket.value = ''
  error.value = ''
  reveal.value = false
}
function switchMethod(next: 'password' | 'mail') {
  clear()
  method.value = next
}
onMounted(() => {
  window.addEventListener('pagehide', () => {
    visible.value = false
    clear()
    email.value = ''
  })
  window.addEventListener('pageshow', e => { if (e.persisted) location.reload() })
})

async function login() {
  if (busy.value) return
  error.value = ''
  const action = ticket.value ? 'totp' : flow.value ? 'code' : method.value
  const fields: Record<string, string> = action === 'totp' ? { ticket: ticket.value, otp: otp.value }
    : action === 'code' ? { flow: flow.value, code: code.value }
      : action === 'mail' ? { email: email.value } : { email: email.value, password: password.value }
  const invalid = form.value?.querySelector<HTMLInputElement>('input:invalid')
  if (invalid) {
    error.value = action === 'code' || action === 'totp' ? 'formatCode' : action === 'mail' ? 'formatEmail' : 'invalid'
    invalid.focus()
    return
  }
  busy.value = true
  try {
    const response = await submit('/auth/' + props.area + '/' + action, fields)
    const result = await response.text()
    if (!visible.value) return
    if (response.status === 202 && result && action === 'mail') flow.value = result
    else if (response.status === 202 && result && (action === 'password' || action === 'code')) {
      flow.value = ''
      ticket.value = result
    } else if (response.status === 200 && result === 'OK') {
      clear()
      sessionChanged(props.area)
      location.replace(props.portal + '/connect#login.' + locale.value)
    } else {
      if (action === 'totp') ticket.value = ''
      error.value = response.status === 429 ? 'limited' : response.status >= 500 ? 'offline'
        : action === 'code' || action === 'totp' ? 'wrongCode' : 'denied'
    }
  } catch {
    if (action === 'totp') ticket.value = ''
    error.value = 'offline'
  } finally {
    password.value = otp.value = code.value = ''
    reveal.value = busy.value = false
    await nextTick()
    form.value?.querySelector<HTMLInputElement>('input[autocomplete=one-time-code]')?.focus()
  }
}
</script>

<template>
  <Devices v-if="visible && page === 'devices'" :area="area" :portal="portal" />
  <section v-else-if="visible" class="panel">
    <div class="copy account">
      <p class="eyebrow"><ShieldCheck :size="19" />{{ t(area) }}</p>
      <Credentials v-if="page !== 'login'" :key="page" :area="area" :portal="portal" :step="page" @go="go" />
      <template v-else>
        <h1>{{ t(ticket || flow ? 'verify' : 'signIn') }}</h1>
        <p v-if="area === 'platform' && !ticket" class="hint">{{ t('platformText') }}</p>
        <div v-else-if="!ticket && !flow" class="methods" role="group" :aria-label="t('signIn')">
          <button v-for="entry in (['password', 'mail'] as const)" :key="entry" :data-method="entry"
                  :aria-pressed="method === entry" :disabled="busy" @click="switchMethod(entry)">
            {{ t(entry === 'password' ? 'byPassword' : 'byMail') }}
          </button>
        </div>
        <form ref="form" novalidate @submit.prevent="login">
          <template v-if="!ticket && !flow">
            <label>{{ t('email') }}<input v-model.trim="email" name="email" type="email" maxlength="254" autocomplete="username" required></label>
            <div v-if="method === 'password'" class="pass">
              <label for="password">{{ t('password') }}</label>
              <input id="password" v-model="password" name="password" :type="reveal ? 'text' : 'password'" autocomplete="current-password" required>
              <button type="button" :aria-label="t(reveal ? 'hide' : 'show')" @click="reveal = !reveal">
                <component :is="reveal ? EyeOff : Eye" :size="19" />
              </button>
            </div>
          </template>
          <template v-else-if="flow">
            <p class="hint">{{ t('mailHint') }}</p>
            <label>{{ t('mailCode') }}<input v-model.trim="code" name="code" inputmode="numeric" autocomplete="one-time-code" pattern="[0-9]{8}" maxlength="8" required></label>
          </template>
          <label v-else>{{ t('otp') }}<input v-model.trim="otp" name="otp" inputmode="numeric" autocomplete="one-time-code" pattern="[0-9]{6}" maxlength="6" required></label>
          <p v-if="error" role="alert">{{ t(error) }}</p>
          <button :disabled="busy" class="primary" type="submit">
            {{ t(busy ? 'busy' : ticket || flow ? 'verify' : method === 'mail' ? 'sendCode' : 'signIn') }}<ArrowRight :size="18" />
          </button>
        </form>
        <button v-if="flow || ticket" class="link" :disabled="busy" @click="clear">{{ t('back') }}</button>
        <nav v-else class="login-links">
          <a :href="href('forgot')" data-action="forgot">{{ t('forgot') }}</a>
          <a :href="href(area === 'platform' ? 'accept' : 'register')" data-action="join">{{ t(area === 'platform' ? 'accept' : 'create') }}</a>
        </nav>
        <details class="security">
          <summary>{{ t('factorSettings') }}</summary>
          <a :href="href('enroll')" data-action="enroll">{{ t('bind') }}</a>
          <a v-if="area !== 'platform'" :href="href('disable')" data-action="disable">{{ t('disable') }}</a>
        </details>
      </template>
      <a class="return" :href="portal"><ArrowLeft :size="16" />{{ t('home') }}</a>
    </div>
    <div class="visual"><Art :area="area" /></div>
  </section>
</template>
