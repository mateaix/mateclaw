<template>
  <span class="badge" :data-group="group"><el-icon><component :is="icons[group]" /></el-icon></span>
</template>
<script setup lang="ts">
import { computed } from 'vue'
import { Cpu, Connection, FolderOpened, Operation, SetUp, Switch, Tools, ChatDotRound } from '@element-plus/icons-vue'
import { groups, type Kind } from '@/composables/agent-graph/model'
const props = defineProps<{ kind: Kind }>()
const icons = { base: Switch, ai: Cpu, knowledge: FolderOpened, logic: Connection, data: Operation,
  tools: Tools, interaction: ChatDotRound, reuse: SetUp }
const group = computed(() => (Object.keys(groups) as (keyof typeof groups)[])
  .find(k => (groups[k] as readonly string[]).includes(props.kind)) ?? 'base')
</script>
<style scoped>
.badge { display:inline-grid; place-items:center; width:26px; height:26px; flex:none; border-radius:8px; font-size:16px; background:#526bdf; color:white; }
[data-group="base"] { background:#138779; }
[data-group="ai"] { background:#7958ce; }
[data-group="logic"] { background:#c27521; }
[data-group="tools"] { background:#5d6b82; }
[data-group="interaction"] { background:#b65581; }
[data-group="knowledge"] { background:#167f9c; }
[data-group="reuse"] { background:#397f46; }
</style>
