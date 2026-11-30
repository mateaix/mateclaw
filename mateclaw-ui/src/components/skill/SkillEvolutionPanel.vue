<template>
  <section class="evolution-panel">
    <div class="evolution-header">
      <div>
        <h4>{{ t('skills.evolution.title') }}</h4>
        <span class="origin-label">{{ t(`skills.evolution.origins.${source}`) }}</span>
      </div>
      <button type="button" data-test="lock" :disabled="busy" :aria-pressed="locked" @click="toggleLock">
        <SkillLineIcon name="lock" :size="14" />
        {{ t(locked ? 'skills.evolution.unlock' : 'skills.evolution.lock') }}
      </button>
    </div>
    <p class="evolution-hint">{{ t(locked ? 'skills.evolution.lockedHint' : 'skills.evolution.unlockedHint') }}</p>
    <p v-if="error" role="alert" class="evolution-error">{{ error }}</p>
    <details class="suggestion-list" :open="suggestions.some(s => s.status === 'pending')">
      <summary>{{ t('skills.evolution.suggestions') }} <span>({{ suggestions.length }})</span></summary>
      <p v-if="loading" class="evolution-hint">{{ t('common.loading') }}</p>
      <p v-else-if="!suggestions.length" class="evolution-hint">{{ t('skills.evolution.empty') }}</p>
      <article v-for="suggestion in suggestions" :key="suggestion.id" class="suggestion">
        <div class="suggestion-heading"><strong>{{ suggestion.reason }}</strong><span>{{ t(`skills.evolution.status.${suggestion.status}`) }}</span></div>
        <div class="suggestion-meta"><code>{{ suggestion.action }}</code><span v-if="suggestion.filePath">{{ suggestion.filePath }}</span><time>{{ suggestion.createTime }}</time></div>
        <details v-if="suggestion.oldText"><summary>{{ t('skills.evolution.original') }}</summary><pre>{{ suggestion.oldText }}</pre></details>
        <pre v-if="suggestion.content || suggestion.newText">{{ suggestion.content || suggestion.newText }}</pre>
        <div v-if="suggestion.status === 'pending'" class="suggestion-actions">
          <button v-if="suggestion.applicable" type="button" data-test="apply" :disabled="busy || locked" :title="locked ? t('skills.evolution.unlockFirst') : ''" @click="decide(suggestion, 'apply')">{{ t('skills.evolution.apply') }}</button>
          <button type="button" data-test="dismiss" :disabled="busy" @click="decide(suggestion, 'dismiss')">{{ t('skills.evolution.dismiss') }}</button>
          <span v-if="locked && suggestion.applicable" class="evolution-hint">{{ t('skills.evolution.unlockFirst') }}</span>
        </div>
      </article>
    </details>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { skillApi, type SkillEvolutionSuggestion } from '@/api'
import type { Skill } from '@/types'
import { mcConfirm } from '@/components/common/useConfirm'
import SkillLineIcon from './SkillLineIcon.vue'

const props = defineProps<{ skill: Skill }>()
const emit = defineEmits<{ updated: [skill: Skill] }>()
const { t } = useI18n()
const locked = ref(!!props.skill.locked), busy = ref(false), loading = ref(false), error = ref('')
const suggestions = ref<SkillEvolutionSuggestion[]>([])
const source = computed(() => props.skill.builtin ? 'builtin' : ['agent', 'routine'].includes(props.skill.origin || '') ? 'autonomous' : 'human')
let revision = 0, disposed = false
const owns = (owner: string, request: number) => !disposed && request === revision && owner === String(props.skill.id)
const errorText = (e: unknown) => typeof e === 'string' ? e : (e as Error)?.message || t('skills.evolution.failed')

watch(() => props.skill.locked, value => { locked.value = !!value })
watch(() => String(props.skill.id), () => {
  revision++; locked.value = !!props.skill.locked; suggestions.value = []; busy.value = false; error.value = ''
  void load()
}, { immediate: true, flush: 'sync' })
onBeforeUnmount(() => { disposed = true; revision++ })

async function load() {
  const owner = String(props.skill.id), request = revision
  loading.value = true
  try {
    const response: any = await skillApi.suggestions(owner)
    if (owns(owner, request)) suggestions.value = Array.isArray(response?.data) ? response.data : []
  } catch (e) { if (owns(owner, request)) error.value = errorText(e) }
  finally { if (owns(owner, request)) loading.value = false }
}

async function toggleLock() {
  if (busy.value) return
  const owner = String(props.skill.id), request = revision, next = !locked.value
  busy.value = true; error.value = ''
  try {
    const response: any = await skillApi.setLocked(owner, next)
    if (!owns(owner, request)) return
    locked.value = response?.data?.locked ?? next
    emit('updated', { ...props.skill, ...response?.data, locked: locked.value })
  } catch (e) { if (owns(owner, request)) error.value = errorText(e) }
  finally { if (owns(owner, request)) busy.value = false }
}

async function decide(suggestion: SkillEvolutionSuggestion, action: 'apply' | 'dismiss') {
  if (busy.value || (action === 'apply' && (locked.value || !suggestion.applicable))) return
  const owner = String(props.skill.id), request = revision
  busy.value = true; error.value = ''
  try {
    if (action === 'apply' && !await mcConfirm({ title: t('skills.evolution.apply'), message: t('skills.evolution.applyConfirm'), tone: 'danger' })) return
    if (!owns(owner, request)) return
    if (action === 'apply') await skillApi.applySuggestion(owner, suggestion.id)
    else await skillApi.dismissSuggestion(owner, suggestion.id)
    if (!owns(owner, request)) return
    await load()
    if (action === 'apply' && owns(owner, request)) {
      const response: any = await skillApi.get(owner)
      if (owns(owner, request) && response?.data) emit('updated', response.data)
    }
  } catch (e) { if (owns(owner, request)) error.value = errorText(e) }
  finally { if (owns(owner, request)) busy.value = false }
}
</script>

<style scoped>
.evolution-panel { padding-bottom: 20px; margin-bottom: 20px; border-bottom: 1px solid var(--mc-border); }
.evolution-header, .suggestion-heading, .suggestion-actions, .suggestion-meta { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.evolution-header, .suggestion-heading { justify-content: space-between; }
h4 { margin: 0 0 5px; font-size: 13px; font-weight: 600; }
.origin-label, .suggestion-heading span, .suggestion-meta { font-size: 11px; color: var(--mc-text-tertiary); }
.evolution-hint { color: var(--mc-text-secondary); font-size: 12px; line-height: 1.6; margin: 8px 0; }
button { display: inline-flex; align-items: center; gap: 6px; padding: 6px 10px; border: 1px solid var(--mc-border); border-radius: 6px; background: var(--mc-bg); color: var(--mc-text-primary); font-size: 12px; cursor: pointer; }
button:hover { border-color: var(--mc-text-tertiary); }
button:disabled { opacity: .45; cursor: default; }
.evolution-error { color: var(--mc-danger); font-size: 12px; overflow-wrap: anywhere; }
summary { cursor: pointer; font-size: 12px; color: var(--mc-text-secondary); }
.suggestion { border: 1px solid var(--mc-border); border-radius: 8px; padding: 12px; margin-top: 10px; }
.suggestion-heading { font-size: 12px; }
.suggestion-meta { margin: 8px 0; overflow-wrap: anywhere; }
pre { white-space: pre-wrap; overflow-wrap: anywhere; font-size: 12px; line-height: 1.6; background: var(--mc-bg); padding: 10px; border-radius: 6px; max-height: 240px; overflow: auto; }
</style>
