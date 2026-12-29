<template>
  <section class="mc-surface-card history">
    <form @submit.prevent="load(1)">
      <label>{{ tr('from') }}<input v-model="from" type="datetime-local"></label>
      <label>{{ tr('to') }}<input v-model="to" type="datetime-local"></label>
      <label>{{ tr('state') }}
        <select v-model="status">
          <option value="">{{ tr('all') }}</option>
          <option v-for="s in runStatuses" :key="s" :value="s">{{ tr('status.' + s) }}</option>
        </select>
      </label>
      <label>{{ tr('revision') }}
        <select v-model="revision">
          <option value="">{{ tr('all') }}</option>
          <option value="0">{{ tr('draft') }}</option>
          <option v-for="v in versions" :key="v.revision" :value="String(v.revision)">v{{ v.revision }}</option>
        </select>
      </label>
      <label>{{ tr('source') }}
        <select v-model="source">
          <option value="">{{ tr('all') }}</option>
          <option v-for="kind in ['PREVIEW','CHAT','API']" :key="kind" :value="kind">{{ tr(kind) }}</option>
        </select>
      </label>
      <el-button native-type="submit" type="primary" :loading="loading">{{ tr('filter') }}</el-button>
    </form>
    <el-alert v-if="error" type="error" :closable="false">{{ error }}</el-alert>
    <el-empty v-if="!loading && !rows.length && !error" :description="tr('empty')" />
    <div v-if="rows.length" class="results">
      <div>
        <button v-for="row in rows" :key="row.id" type="button" :class="{ chosen: selected === row.id }"
          :disabled="row.source !== 'PREVIEW'" @click="open(row.id)">
          <b>{{ tr('status.' + row.status) }}</b>
          <small>{{ row.revision ? 'v' + row.revision : tr('draft') }} · {{ tr(row.source) }}</small>
          <time>{{ row.startedAt ? new Date(row.startedAt).toLocaleString() : '—' }}</time>
          <small>{{ row.elapsedMs ?? '—' }} ms</small>
        </button>
        <el-pagination v-if="total > size" :total="total" :page-size="size" :current-page="page"
          layout="prev, pager, next" :pager-count="5" @current-change="load" />
      </div>
      <div v-if="detail">
        <el-button v-if="detail.controllable" link type="primary" @click="back">{{ tr('return') }}</el-button>
        <RunTrace :detail="detail" />
      </div>
    </div>
  </section>
</template>

<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import { useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { graphApi, graphError } from '@/api/agentGraph'
import { runStatuses, type GraphRun, type GraphVersion, type RunDetail } from '@/types/agentGraph'
import { inProgress } from '@/composables/agent-graph/preview'
import RunTrace from './RunTrace.vue'

const props = defineProps<{ id:string; versions:GraphVersion[] }>()
const router = useRouter()
const { t } = useI18n()
const tr = (key:string) => t('graphRun.' + key)
const from = ref('')
const to = ref('')
const status = ref('')
const source = ref('')
const revision = ref('')
const page = ref(1)
const total = ref(0)
const size = 12
const loading = ref(false)
const error = ref('')
const rows = ref<GraphRun[]>([])
const selected = ref('')
const detail = shallowRef<RunDetail>()
let generation = 0
let timer: ReturnType<typeof setTimeout> | undefined
async function load(next:number) {
  clearTimeout(timer)
  const ticket = ++generation
  loading.value = true
  error.value = selected.value = ''
  rows.value = []
  detail.value = undefined
  try {
    const { data } = await graphApi.runs(props.id, {
      page: next, size, from: from.value || undefined, to: to.value ? to.value + ':59.999' : undefined,
      status:status.value, source:source.value, revision:revision.value ? Number(revision.value) : undefined,
    })
    if (ticket !== generation) return
    page.value = next
    rows.value = data.items
    total.value = Number(data.total)
    loading.value = false
    const first = data.items.find(row => row.source === 'PREVIEW')
    if (first) void open(first.id)
  } catch (e) {
    if (ticket === generation) error.value = graphError(e,t)
  } finally {
    if (ticket === generation) loading.value = false
  }
}
async function open(id:string) {
  clearTimeout(timer)
  const ticket = ++generation
  if (selected.value !== id) detail.value = undefined
  selected.value = id
  error.value = ''
  try {
    const { data } = await graphApi.run(props.id, id)
    if (ticket !== generation) return
    detail.value = data
    rows.value = rows.value.map(item => item.id === id ? data.run : item)
    if (inProgress(data.run.status)) timer = setTimeout(() => void open(id), 1800)
  } catch (e) {
    if (ticket === generation) {
      error.value = graphError(e,t)
      detail.value = undefined
    }
  }
}
function back() {
  void router.push({ path:'/workflows/' + props.id + '/designer', query:{ run:selected.value } })
}
onMounted(() => void load(1))
onBeforeUnmount(() => { generation++; clearTimeout(timer) })
</script>

<style scoped>
.history { padding:18px; display:grid; gap:16px; }
form { display:flex; flex-wrap:wrap; align-items:flex-end; gap:12px; }
label { display:grid; gap:6px; font-size:12px; color:var(--mc-text-secondary); }
input,select { padding:6px 9px; background:var(--mc-bg-elevated); border:1px solid var(--mc-border); color:var(--mc-text-primary); border-radius:7px; min-height:32px; }
.results { display:grid; grid-template-columns:minmax(260px,30%) minmax(0,1fr); gap:20px; }
.results button:not(.el-button) { display:grid; grid-template-columns:1fr auto; text-align:left; gap:5px; font-size:13px; padding:12px; width:100%; cursor:pointer; border-bottom:1px solid var(--mc-border); }
.results button.chosen { color:var(--mc-primary); background:var(--mc-bg-muted); border-radius:8px; }
time,small { font-size:12px; color:var(--mc-text-secondary); }
@media(max-width:850px) { .results { grid-template-columns:minmax(0,1fr); } .results > div:first-child { max-height:224px; overflow:auto; } }
</style>
