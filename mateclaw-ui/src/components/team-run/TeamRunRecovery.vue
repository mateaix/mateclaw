<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { teamApi, type InterruptedTeamTask, type TeamTaskVO } from '@/api'

const props = defineProps<{ task: InterruptedTeamTask & { teamId: string; runId: string }; canRecover: boolean }>()
const emit = defineEmits<{ refresh: [applied: boolean] }>()
const { t } = useI18n()
const name = ref('')
const revision = ref<number>()
const information = ref('')
const busy = ref(false)
const sent = ref(false)
const error = ref('')
async function load() {
  error.value = ''
  try {
    const response = await teamApi.getTask(props.task.teamId, props.task.id)
    const detail: TeamTaskVO = response.data.task
    name.value = detail.assigneeName || ''
    if (detail.task.status === props.task.status && detail.task.conversationId === props.task.conversationId) {
      revision.value = Number(JSON.parse(detail.task.metadata || '{}').recoveryRevision || 0)
    } else {
      error.value = t('teamRuns.recovery.changed')
      emit('refresh', false)
    }
  } catch {
    error.value = t('teamRuns.loadError')
  }
}
onMounted(load)
async function recover() {
  if (busy.value || sent.value || revision.value == null) return
  busy.value = true
  error.value = ''
  try {
    await teamApi.recoverTask(props.task.teamId, props.task.id, props.task.runId, revision.value, information.value.trim())
    sent.value = true
    emit('refresh', true)
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : t('teamRuns.loadError')
    emit('refresh', false)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <section class="recovery" :aria-label="t('teamRuns.recovery.title')">
    <strong>{{ name || t('teamRuns.recovery.member') }} · {{ task.subject }}</strong>
    <span>{{ task.reason === 'MODEL_QUEUE_TIMEOUT' ? t('teamRuns.activity.timeout') : task.reason || t('teamRuns.recovery.' + task.status) }}</span>
    <span v-if="sent" role="status">{{ t('teamRuns.recovery.sent') }}</span>
    <form v-else-if="canRecover && revision != null" @submit.prevent="recover">
      <input v-model="information" maxlength="2000" :aria-label="t('teamRuns.recovery.input')" :placeholder="t('teamRuns.recovery.input')">
      <button type="submit" class="btn-secondary" :disabled="busy">{{ t(information.trim() ? 'teamRuns.recovery.resume' : 'teamRuns.recovery.retry') }}</button>
    </form>
    <span v-if="error" role="alert">{{ error }}
      <button v-if="revision == null" type="button" @click="load">{{ t('teamRuns.recovery.reload') }}</button>
    </span>
  </section>
</template>

<style scoped>
.recovery { display: grid; gap: 5px; padding: 10px 14px; border-top: 1px solid var(--mc-border); font-size: 13px; overflow-wrap: anywhere; }
.recovery span { color: var(--mc-text-secondary); }
form { display: flex; flex-wrap: wrap; gap: 6px; }
input { flex: 1 1 12em; min-width: 0; padding: 5px 8px; border: 1px solid var(--mc-border); border-radius: 4px; color: inherit; background: transparent; }
</style>
