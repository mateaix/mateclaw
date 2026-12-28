<script setup lang="ts">
import { computed, ref } from 'vue'
import { newRequestId } from '@/utils/newRequestId'
import { useI18n } from 'vue-i18n'
import { teamRunApi, type TeamStaffingOptions } from '@/api'

const props = defineProps<{ runId: string; subject: string }>()
const emit = defineEmits<{ refresh: [applied: boolean] }>()
const { t } = useI18n()
const open = ref(false)
const busy = ref(false)
const saved = ref(false)
const error = ref('')
const options = ref<TeamStaffingOptions>()
const employee = ref('')
const chosen = computed(() => options.value?.employees.find(item => item.id === employee.value))
let requestId = ''

async function load() {
  open.value = true
  busy.value = true
  error.value = ''
  try {
    const response = await teamRunApi.staffing(props.runId, props.subject)
    options.value = response.data
    employee.value = options.value?.suggestedId || ''
  } catch {
    error.value = t('teamRuns.loadError')
  } finally {
    busy.value = false
  }
}

async function assign() {
  if (busy.value || !employee.value) return
  busy.value = true
  error.value = ''
  try {
    requestId ||= newRequestId()
    await teamRunApi.assign(props.runId, props.subject, employee.value, requestId)
    saved.value = true
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : t('teamRuns.loadError')
  } finally {
    busy.value = false
    emit('refresh', saved.value)
  }
}
</script>

<template>
  <section v-if="!saved" class="staffing" :aria-label="subject">
    <button type="button" class="staffing-link" :aria-expanded="open" :disabled="busy"
      @click="open ? (open = false) : load()">{{ t('teamRuns.assignSlot', { subject }) }}</button>
    <div v-if="open" class="staffing-form">
      <template v-if="options">
        <strong>{{ options.role.title }}</strong>
        <span class="duty">{{ options.role.duty }}</span>
        <details v-if="options.division.length > 1">
          <summary>{{ t('teamRuns.viewDivision') }}</summary>
          <dl>
            <template v-for="slot in options.division" :key="slot.subject">
              <dt>{{ slot.title }} · {{ slot.assignee || t('teamRuns.vacant') }}</dt>
              <dd>{{ slot.duty }}</dd>
            </template>
          </dl>
        </details>
        <select v-model="employee" :aria-label="t('teamRuns.selectEmployee')" :disabled="busy" @change="requestId = ''">
          <option disabled value="">{{ t('teamRuns.selectEmployee') }}</option>
          <option v-for="person in options.employees" :key="person.id" :value="person.id">
            {{ person.name }} · {{ t(person.onTeam ? 'teamRuns.inTeam' : 'teamRuns.availableEmployee') }}
          </option>
          <option value="new">{{ t('teamRuns.hireEmployee', { role: options.role.title }) }}</option>
        </select>
        <span v-if="chosen?.duty" class="duty">{{ chosen.duty }}</span>
        <button class="btn-secondary" type="button" :disabled="busy || !employee" @click="assign">
          {{ t(employee === 'new' ? 'teamRuns.hireAndAssign' : 'teamRuns.assignEmployee') }}
        </button>
      </template>
      <span v-else-if="busy" role="status">{{ t('teamRuns.loading') }}</span>
      <span v-if="error" role="alert">{{ error }}</span>
      <button v-if="error && !options" class="staffing-link" type="button" @click="load">{{ t('teamRuns.retryLoad') }}</button>
    </div>
  </section>
</template>

<style scoped>
.staffing { padding: 4px 14px 8px; }
.staffing-link { border: 0; background: transparent; padding: 3px 0; color: var(--mc-primary); cursor: pointer; font: inherit; font-size: 13px; text-align: start; }
.staffing-form { display: grid; justify-items: start; gap: 6px; padding: 8px 0; font-size: 13px; }
.staffing-form select { font: inherit; max-width: 100%; padding: 5px; }
.staffing-form summary { cursor: pointer; }
.staffing-form dl { margin: 8px 0; }
.staffing-form dd { margin: 2px 0 6px; color: var(--mc-text-secondary); }
.duty { color: var(--mc-text-secondary); white-space: pre-line; overflow-wrap: anywhere; }
</style>
