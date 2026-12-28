<template>
  <nav class="chat-tabs" :class="{ compact }" :aria-label="t('chat.conversations')">
    <button :aria-pressed="!chat.active" :title="t('graphChat.agents')" @click="chat.active && emit('agents')">
      <el-icon><User /></el-icon><span v-if="!compact">{{ t('graphChat.agents') }}</span>
      <i v-if="chat.agentUnread" />
    </button>
    <button :aria-pressed="chat.active" :title="t('agentGraph.title')" @click="!chat.active && chat.show(chat.selected)">
      <el-icon><Share /></el-icon><span v-if="!compact">{{ t('agentGraph.title') }}</span>
      <i v-if="chat.unread" />
    </button>
  </nav>
</template>
<script setup lang="ts">
import { Share, User } from '@element-plus/icons-vue'
import { useI18n } from 'vue-i18n'
import type { GraphChat } from '@/composables/agent-graph/useGraphChat'
defineProps<{chat:GraphChat; compact:boolean}>()
const emit = defineEmits<{agents:[]}>()
const { t } = useI18n()
</script>
<style scoped>
.chat-tabs { display:flex; margin:10px 12px 6px; background:var(--mc-bg-muted); padding:3px; border-radius:11px; gap:3px; }
button { position:relative; display:flex; flex:1; align-items:center; justify-content:center; gap:6px; font-weight:600; font-size:13px; padding:8px 3px; color:var(--mc-text-secondary); cursor:pointer; border-radius:8px; }
button[aria-pressed=true] { background:var(--mc-panel-raised); color:var(--mc-accent); box-shadow:0 1px 3px #0001; }
.compact { flex-direction:column; margin:8px 6px; }
i:not(.el-icon) { position:absolute; right:5px; top:5px; width:6px; height:6px; border-radius:50%; background:var(--mc-accent); }
</style>
