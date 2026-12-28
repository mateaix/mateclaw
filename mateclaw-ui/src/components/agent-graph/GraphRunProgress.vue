<template>
  <article>
    <div class="question">{{ turn.question }}</div>
    <div class="status" :class="{ failed:['FAILED','TIMEOUT'].includes(turn.status) }">
      <el-icon v-if="turn.status === 'RUNNING'" class="is-loading"><Loading /></el-icon>
      <el-icon v-else><Share /></el-icon>
      {{ t('graphRun.status.' + turn.status) }}
      <span v-if="turn.status === 'RUNNING' && progress">{{ t('graphChat.steps', { count:progress }) }}</span>
    </div>
    <details v-if="turn.intermediate.length || turn.runId">
      <summary>{{ t('graphChat.details') }}</summary>
      <small>#{{ turn.runId }} · {{ t('graphChat.turn') }} {{ turn.turn }}</small>
      <p v-for="(message,i) in turn.intermediate" :key="i">
        <b>{{ t('graphChat.' + message.type) }}</b>
        {{ message.type === 'decision' ? t(message.text === 'yes' ? 'graphRun.approve' : 'graphRun.reject') : message.text }}
      </p>
    </details>
    <div v-if="turn.status === 'RUNNING'" class="partial">
      <p v-for="(message,i) in turn.intermediate.filter(m => m.type === 'output')" :key="i">{{ message.text }}</p>
    </div>
    <div v-if="html" class="markdown-body answer" v-html="html"></div>
    <div v-if="turn.waitId" class="prompt">{{ turn.intermediate.at(-1)?.text }}</div>
    <p v-if="turn.status === 'FAILED' || turn.status === 'TIMEOUT'" class="failed">{{ t('graphChat.failed') }}</p>
  </article>
</template>
<script setup lang="ts">
import { Loading, Share } from '@element-plus/icons-vue'
import { useI18n } from 'vue-i18n'
import { useStreamingMarkdown } from '@/composables/useStreamingMarkdown'
import type { GraphTurn } from '@/api/agentGraphChat'
const props = defineProps<{turn:GraphTurn; progress:number}>()
const { t } = useI18n()
const { html } = useStreamingMarkdown(() => props.turn.answer || '', () => props.turn.status === 'RUNNING')
</script>
<style scoped>
article { margin:16px auto 32px; font-size:14px; line-height:1.7; overflow-wrap:anywhere; }
.question,.prompt,.partial p,details p { white-space:pre-wrap; }
.question { margin:0 0 18px auto; width:fit-content; max-width:85%; padding:10px 15px; border-radius:16px 16px 4px 16px; background:color-mix(in srgb,var(--mc-accent) 11%,var(--mc-panel-raised)); }
.status { font-weight:600; color:var(--mc-accent); display:flex; gap:7px; align-items:center; font-size:13px; }
details { color:var(--mc-text-secondary); font-size:12px; margin:6px 0 10px; }
summary { cursor:pointer; width:fit-content; }
small { user-select:all; }
details p,.prompt { padding:8px 12px; background:var(--mc-bg-muted); border-radius:10px; margin:5px 0; }
.failed { color:var(--el-color-danger); }
.answer { overflow:auto; }
.answer :deep(pre) { overflow:auto; background:var(--mc-bg-muted); border-radius:10px; padding:10px; }
.answer :deep(a) { color:var(--mc-accent); }
.answer :deep(ul),.answer :deep(ol) { padding-left:22px; list-style:revert; }
</style>
