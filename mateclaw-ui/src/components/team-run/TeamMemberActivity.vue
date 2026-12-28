<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { teamApi, type TeamMemberActivity, type TeamMemberVO } from '@/api'

const props = defineProps<{ teamId: string; rows?: TeamMemberActivity[]; names?: ReadonlyMap<string, string | undefined>; canAct: boolean }>()
const { t } = useI18n()
const members = ref(new Map<string, string>())
const missing = computed(() => (props.rows || []).filter(row =>
  !props.names?.get(row.agentId) && !members.value.has(row.agentId)).map(row => row.agentId).join(','))
watch([() => props.teamId, missing], async ([teamId, ids], _, onCleanup) => {
  if (!ids) return
  let current = true
  onCleanup(() => { current = false })
  try {
    const { data } = await teamApi.get(teamId)
    if (current) members.value = new Map((data.members as TeamMemberVO[]).map(member => [member.agentId, member.name]))
  } catch {
    // The assignment subject remains available when the roster cannot be loaded.
  }
}, { immediate: true })
function memberName(row: TeamMemberActivity) {
  return props.names?.get(row.agentId) || members.value.get(row.agentId) || row.subject
}
function reasonText(reason: string) {
  return reason === 'MODEL_QUEUE_TIMEOUT' ? t('teamRuns.activity.timeout') : reason
}
</script>

<template>
  <div v-for="row in rows" :key="row.taskId" class="member-activity" :data-member-activity="row.state" :data-task-id="row.taskId">
    <strong>{{ t('teamRuns.activity.' + row.state) }} · {{ memberName(row) }}</strong>
    <span v-if="memberName(row) !== row.subject">{{ row.subject }}</span>
    <span v-if="row.retryCount">{{ t('teamRuns.activity.retryCount', { n: row.retryCount }) }}</span>
    <span v-if="row.retryReason">{{ row.state === 'interrupted' ? reasonText(row.retryReason) : t('teamRuns.activity.retryReason', { reason: reasonText(row.retryReason) }) }}</span>
    <small>{{ t(row.state === 'interrupted' ? (canAct ? 'teamRuns.recovery.action' : 'teamRuns.recovery.adminAction') : 'teamRuns.recovery.noAction') }}</small>
  </div>
</template>

<style scoped>
.member-activity { display: flex; align-items: baseline; flex-wrap: wrap; gap: 2px 8px; padding-block: 3px; font-size: 13px; color: var(--mc-text-secondary); overflow-wrap: anywhere; }
.member-activity strong { color: var(--mc-text-primary); font-weight: 600; }
.member-activity small { font-size: 12px; }
</style>
