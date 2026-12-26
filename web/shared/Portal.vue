<script setup lang="ts">
import { ArrowLeft, ArrowRight, CircleCheck, RefreshCw, ShieldCheck } from '@lucide/vue'
import { useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import Art from './Art.vue'
import type { Pc } from './types'
import { useSession } from './useSession'

const props = defineProps<{ pc: Pc; takeResponse: () => URL | undefined }>()
const { t, locale } = useI18n()
const route = useRoute()
const { status, check } = useSession(props.pc, props.takeResponse)
function account(page: string) {
  return 'http://127.0.0.1:9081/account/' + props.pc.area + '/' + locale.value + '/' + page
}
</script>

<template>
  <section class="panel" :data-session="status">
    <div class="copy" aria-live="polite">
      <p class="eyebrow"><ShieldCheck :size="19" />{{ t('access') }}</p>
      <template v-if="route.name === 'missing'">
        <h1>{{ t('missing') }}</h1><p class="intro">{{ t('missingText') }}</p>
        <RouterLink class="primary" to="/"><ArrowLeft :size="19" />{{ t('home') }}</RouterLink>
      </template>
      <template v-else-if="status === 'loading'">
        <h1>{{ t('checking') }}</h1>
      </template>
      <template v-else-if="status === 'active'">
        <h1>{{ t(pc.area + 'Title') }}</h1>
        <p class="intro online"><CircleCheck :size="22" />{{ t('online') }}</p>
        <a class="primary" data-action="devices" :href="account('devices')">{{ t('devices') }}<ArrowRight :size="18" /></a>
        <button class="secondary link" data-action="check" @click="check"><RefreshCw :size="16" />{{ t('check') }}</button>
      </template>
      <template v-else-if="status === 'unavailable' || status === 'limited'">
        <h1>{{ t('checkFailed') }}</h1>
        <p class="intro" role="alert">{{ t(status) }}</p>
        <button class="primary" data-action="check" @click="check">{{ t('check') }}</button>
      </template>
      <template v-else>
        <h1>{{ t(status === 'idle' ? pc.area + 'Title' : status) }}</h1>
        <p class="intro">{{ t(status === 'idle' ? pc.area + 'Text' : 'retry') }}</p>
        <a class="primary" data-action="login" :href="account('login')">
          {{ t('signIn') }}<ArrowRight :size="19" />
        </a>
        <div class="options">
          <a data-action="join" class="secondary" :href="account(pc.area === 'platform' ? 'accept' : 'register')">
            {{ t(pc.area === 'platform' ? 'accept' : 'create') }}
          </a>
          <a v-if="route.name === 'home'" class="secondary" href="/connect">{{ t('existing') }}</a>
        </div>
      </template>
    </div>
    <div class="visual"><Art :area="pc.area" /></div>
  </section>
</template>
