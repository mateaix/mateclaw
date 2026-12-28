<script setup lang="ts">
import { useI18n } from 'vue-i18n'
import type { TeamRunEntry } from '@/api'

defineProps<{ entry: TeamRunEntry; canAct: boolean; showTitle?: boolean }>()
const { t } = useI18n()
</script>

<template>
  <RouterLink class="entry-link" :data-progress-link="entry.id" :title="entry.title"
    :to="{ path: '/chat', query: { teamId: entry.teamId, agentId: entry.leadAgentId, conversationId: entry.leadConversationId, historyRunId: entry.id } }">
    <strong v-if="showTitle">{{ entry.title }}</strong>
    <span v-if="entry.attention.length">{{ t(canAct ? 'teamRuns.recovery.action' : 'teamRuns.recovery.adminAction') }} · {{ entry.attention.join(' / ') }}</span>
    <span v-if="entry.retrying.length">{{ t('teamRuns.recovery.retrying') }} · {{ entry.retrying.join(' / ') }}</span>
    <span v-if="entry.hasConclusion">{{ t(entry.status === 'partial' ? 'teamRuns.quality.partial' : 'teamRuns.recovery.conclusion') }}</span>
    <span v-if="!entry.attention.length && !entry.retrying.length && !entry.hasConclusion">{{ t('teamRuns.recovery.viewCard') }}</span>
  </RouterLink>
</template>

<style scoped>
.entry-link { display: grid; gap: 3px; min-width: 0; padding: 6px 0; color: var(--mc-text-secondary); font-size: 13px; text-decoration: none; overflow-wrap: anywhere; }
.entry-link strong { color: var(--mc-text-primary); font-weight: 600; }
.entry-link:hover, .entry-link:focus-visible { text-decoration: underline; }
</style>
