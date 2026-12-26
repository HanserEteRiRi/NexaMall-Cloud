<script setup lang="ts">
import { Globe2, ChevronDown } from '@lucide/vue'
import { useI18n } from 'vue-i18n'
import { languages } from './language'
import type { Area } from './types'
import './theme.css'

defineProps<{ area: Area }>()
const { t, locale } = useI18n()
</script>

<template>
  <div class="frame" :data-area="area">
    <header class="top">
      <div class="wordmark">
        <svg width="37" height="37" viewBox="0 0 40 40" aria-hidden="true">
          <path fill="#5147ec" d="M3 32V8a5 5 0 0 1 8.8-3.2L28 24V8a5 5 0 1 1 10 0v24a5 5 0 0 1-8.8 3.2L13 16v16a5 5 0 1 1-10 0Z"/>
          <path fill="#938cff" d="M3 8a5 5 0 0 1 8.8-3.2L28 24v8a5 5 0 0 0 1.2 3.2L13 16 11.8 14.6 3 4.9Z"/>
        </svg>
        NexaMall
      </div>
      <span class="portal">{{ t(area) }}</span>
      <label class="locale">
        <Globe2 :size="18" aria-hidden="true" />{{ languages[locale as keyof typeof languages] }}
        <ChevronDown :size="15" aria-hidden="true" />
        <select v-model="locale" :aria-label="t('language')">
          <option v-for="(label, id) in languages" :key="id" :value="id">{{ label }}</option>
        </select>
      </label>
    </header>
    <main><slot /></main>
    <footer>© NexaMall</footer>
  </div>
</template>
