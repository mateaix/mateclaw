<template>
  <div class="agent-model-picker">
    <ModelPicker
      :model-value="modelValue ?? null"
      :models="options"
      :placeholder="modelValue || t('agents.fields.modelGlobalDefault')"
      :clearable="false"
      @update:model-value="emit('update:modelValue', String($event ?? ''))"
    />
    <button v-if="modelValue" type="button" @click="emit('update:modelValue', '')">
      {{ t('agents.fields.modelGlobalDefault') }}
    </button>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import ModelPicker from '@/components/common/ModelPicker.vue'
import { agentModelPin } from '@/utils/agentModelPin'

const props = defineProps<{
  modelValue?: string
  models: Array<{ provider: string; modelName: string; name: string }>
}>()
const emit = defineEmits<{ 'update:modelValue': [value: string] }>()
const { t } = useI18n()

// Only the primary picker uses provider-qualified IDs. Fallback preferences need database IDs.
const options = computed(() => props.models.map(model => ({ ...model, id: agentModelPin(model) })))
</script>

<style scoped>
.agent-model-picker { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 8px; }
.agent-model-picker > button { color: var(--mc-primary); background: none; border: none; cursor: pointer; font-size: 12px; }
</style>
