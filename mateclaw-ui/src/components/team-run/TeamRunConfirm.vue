<script setup lang="ts">
import { ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { teamRunApi } from '@/api'

const props = defineProps<{ runId: string }>()
const emit = defineEmits<{ refresh: [applied: boolean] }>()
const { t } = useI18n()
const busy = ref(false)
const saved = ref(false)
const failed = ref(false)

async function confirm() {
  if (busy.value || saved.value) return
  busy.value = true
  failed.value = false
  try {
    await teamRunApi.confirmDispatch(props.runId)
    saved.value = true
  } catch {
    failed.value = true
  } finally {
    busy.value = false
    emit('refresh', saved.value)
  }
}
</script>

<template>
  <button v-if="!saved" type="button" class="btn-secondary" :disabled="busy" @click="confirm">
    {{ t('teamRuns.confirmDispatch') }}
  </button>
  <span v-if="failed" role="alert">{{ t('teamRuns.retryLoad') }}</span>
</template>
