<template>
  <div class="graph-step" :class="{ chosen: data.chosen }" :data-step="data.step.id" :data-state="data.state">
    <Handle v-if="data.step.type !== 'START'" id="in" type="target" :position="Position.Top" />
    <header><NodeBadge :kind="data.step.type" /><b>{{ data.step.label || data.step.type }}</b>
      <span v-if="data.count" class="warn" :title="t('graphEditor.pending')">! {{ data.count }}</span>
    </header>
    <div class="summary">{{ data.summary }}</div>
    <footer>
      <span>{{ t('graphEditor.' + data.step.type) }}</span>
      <span>{{ t('graphEditor.' + data.state) }}</span>
    </footer>
    <template v-if="branches(data.step.type)">
      <div class="branches">
        <span>{{ t(data.step.type === 'PARALLEL' ? 'graphEditor.left' : 'graphEditor.yes') }}</span>
        <span>{{ t(data.step.type === 'PARALLEL' ? 'graphEditor.right' : 'graphEditor.no') }}</span>
      </div>
      <Handle id="yes" type="source" :position="Position.Bottom" style="left:25%" />
      <Handle id="no" type="source" :position="Position.Bottom" style="left:75%" />
    </template>
    <Handle v-else-if="data.step.type !== 'END'" type="source" id="out" :position="Position.Bottom" />
  </div>
</template>
<script setup lang="ts">
import { Handle, Position } from '@vue-flow/core'
import { useI18n } from 'vue-i18n'
import { branches, type RunState, type Step } from '@/composables/agent-graph/model'
import NodeBadge from './NodeBadge.vue'
defineProps<{ data: { step: Step; summary: string; count: number; chosen: boolean; state: RunState } }>()
const { t } = useI18n()
</script>
<style scoped>
.graph-step { width:210px; border-radius:14px; padding:10px 12px; background:var(--mc-bg-elevated); color:var(--mc-text-primary); border:1px solid var(--mc-border); box-shadow:var(--mc-shadow-soft); font-size:13px; }
.graph-step.chosen { outline:2px solid var(--mc-primary); }
header,footer,.branches { display:flex; align-items:center; gap:8px; }
header b,.summary { white-space:nowrap; overflow:hidden; text-overflow:ellipsis; }
.summary { font-size:12px; color:var(--mc-text-secondary); margin:6px 0; }
footer,.branches { justify-content:space-between; color:var(--mc-text-tertiary); font-size:11px; }
.warn { margin-left:auto; flex:none; color:var(--el-color-warning); font-weight:700; }
.branches { margin:4px -12px 0; color:var(--mc-primary); }
.branches span { width:50%; text-align:center; }
.graph-step :deep(.vue-flow__handle) { width:12px; height:12px; background:var(--mc-primary); border:2px solid var(--mc-bg-elevated); }
.graph-step :deep(.vue-flow__handle[data-handleid=no]) { background:var(--el-color-warning); }
[data-state=failed] { border-color:var(--el-color-danger); }
[data-state=succeeded] { border-color:var(--el-color-success); }
[data-state=running] { border-color:var(--mc-primary); }
[data-state=waiting] { border-color:var(--el-color-warning); }
</style>
