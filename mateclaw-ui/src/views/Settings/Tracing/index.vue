<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { agentApi, tracingApi, type TracingSettings } from '@/api'
import { useWorkspaceStore } from '@/stores/useWorkspaceStore'

const workspace = useWorkspaceStore()
const { t } = useI18n()
const labels = ['title', 'chat', 'llm', 'reasoning', 'tools', 'mcp'] as const
const agents = ref<{ id: string; name: string }[]>([])
const draft = ref<TracingSettings>()
const secret = ref('')
const saved = ref<{ host: string; publicKey: string }>()
const loading = ref(false)
const pending = ref<'test' | 'save'>()
let epoch = 0

const keepSecret = computed(() => draft.value?.hasSecret && saved.value &&
  draft.value.host.trim().replace(/\/+$/, '') === saved.value.host &&
  draft.value.publicKey.trim() === saved.value.publicKey)

function show(value: TracingSettings) {
  secret.value = ''
  saved.value = { host: value.host, publicKey: value.publicKey }
  const available = new Set(agents.value.map(agent => String(agent.id)))
  draft.value = { ...value, agentIds: value.agentIds.map(String).filter(id => available.has(id)) }
}

async function load() {
  const request = ++epoch
  secret.value = ''
  agents.value = []
  saved.value = undefined
  draft.value = undefined
  pending.value = undefined
  const id = workspace.currentWorkspaceId
  loading.value = !!id
  if (!id) return
  try {
    const [config, list] = await Promise.all([tracingApi.get(id), agentApi.list()])
    if (request !== epoch || String(config.data.workspaceId) !== id) return
    agents.value = list.data.filter((agent: { workspaceId?: string }) =>
      agent.workspaceId == null || String(agent.workspaceId) === id)
    show(config.data)
  } catch {
    if (request === epoch) draft.value = undefined
  } finally {
    if (request === epoch) loading.value = false
  }
}

watch(() => workspace.currentWorkspaceId, load, { immediate: true })
onBeforeUnmount(() => { epoch++ })

async function submit(action: 'test' | 'save') {
  const request = epoch
  if (!draft.value || pending.value || String(draft.value.workspaceId) !== workspace.currentWorkspaceId) return
  const { workspaceId, version, enabled, host, publicKey, agentScope, agentIds, content } = draft.value
  if ((enabled || action === 'test' || host || publicKey || secret.value) &&
      (!host.trim() || !publicKey.trim() || (!keepSecret.value && !secret.value.trim()))) {
    ElMessage.warning(t('settings.tracing.required'))
    return
  }
  const data = { workspaceId, version, enabled, host, publicKey, secretKey: secret.value,
    agentScope, agentIds: agentScope === 'ALL' ? [] : agentIds, content }
  pending.value = action
  try {
    if (action === 'save') {
      const result = await tracingApi.save(data)
      if (request !== epoch) return
      show(result.data)
      ElMessage.success(t('settings.tracing.saved'))
    } else {
      const { data: result } = await tracingApi.test(data)
      if (request !== epoch) return
      if (result.success) ElMessage.success(t('settings.tracing.connected', { ms: result.elapsedMs }))
      else ElMessage.error(t('settings.tracing.failed', { status: result.status || t('settings.tracing.network') }))
    }
  } catch (err) {
    if (request === epoch) {
      const error = err as { code?: number; response?: { status?: number } }
      const code = error.code ?? error.response?.status
      ElMessage.error(t(code === 409 ? 'settings.tracing.conflict' : 'settings.tracing.invalid'))
    }
  } finally {
    if (request === epoch) pending.value = undefined
  }
}
</script>

<template>
  <section v-loading="loading" class="tracing">
    <h2>{{ t('settings.tracing.title') }} · {{ workspace.currentWorkspace?.name }}</h2>
    <p>{{ t('settings.tracing.description') }}</p>
    <el-form v-if="draft" label-position="top" :disabled="!!pending" @submit.prevent="submit('save')">
      <div class="panel">
        <el-switch v-model="draft.enabled" :active-text="t('settings.tracing.enabled')" />
        <el-form-item :label="t('settings.tracing.host')">
          <el-input v-model="draft.host" placeholder="https://cloud.langfuse.com" autocomplete="off" />
        </el-form-item>
        <el-form-item label="Project ID / Public Key">
          <el-input v-model="draft.publicKey" placeholder="Project ID / pk-lf-…" autocomplete="off" />
        </el-form-item>
        <el-form-item label="Secret Key">
          <el-input v-model="secret" type="password" autocomplete="new-password"
                    :placeholder="keepSecret ? t('settings.tracing.retained') : 'sk-lf-…'" />
        </el-form-item>
        <p>{{ t('settings.tracing.rotation') }}</p>
      </div>
      <div class="panel">
        <h3>{{ t('settings.tracing.scope') }}</h3>
        <el-radio-group v-model="draft.agentScope">
          <el-radio value="ALL">{{ t('settings.tracing.all') }}</el-radio>
          <el-radio value="SELECTED">{{ t('settings.tracing.selected') }}</el-radio>
        </el-radio-group>
        <template v-if="draft.agentScope === 'SELECTED'">
          <el-select v-model="draft.agentIds" multiple filterable :placeholder="t('settings.tracing.choose')">
            <el-option v-for="agent in agents" :key="agent.id" :label="agent.name" :value="String(agent.id)" />
          </el-select>
          <p v-if="!draft.agentIds.length">{{ t('settings.tracing.none') }}</p>
        </template>
      </div>
      <div class="panel">
        <h3>{{ t('settings.tracing.content') }}</h3>
        <p>{{ t('settings.tracing.privacy') }}</p>
        <div class="options">
          <el-checkbox v-for="key in labels" :key="key" v-model="draft.content[key]">
            {{ t('settings.tracing.' + (key === 'title' ? 'conversationTitle' : key)) }}
          </el-checkbox>
        </div>
      </div>
      <div class="actions">
        <el-button type="primary" native-type="submit" :loading="pending === 'save'">{{ t('settings.tracing.save') }}</el-button>
        <el-button :loading="pending === 'test'" @click="submit('test')">{{ t('settings.tracing.test') }}</el-button>
        <el-button text @click="load">{{ t('settings.tracing.reload') }}</el-button>
        <p>{{ t('settings.tracing.probe') }}</p>
      </div>
    </el-form>
    <div v-else-if="!loading">
      <p>{{ t('settings.tracing.unavailable') }}</p>
      <el-button @click="load">{{ t('settings.tracing.reload') }}</el-button>
    </div>
  </section>
</template>

<style scoped>
.tracing { max-width: 800px; padding: 24px; min-height: 200px; color: var(--mc-text-primary); }
h2 { margin: 0; font-size: 20px; }
h3 { margin: 0 0 8px; font-size: 15px; }
p { margin: 8px 0; font-size: 13px; line-height: 1.6; color: var(--mc-text-secondary); }
.panel { margin: 18px 0; padding: 18px; border: 1px solid var(--mc-border); border-radius: 12px; background: var(--mc-bg-elevated); }
.el-form-item { margin: 14px 0 0; }
.options { display: grid; grid-template-columns: repeat(auto-fit, minmax(215px, 1fr)); }
.actions { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; }
.actions .el-button { margin: 0; }
@media (max-width: 600px) { .tracing { padding: 12px; } }
</style>
