<script setup lang="ts">
import { ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ClipboardList, Store } from '@lucide/vue'
import type { BusinessApi } from '../../shared/business'
import type { Locale } from '../../shared/language'
import Applications from './Applications.vue'
import Stores from './Stores.vue'
import '../../shared/desk.css'

defineProps<{ api: BusinessApi }>()
const { locale } = useI18n()
const tabs = {
  applications: { icon: ClipboardList, view: Applications, label: { 'zh-CN': '入驻与资质', ja: '出店申請', en: 'Applications' } },
  stores: { icon: Store, view: Stores, label: { 'zh-CN': '我的店铺', ja: '店舗一覧', en: 'Stores' } },
}
const tab = ref<keyof typeof tabs>('applications')
</script>
<template>
  <div class="desk">
    <nav class="desk-tabs">
      <button v-for="(item,key) in tabs" :key="key" :data-tab="key" :aria-current="key === tab ? 'page' : undefined"
              @click="tab = key">
        <component :is="item.icon" :size="17" />{{ item.label[locale as Locale] }}
      </button>
    </nav>
    <component :is="tabs[tab].view" :api="api" />
  </div>
</template>
