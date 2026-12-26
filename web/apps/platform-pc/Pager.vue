<script setup lang="ts">
import { useCopy } from './review'
defineProps<{ page: number, size: number, busy: boolean }>()
defineEmits<{ change: [page: number] }>()
const t = useCopy()
</script>
<template>
  <div v-if="page || size === 20" class="bar">
    <button class="link" :disabled="busy || !page" @click="$emit('change', page - 1)">{{ t.previous }}</button>
    {{ page + 1 }}
    <button class="link" :disabled="busy || page >= 9999 || size < 20" @click="$emit('change', page + 1)">{{ t.next }}</button>
  </div>
</template>
