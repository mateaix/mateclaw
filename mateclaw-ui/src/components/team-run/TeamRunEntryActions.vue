<script setup lang="ts">
import { ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import type { TeamRunEntry } from '@/api'
import TeamRunStaffing from './TeamRunStaffing.vue'
import TeamRunConfirm from './TeamRunConfirm.vue'
import TeamRunRecovery from './TeamRunRecovery.vue'

const props = defineProps<{ entry: TeamRunEntry }>()
const emit = defineEmits<{ refresh: [applied: boolean] }>()
const { t } = useI18n()
const selected = ref('')
watch(() => props.entry.interruptedTasks, tasks => {
  if (!tasks?.some(task => task.id === selected.value)) selected.value = ''
})
</script>

<template>
  <TeamRunStaffing v-for="subject in entry.vacantSubjects" :key="entry.id + '/' + subject"
    :run-id="entry.id" :subject="subject" @refresh="emit('refresh', $event)" />
  <details v-if="entry.dispatchQuestion" class="dispatch-question" :open="!entry.vacantSubjects?.length">
    <summary>{{ t('teamRuns.dispatchDecision') }}</summary>
    <div class="decision-body">
      <span>{{ entry.dispatchQuestion }}</span>
      <TeamRunConfirm :key="entry.id + '/' + entry.dispatchQuestion" :run-id="entry.id" @refresh="emit('refresh', $event)" />
    </div>
  </details>
  <div v-for="task in entry.interruptedTasks" :key="task.id">
    <button type="button" class="open-task" :aria-expanded="selected === task.id"
      @click="selected = selected === task.id ? '' : task.id">{{ t('teamRuns.recovery.action') }} · {{ task.subject }}</button>
    <TeamRunRecovery v-if="selected === task.id" :key="[task.id, task.status, task.conversationId].join('/')"
      :task="{ ...task, teamId: entry.teamId, runId: entry.id }" can-recover @refresh="emit('refresh', $event)" />
  </div>
</template>

<style scoped>
.staffing { padding: 4px 0; }
.dispatch-question { font-size: 13px; padding: 6px 0; overflow-wrap: anywhere; }
.dispatch-question summary { cursor: pointer; color: var(--mc-text-secondary); }
.decision-body { display: grid; justify-items: start; gap: 8px; max-width: 76ch; padding: 10px 0 2px; line-height: 1.65; }

.open-task { padding: 6px 0; border: 0; background: transparent; color: var(--mc-text-primary); font: inherit; font-size: 13px; text-align: start; cursor: pointer; overflow-wrap: anywhere; }
.open-task::after { content: ''; display: inline-block; width: 5px; height: 5px; margin: 0 4px 2px 8px; border-right: 1px solid; border-bottom: 1px solid; transform: rotate(45deg); }
.open-task[aria-expanded="true"]::after { transform: rotate(225deg); }
.open-task:hover, .open-task:focus-visible { text-decoration: underline; }
</style>
