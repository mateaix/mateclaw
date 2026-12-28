<template>
  <div class="panel">
    <div class="actions">
      <button v-if="!active" type="button" class="start" :disabled="busy" @click="start">
        {{ tr('start') }}
      </button>
      <button v-if="active && detail?.controllable" type="button" class="stop" :disabled="busy" @click="stop">
        {{ tr('stop') }}
      </button>
      <span>{{ tr('temporary') }}</span>
      <button type="button" class="history" @click="emit('history')">{{ tr('history') }}</button>
    </div>
    <div v-if="!active" class="fields">
      <label>{{ tr('initial') }}
        <textarea v-model="input" :disabled="busy" rows="2" maxlength="16000" />
      </label>
      <details v-if="graph.variables.length">
        <summary>{{ tr('variables') }} · {{ graph.variables.length }}</summary>
        <label v-for="v in graph.variables" :key="variableKey(v)">
          <span><input v-model="override[variableKey(v)]" type="checkbox">
            {{ variableKey(v) }} · {{ v.type }}</span>
          <textarea v-if="override[variableKey(v)]" v-model="values[variableKey(v)]"
            :placeholder="v.defaultValue" maxlength="16000" rows="1" />
        </label>
      </details>
    </div>
    <p v-if="warning" class="warn" role="alert">{{ warning }}</p>
    <p v-if="detail && changed" class="warn">{{ tr('changed') }}</p>
    <RunTrace v-if="detail" :detail="detail" @locate="node => emit('locate',node)">
      <div v-if="detail.waitId && detail.controllable" class="actions reply">
        <template v-if="detail.run.status === 'WAITING_INPUT'">
          <input v-model="answer" :placeholder="tr('reply')" maxlength="16000" @keydown.enter.prevent="respond(answer)">
          <button type="button" class="start" :disabled="busy || !answer.trim()" @click="respond(answer)">{{ tr('submit') }}</button>
        </template>
        <template v-else>
          <button type="button" class="start" :disabled="busy" @click="respond('yes')">{{ tr('approve') }}</button>
          <button type="button" class="stop" :disabled="busy" @click="respond('no')">{{ tr('reject') }}</button>
        </template>
      </div>
    </RunTrace>
  </div>
</template>

<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { mcConfirm } from '@/components/common/useConfirm'
import { readGraph, variableKey, type Definition } from '@/composables/agent-graph/model'
import type { usePreview } from '@/composables/agent-graph/preview'
import RunTrace from './RunTrace.vue'

const props = defineProps<{ graph:Definition; dirty:boolean; preview:ReturnType<typeof usePreview> }>()
const emit = defineEmits<{ locate:[id:string]; history:[] }>()
const { detail, busy, warning, active, stop, resume } = props.preview
const { t } = useI18n()
const tr = (key:string) => t('graphRun.' + key)
const input = ref('')
const answer = ref('')
const override = reactive<Record<string,boolean>>({})
const values = reactive<Record<string,string>>({})
const snapshot = ref('')
const changed = computed(() => !!snapshot.value && snapshot.value !== JSON.stringify(props.graph))
watch(() => detail.value?.waitId, () => { answer.value = '' })
async function start() {
  if (busy.value || active.value) return
  const frozen = JSON.stringify(props.graph)
  const variables: Record<string,string> = {}
  for (const variable of props.graph.variables) {
    const key = variableKey(variable)
    if (override[key]) variables[key] = values[key] ?? ''
  }
  const external = props.graph.nodes.some(node =>
    ['AGENT','LLM','CLASSIFY','EXTRACT','HTTP','MCP','SUBFLOW'].includes(node.type) || !!node.config.workflowId)
  if (external && !await mcConfirm({ message: tr('confirm') })) return
  if (frozen !== JSON.stringify(props.graph) || busy.value || active.value) return
  try {
    if (await props.preview.start({ input:input.value, variables, confirmed:external,
      definition:props.dirty ? readGraph(props.graph) : undefined })) snapshot.value = frozen
  } catch { warning.value = t('graphEditor.invalid') }
}
async function respond(text:string) {
  if (!busy.value && text.trim()) await resume(text)
}
</script>

<style scoped>
.panel { padding:0 16px 14px; font-size:13px; }
.actions { display:flex; align-items:center; flex-wrap:wrap; gap:10px; margin:6px 0; }
.actions span,summary { font-size:12px; color:var(--mc-text-secondary); }
button,summary { cursor:pointer; }
button { padding:7px 12px; border-radius:8px; }
button:disabled { opacity:.5; cursor:default; }
.start { background:var(--mc-primary); color:var(--el-color-white); }
.stop { color:var(--el-color-danger); border:1px solid currentColor; }
.history { color:var(--mc-primary); margin-left:auto; }
.fields { display:flex; gap:16px; flex-wrap:wrap; align-items:flex-start; }
.fields > * { flex:1 1 240px; }
label { display:grid; gap:5px; margin:6px 0; overflow-wrap:anywhere; }
textarea,.reply input { font:inherit; background:var(--mc-bg); border:1px solid var(--mc-border); border-radius:8px; padding:8px; color:var(--mc-text-primary); resize:vertical; min-width:0; }
.reply input { flex:1; }
.warn { margin:6px 0; color:var(--el-color-warning); }
</style>
