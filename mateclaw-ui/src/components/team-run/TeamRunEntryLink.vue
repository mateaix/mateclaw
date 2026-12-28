<script setup lang="ts">
import { computed } from 'vue'
import TeamMemberActivity from './TeamMemberActivity.vue'
import TeamRunEntryActions from './TeamRunEntryActions.vue'
import { useI18n } from 'vue-i18n'
import type { TeamRunEntry } from '@/api'

const props = defineProps<{ entry: TeamRunEntry; canAct: boolean; showTitle?: boolean; names?: ReadonlyMap<string, string | undefined> }>()
const emit = defineEmits<{ refresh: [applied: boolean] }>()
const linkedAttention = computed(() => props.entry.attention.filter(subject =>
  !props.canAct || !(props.entry.interruptedTasks?.some(task => task.subject === subject)
    || props.entry.vacantSubjects?.includes(subject) || subject === props.entry.dispatchQuestion)))
const otherRetries = computed(() => props.entry.retrying.filter(subject =>
  !props.entry.memberActivity?.some(row => row.subject === subject && row.state !== 'interrupted')))
const { t } = useI18n()
</script>

<template>
  <RouterLink class="entry-link" :data-progress-link="entry.id" :title="entry.title"
    :to="{ path: '/chat', query: { teamId: entry.teamId, agentId: entry.leadAgentId, conversationId: entry.leadConversationId, historyRunId: entry.id } }">
    <strong v-if="showTitle">{{ entry.title }}</strong>
    <span v-if="linkedAttention.length">{{ t(canAct ? 'teamRuns.recovery.action' : 'teamRuns.recovery.adminAction') }} · {{ linkedAttention.join(' / ') }}</span>
    <TeamMemberActivity :team-id="entry.teamId" :rows="entry.memberActivity" :names="names" :can-act="canAct" />
    <span v-if="otherRetries.length">{{ t('teamRuns.recovery.retrying') }} · {{ otherRetries.join(' / ') }}</span>
    <span v-if="entry.hasConclusion">{{ t(entry.status === 'partial' ? 'teamRuns.quality.partial' : 'teamRuns.recovery.conclusion') }}</span>
    <span v-if="showTitle && !entry.memberActivity?.length && !entry.attention.length && !entry.retrying.length && !entry.hasConclusion">{{ t(`teamRuns.status.${entry.status}`) }}</span>
    <span v-else-if="!entry.memberActivity?.length && !linkedAttention.length && !entry.retrying.length && !entry.hasConclusion && (!showTitle || !entry.attention.length)">{{ t('teamRuns.recovery.viewCard') }}</span>
  </RouterLink>
  <TeamRunEntryActions v-if="canAct" :entry="entry" @refresh="emit('refresh', $event)" />
</template>

<style scoped>
.entry-link { display: grid; gap: 3px; min-width: 0; padding: 6px 0; color: var(--mc-text-secondary); font-size: 13px; text-decoration: none; overflow-wrap: anywhere; }
.entry-link strong { color: var(--mc-text-primary); font-weight: 600; }
.entry-link:hover, .entry-link:focus-visible { text-decoration: underline; }
</style>
