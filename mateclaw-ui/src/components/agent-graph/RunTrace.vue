<template>
  <div class="trace">
    <div class="summary">
      <b :class="detail.run.status">{{ status(detail.run.status) }}</b>
      <span>{{ detail.run.revision ? 'v' + detail.run.revision : tr('draft') }}</span>
      <span>{{ detail.run.elapsedMs || 0 }} ms</span>
      <small>#{{ detail.run.id }}</small>
    </div>
    <div v-if="detail.failure" class="failure" role="alert">
      {{ detail.failure.nodeId }} · {{ detail.failure.field }} · {{ t(detail.failure.hint) }}
    </div>
    <div v-if="detail.output" class="answer"><b>{{ tr('result') }}</b><pre>{{ detail.output }}</pre></div>
    <slot />
    <div v-if="detail.steps.length" class="columns">
      <div class="path">
        <button v-for="(step,i) in detail.steps" :key="i" type="button"
          :class="[step.status, { selected:index === i }]" @click="select(i)">
          <span>{{ i + 1 }}</span><b>{{ step.path }}</b>
          <small>{{ step.branch ? step.branch + ' · ' : '' }}{{ status(step.status) }}</small>
        </button>
      </div>
      <section v-if="selected">
        <div class="summary"><b>{{ node?.label || selected.path }}</b>
          <span v-if="node">{{ t('graphEditor.' + node.type) }}</span>
          <span>{{ selected.elapsedMs }} ms</span>
          <button type="button" @click="showNode = !showNode">{{ tr('locate') }}</button>
        </div>
        <div v-if="showNode && node" class="snapshot">
          <small>{{ tr('frozen') }} · {{ detail.run.revision ? 'v' + detail.run.revision : '#' + detail.run.id }}</small>
          <p>{{ node.path }} · {{ node.label }} · {{ node.type }}</p>
          <span v-for="(target,port) in node.routes" :key="port">{{ port }} → {{ target }} </span>
        </div>
        <div class="io">
          <div><small>{{ tr('input') }}</small><pre>{{ selected.input || '—' }}</pre></div>
          <div><small>{{ tr('output') }}</small><pre>{{ selected.output || '—' }}</pre></div>
        </div>
        <p v-for="(change,i) in selected.changes" :key="i" class="change">
          <b>{{ change.key }}</b> · {{ change.type }} · {{ t('graphEditor.' + change.operation) }}
          <code>{{ change.before || '∅' }} → {{ change.after || '∅' }}</code>
        </p>
        <p v-if="selected.tools.length">{{ tr('tools') }} · {{ selected.tools.join(' · ') }}</p>
      </section>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import type { RunDetail } from '@/types/agentGraph'
import { canonicalPath } from '@/composables/agent-graph/preview'

const props = defineProps<{ detail:RunDetail }>()
const emit = defineEmits<{ locate:[id:string] }>()
const { t } = useI18n()
const tr = (key:string) => t('graphRun.' + key)
const status = (key:string) => tr('status.' + key)
const choice = ref<number>()
const showNode = ref(false)
watch(() => props.detail.run.id, () => { choice.value = undefined; showNode.value = false })
const index = computed(() => {
  if (choice.value != null) return choice.value
  const failed = props.detail.steps.findIndex(s => ['FAILED','TIMEOUT'].includes(s.status))
  return failed < 0 ? props.detail.steps.length - 1 : failed
})
const selected = computed(() => props.detail.steps[index.value])
const node = computed(() => props.detail.snapshot.nodes.find(n => n.path === canonicalPath(selected.value?.path || '')))
function select(i:number) {
  choice.value = i
  showNode.value = true
  const path = canonicalPath(props.detail.steps[i].path)
  emit('locate', path.split('/')[0])
}
</script>

<style scoped>
.trace { font-size:13px; color:var(--mc-text-primary); overflow-wrap:anywhere; }
.summary,.path button { display:flex; align-items:center; gap:8px; padding:7px 0; }
.summary { flex-wrap:wrap; }
.summary span,small { color:var(--mc-text-secondary); font-size:12px; }
.summary button { color:var(--mc-primary); margin-left:auto; cursor:pointer; }
.failure,.FAILED,.TIMEOUT { color:var(--el-color-danger); }
.SUCCEEDED { color:var(--el-color-success); }
.WAITING,.WAITING_INPUT,.WAITING_APPROVAL { color:var(--el-color-warning); }
.RUNNING { color:var(--mc-primary); }
.columns,.io { display:grid; grid-template-columns:minmax(170px,30%) minmax(0,1fr); gap:14px; }
.io { grid-template-columns:repeat(2,minmax(0,1fr)); }
.path { max-height:240px; overflow:auto; }
.path button { width:100%; cursor:pointer; padding:8px; border-radius:7px; text-align:left; }
.path button:hover,.selected,pre,.snapshot { background:var(--mc-bg-muted); }
.path .selected { box-shadow:inset 3px 0 var(--mc-primary); }
.path small { margin-left:auto; flex:none; }
pre,.snapshot { padding:9px; border-radius:7px; margin:4px 0 8px; }
pre,code { display:block; white-space:pre-wrap; overflow-wrap:anywhere; font-size:12px; max-height:180px; overflow:auto; }
p { margin:6px 0; }
@media(max-width:760px) { .columns,.io { grid-template-columns:minmax(0,1fr); gap:6px; } .path { max-height:125px; } }
</style>
