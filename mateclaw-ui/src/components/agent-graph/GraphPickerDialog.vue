<template>
  <el-dialog :model-value="chat.picker" :title="tr('pick')" width="min(440px,92vw)" append-to-body
    @close="chat.picker = false">
    <el-input v-model="query" clearable :placeholder="tr('searchGraphs')" :prefix-icon="Search" />
    <div class="graphs">
      <p v-if="error" role="alert">{{ tr(error) }}</p>
      <p v-else-if="!loading && !items.length">{{ tr(query ? 'noMatches' : 'noGraphs') }}</p>
      <button v-for="item in items" :key="item.id" :disabled="chat.editing" @click="choose(item.id)">
        <el-icon><Share /></el-icon>
        <span>{{ item.name }}<small v-if="item.description">{{ item.description }}</small></span>
        <small>v{{ item.revision }}</small>
      </button>
      <p v-if="loading">{{ tr('loading') }}</p>
    </div>
    <el-pagination v-if="total > 12" layout="prev, pager, next" :current-page="page" :page-size="12"
      :total="total" @current-change="load" />
    <p v-if="chat.error" role="alert">{{ tr(chat.error) }}</p>
  </el-dialog>
</template>
<script setup lang="ts">
import { ref, watch, onBeforeUnmount } from 'vue'
import { useI18n } from 'vue-i18n'
import { Share, Search } from '@element-plus/icons-vue'
import { graphApi } from '@/api/agentGraph'
import type { GraphSummary } from '@/types/agentGraph'
import type { GraphChat } from '@/composables/agent-graph/useGraphChat'
import { chatError } from '@/composables/agent-graph/useGraphConversation'

const { t } = useI18n()
const tr = (key:string) => t('graphChat.' + key)
const props = defineProps<{chat:GraphChat}>()
const emit = defineEmits<{chosen:[]}>()
const query = ref('')
const loading = ref(false)
const items = ref<GraphSummary[]>([])
const total = ref(0)
const page = ref(1)
const error = ref('')
let ticket = 0
onBeforeUnmount(() => ticket++)
async function load(next:number) {
  const request = ++ticket
  loading.value = true
  error.value = ''
  items.value = []
  try {
    const { data } = await graphApi.list({ q:query.value.trim(), page:next, size:12 }, false)
    if (request !== ticket) return
    items.value = data.items
    total.value = Number(data.total)
    page.value = next
  } catch (e) {
    if (request === ticket) error.value = chatError(e)
  } finally {
    if (request === ticket) loading.value = false
  }
}
watch(query, (_, __, cleanup) => {
  ticket++
  const timer = setTimeout(() => void load(1), 250)
  cleanup(() => clearTimeout(timer))
})
async function choose(id:string) {
  await props.chat.create(id)
  if (!props.chat.picker) emit('chosen')
}
void load(1)
</script>
<style scoped>
.graphs { margin:12px 0; max-height:50vh; overflow:auto; }
button { width:100%; display:flex; text-align:left; align-items:center; gap:12px; padding:12px; cursor:pointer; border-radius:10px; }
button:hover { background:var(--mc-bg-muted); }
span { flex:1; overflow-wrap:anywhere; color:var(--mc-text-primary); font-weight:600; }
small { display:block; font-weight:400; color:var(--mc-text-secondary); }
p { text-align:center; padding:24px 8px; }
</style>
