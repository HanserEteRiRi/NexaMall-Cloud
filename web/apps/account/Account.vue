<script setup lang="ts">
import { ref, onMounted } from 'vue'
import { useI18n } from 'vue-i18n'
import { ArrowLeft, ArrowRight, ShieldCheck } from '@lucide/vue'
import Art from '../../shared/Art.vue'
import type { Area } from '../../shared/types'
import { submit } from './session'
import './forms.css'

const props = defineProps<{ area: Area; page: string; portal: string; interrupted: boolean }>()
const { t, locale } = useI18n()
const email = ref('')
const password = ref('')
const otp = ref('')
const ticket = ref('')
const busy = ref(false)
const error = ref(props.interrupted ? 'expired' : '')
onMounted(() => {
  window.addEventListener('pagehide', () => {
    password.value = otp.value = email.value = ticket.value = ''
  })
  window.addEventListener('pageshow', e => { if (e.persisted) location.reload() })
})
async function login() {
  if (busy.value) return
  error.value = ''
  busy.value = true
  try {
    const response = await (ticket.value
      ? submit('/auth/' + props.area + '/totp', { ticket: ticket.value, otp: otp.value })
      : submit('/auth/' + props.area + '/password', { email: email.value, password: password.value }))
    ticket.value = ''
    if (response.status === 202) ticket.value = await response.text()
    else if (response.status === 200 && await response.text() === 'OK') location.replace(props.portal + '/connect#' + locale.value)
    else error.value = response.status === 429 ? 'limited' : response.status >= 500 ? 'offline' : 'denied'
  } catch { error.value = 'offline' }
  finally { busy.value = false; password.value = otp.value = '' }
}
</script>

<template>
  <section class="panel">
    <div class="copy account">
      <p class="eyebrow"><ShieldCheck :size="19" />{{ t(area) }}</p>
      <h1>{{ t(ticket ? 'verify' : 'signIn') }}</h1>
      <form @submit.prevent="login">
        <template v-if="!ticket">
          <label>{{ t('email') }}<input v-model.trim="email" name="email" type="email" autocomplete="username" required></label>
          <label>{{ t('password') }}<input v-model="password" name="password" type="password" autocomplete="current-password" required></label>
        </template>
        <label v-else>{{ t('otp') }}<input v-model="otp" name="otp" inputmode="numeric" autocomplete="one-time-code" required></label>
        <p v-if="error" role="alert">{{ t(error) }}</p>
        <button :disabled="busy" class="primary" type="submit">{{ t(busy ? 'busy' : ticket ? 'verify' : 'signIn') }}<ArrowRight :size="18" /></button>
      </form>
      <a class="return" :href="portal"><ArrowLeft :size="16" />{{ t('home') }}</a>
    </div>
    <div class="visual"><Art :area="area" /></div>
  </section>
</template>
