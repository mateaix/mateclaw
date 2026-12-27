<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRouter } from 'vue-router'
import { teamApi, type ReviewTemplateRole } from '@/api'

const emit = defineEmits<{ created: [] }>()
const { t, locale } = useI18n()
const router = useRouter()
const open = ref(false)
const roles = ref<ReviewTemplateRole[]>([])
const selections = ref<Record<string, string>>({})
const loading = ref(false)
const saving = ref(false)
const error = ref('')
let version = 0
let requestId = ''
const missing = computed(() => roles.value.filter(role => !selections.value[role.key]))
const hireCount = computed(() => Object.values(selections.value).filter(value => value === 'new').length)

function newRequestId() {
  const bytes = crypto.getRandomValues(new Uint8Array(16))
  bytes[6] = (bytes[6] & 15) | 64
  bytes[8] = (bytes[8] & 63) | 128
  const hex = Array.from(bytes, b => b.toString(16).padStart(2, '0')).join('')
  return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-')
}

async function load(preserve = false) {
  const ticket = ++version
  loading.value = true
  if (!preserve) error.value = ''
  try {
    const { data } = await teamApi.reviewTemplate(locale.value)
    if (ticket !== version) return
    roles.value = data
    const next: Record<string, string> = {}
    for (const role of data) {
      const previous = selections.value[role.key]
      const candidate = preserve ? previous : role.suggestedId
      next[role.key] = candidate === 'new' || role.candidates.some(item => item.id === candidate)
        ? candidate! : ''
    }
    selections.value = next
  } catch {
    if (ticket === version) {
      roles.value = []
      error.value = t('reviewTemplate.loadError')
    }
  } finally {
    if (ticket === version) loading.value = false
  }
}

function toggle() {
  if (saving.value) return
  open.value = !open.value
  if (open.value) {
    requestId = newRequestId()
    void load()
  } else {
    version++
  }
}

async function create() {
  if (loading.value || saving.value || !roles.value.length || missing.value.length) return
  const ticket = version
  saving.value = true
  error.value = ''
  try {
    const { data } = await teamApi.createReviewTeam(requestId, { ...selections.value }, locale.value)
    if (ticket !== version) return
    emit('created')
    await router.push({ path: '/chat', query: { teamId: data.id, agentId: data.leadAgentId, action: 'newChat' } })
  } catch (cause) {
    if (ticket !== version) return
    error.value = cause instanceof Error ? cause.message : t('reviewTemplate.createError')
    await load(true)
  } finally {
    saving.value = false
  }
}

watch(locale, () => { if (open.value && !saving.value) void load(true) })
onBeforeUnmount(() => version++)
</script>

<template>
  <section class="review-template mc-surface-card">
    <header>
      <div>
        <small>{{ t('reviewTemplate.label') }}</small>
        <h3>{{ t('reviewTemplate.name') }}</h3>
        <p>{{ t('reviewTemplate.description') }}</p>
      </div>
      <button type="button" :aria-expanded="open" :disabled="saving" @click="toggle">
        {{ t(open ? 'common.cancel' : 'reviewTemplate.open') }}
      </button>
    </header>
    <form v-if="open" @submit.prevent="create">
      <p v-if="loading" role="status">{{ t('common.loading') }}</p>
      <p v-if="error" role="alert">{{ error }}
        <button v-if="!roles.length && !loading" type="button" @click="load()">{{ t('teamRuns.retryLoad') }}</button>
      </p>
      <label v-for="role in roles" :key="role.key">
        <span><strong>{{ role.title }}</strong><small>{{ role.duty }}</small></span>
        <select v-model="selections[role.key]" :aria-label="role.title" :disabled="loading || saving">
          <option value="">{{ t('reviewTemplate.select') }}</option>
          <option v-for="item in role.candidates" :key="item.id" :value="item.id"
            :disabled="Object.entries(selections).some(([key, id]) => key !== role.key && id === item.id)">
            {{ item.name }}
          </option>
          <option value="new">{{ t('reviewTemplate.hire', { role: role.title }) }}</option>
        </select>
      </label>
      <footer v-if="roles.length">
        <span aria-live="polite">
          <template v-if="missing.length">{{ t('reviewTemplate.missing', { role: missing.map(item => item.title).join(' / ') }) }}</template>
          <template v-else-if="hireCount">{{ t('reviewTemplate.newCount', { count: hireCount }) }}</template>
        </span>
        <button type="submit" :disabled="loading || saving || !!missing.length">{{ t(saving ? 'reviewTemplate.creating' : 'reviewTemplate.create') }}</button>
      </footer>
    </form>
  </section>
</template>

<style scoped>
.review-template { padding: 18px 20px; margin-bottom: 16px; }
header, label, footer { display: flex; align-items: center; justify-content: space-between; gap: 16px; }
h3, p { margin: 2px 0; }
h3 { font-size: 16px; }
p, small, footer { color: var(--mc-text-secondary); font-size: 13px; }
form { display: grid; gap: 14px; border-top: 1px solid var(--mc-border); padding-top: 16px; margin-top: 16px; }
label span { display: grid; gap: 4px; font-size: 14px; }
select, button { border: 1px solid var(--mc-border); background: var(--mc-bg-elevated); color: inherit; padding: 8px 12px; border-radius: 8px; font: inherit; font-size: 13px; }
button { cursor: pointer; white-space: nowrap; }
button:disabled { cursor: default; opacity: .5; }
button[type="submit"] { color: white; background: var(--mc-primary); }
select { width: min(100%, 240px); }
@media (max-width: 600px) { label { flex-direction: column; align-items: stretch; gap: 6px; } select { width: 100%; } }
</style>
