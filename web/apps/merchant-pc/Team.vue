<script setup lang="ts">
import { computed, ref, shallowRef } from 'vue'
import { useI18n } from 'vue-i18n'
import { RefreshCw } from '@lucide/vue'
import type { BusinessApi } from '../../shared/business'
import type { Locale } from '../../shared/language'
import { failure, read, statusOf } from '../../shared/requests'
import type { Shop } from './team'
import Members from './Members.vue'
import Roles from './Roles.vue'

const labels = {
  'zh-CN': { title:'团队权限', select:'选择店铺', OWNER:'负责人', STAFF:'员工', roles:'角色定义', members:'成员授权', mine:'我的权限来源', previous:'上一页', next:'下一页', refresh:'刷新', empty:'暂时没有可见店铺。请核对任职或联系负责人。', removed:'店铺已不可见，请刷新当前任职。', readOnly:'仅查看', end:'已到最后一页', business:'商户', store:'店铺' },
  ja: { title:'チームの権限', select:'店舗を選択', OWNER:'責任者', STAFF:'スタッフ', roles:'ロール設定', members:'メンバー権限', mine:'権限の付与元', previous:'前へ', next:'次へ', refresh:'更新', empty:'表示可能な店舗はありません。所属を確認するか責任者にご連絡ください。', removed:'この店舗にはアクセスできません。所属を更新してください。', readOnly:'閲覧のみ', end:'最終ページです', business:'事業者', store:'店舗' },
  en: { title:'Team access', select:'Select a store', OWNER:'Owner', STAFF:'Staff', roles:'Role settings', members:'Member access', mine:'My role sources', previous:'Previous', next:'Next', refresh:'Refresh', empty:'No visible stores. Check your membership or contact the owner.', removed:'Store no longer visible. Refresh your membership.', readOnly:'View only', end:'End of list', business:'Business', store:'Store' },
}
const { api } = defineProps<{ api: BusinessApi }>()
const { locale } = useI18n()
const t = computed(() => labels[locale.value as Locale])
const rows = shallowRef<Shop[]>([])
const match = shallowRef<Shop>()
const page = ref(0)
const selected = ref('')
const tab = ref<'roles'|'members'>('members')
const problem = shallowRef<unknown>()
const busy = ref(false)
const removed = ref(false)
let generation = 0
async function choose(id: string) {
  const n = ++generation
  const item = rows.value.find(x => x.id === id)
  match.value = undefined
  removed.value = false
  selected.value = id
  problem.value = undefined
  tab.value = 'members'
  if (!item) return
  try {
    const live = await read<Shop>(api, '/shops/' + item.id)
    if (live.business !== item.business || live.id !== item.id || !live.actions.includes('VIEW')) throw new Error()
    if (n !== generation) return
    match.value = live
    rows.value = rows.value.map(x => x.id === id ? live : x)
  } catch (error) {
    if (n !== generation) return
    problem.value = error
    if ([403,404].includes(statusOf(error))) {
      rows.value = rows.value.filter(x => x.id !== id)
      selected.value = ''
    }
  }
}
async function list(index: number) {
  if (busy.value) return
  busy.value = true
  removed.value = false
  ++generation
  problem.value = match.value = undefined
  rows.value = []
  page.value = index
  try {
    rows.value = await read<Shop[]>(api, '/shops/page/' + index)
    const same = rows.value.find(x => x.id === selected.value)
    if (selected.value && !same) {
      removed.value = true
      selected.value = ''
      return
    }
    await choose(same?.id ?? rows.value[0]?.id ?? '')
  } catch (error) { problem.value = error }
  finally { busy.value = false }
}
function move(index: number) {
  selected.value = ''
  void list(index)
}
void list(0)
</script>
<template>
  <div class="team">
    <section class="surface context" :aria-busy="busy">
      <div class="line">
        <h2>{{ t.title }}</h2>
        <button class="quiet" :disabled="busy" data-testid="team-refresh" @click="list(page)">
          <RefreshCw :size="16"/>{{ t.refresh }}
        </button>
      </div>
      <p v-if="problem" class="error" role="alert" :data-team-error="statusOf(problem)">
        {{ failure(problem, locale as Locale) }}
      </p>
      <p v-else-if="removed" role="alert" class="error" data-testid="team-removed">{{ t.removed }}</p>
      <p v-else-if="!busy && !rows.length" class="muted" data-testid="team-empty">{{ page ? t.end : t.empty }}</p>
      <label v-if="rows.length">{{ t.select }}
        <select :value="selected" :disabled="busy" data-testid="team-select" @change="choose(($event.target as HTMLSelectElement).value)">
          <option value="" disabled>{{ t.select }}</option>
          <option v-for="row in rows" :key="row.id" :value="row.id">
            {{ row.name }} · {{ t[row.relationship] }} · {{ row.business }} / {{ row.id }}
          </option>
        </select>
      </label>
      <div v-if="page || rows.length === 20" class="line">
        <button class="quiet" :disabled="busy || !page" @click="move(page-1)">{{ t.previous }}</button>
        <button class="quiet" :disabled="busy || rows.length < 20 || page >= 9999" @click="move(page+1)">{{ t.next }}</button>
      </div>
      <div v-if="match" class="line context-row" :data-current-shop="match.id" :data-current-business="match.business">
        <span class="pill">{{ t[match.relationship] }}</span>
        <strong><bdi>{{ match.name }}</bdi></strong>
        <span v-if="match.actions.length===1">{{ t.readOnly }}</span>
        <small>{{ t.business }} <code>{{ match.business }}</code></small>
        <small>{{ t.store }} <code>{{ match.id }}</code></small>
      </div>
    </section>
    <div v-if="match" :key="match.id">
      <nav v-if="match.relationship==='OWNER'" class="desk-tabs">
        <button v-for="key in (['members','roles'] as const)" :key="key" :aria-current="key===tab ? 'page' : undefined"
                :data-testid="'team-' + key" @click="tab=key">{{ t[key] }}</button>
      </nav>
      <Roles v-if="match.relationship==='OWNER' && tab==='roles'" :api="api" :shop="match" />
      <Members v-else :api="api" :shop="match" />
    </div>
  </div>
</template>
<style scoped>
.team,.context { display: grid; gap: 18px; min-width: 0; grid-template-columns: minmax(0,1fr) }
.line { display:flex; align-items:center; justify-content:space-between; flex-wrap:wrap; gap:10px 18px }
.context-row { justify-content:flex-start }
.context-row small { color:var(--muted) }
.context label { display:grid; gap:6px; min-width:0 }
</style>
