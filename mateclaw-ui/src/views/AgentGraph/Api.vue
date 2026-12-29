<template>
  <div class="mc-page-shell">
    <div class="mc-page-frame">
      <div class="mc-page-inner api-page">
        <header class="mc-page-header">
          <div>
            <el-button link :icon="ArrowLeft" @click="router.push('/workflows')">{{ tr('back') }}</el-button>
            <h1 class="mc-page-title">{{ tr('title') }} · {{ name || graph }}</h1>
            <p class="mc-page-desc">{{ tr('hint') }}</p>
          </div>
          <el-switch :model-value="settings?.enabled" :disabled="busy || !settings" :active-text="tr('title')"
            @change="v => mutate(() => graphKeys.toggle(graph, !!v))" />
        </header>
        <p v-if="error" role="alert">{{ error }}</p>
        <section class="mc-surface-card">
          <div class="row">
            <h2>{{ tr('keys') }}</h2>
            <el-button :icon="Refresh" :disabled="busy" @click="load">{{ tr('refresh') }}</el-button>
            <el-button type="primary" :icon="Plus" :disabled="busy || !settings" @click="open">{{ tr('new') }}</el-button>
          </div>
          <p>{{ tr('notice') }}</p>
          <code>POST /api/v1/open/agent-graphs/{{ graph }}/chat</code>
          <p v-if="!settings?.keys.length">{{ tr('none') }}</p>
          <article v-for="key in settings?.keys" :key="key.id">
            <div class="row">
              <b>{{ key.name }}</b>
              <small>#{{ key.id }}</small>
              <el-tag v-for="scope in key.scopes" :key="scope" size="small">{{ tr(scope) }}</el-tag>
            </div>
            <div class="row">
              <small>{{ tr('rpm') }} {{ key.rpm }}</small>
              <small>{{ tr('expires') }} {{ date(key.expiresAt) }}</small>
              <small>{{ tr('last') }} {{ date(key.lastUsedAt) }}</small>
              <el-tag v-if="key.revokedAt" type="danger">{{ tr('revoked') }}</el-tag>
              <el-tag v-else-if="Date.parse(key.expiresAt) <= Date.now()" type="warning">{{ tr('expired') }}</el-tag>
              <template v-else>
                <el-button link type="primary" :disabled="busy" @click="change(key.id, key.enabled ? 'disable' : 'enable')">
                  {{ t(key.enabled ? 'agentGraph.disable' : 'agentGraph.enable') }}
                </el-button>
                <el-button link type="danger" :disabled="busy" @click="change(key.id, 'revoke')">{{ tr('revoke') }}</el-button>
              </template>
            </div>
          </article>
        </section>
        <section class="mc-surface-card">
          <h2>{{ tr('calls') }}</h2>
          <el-table :data="settings?.calls || []" :empty-text="tr('none')">
            <el-table-column prop="time" :label="tr('time')" min-width="180">
              <template #default="{row}">{{ date(row.time) }}</template>
            </el-table-column>
            <el-table-column prop="keyId" :label="tr('keyId')" min-width="190" />
            <el-table-column prop="operation" :label="tr('operation')" min-width="110" />
            <el-table-column prop="status" label="HTTP" width="90" />
          </el-table>
        </section>
        <el-dialog v-model="dialog" width="min(480px,94vw)" :title="tr('new')" :close-on-click-modal="false"
          :close-on-press-escape="!busy" :show-close="!busy" destroy-on-close @close="token = ''">
          <template v-if="token">
            <p>{{ tr('once') }}</p>
            <code class="token">{{ token }}</code>
          </template>
          <el-form v-else label-position="top" :disabled="busy" @submit.prevent>
            <el-form-item :label="tr('name')" required><el-input v-model="form.name" maxlength="128" /></el-form-item>
            <el-form-item :label="tr('permissions')" required>
              <el-checkbox-group v-model="form.scopes">
                <el-checkbox v-for="scope in scopes" :key="scope" :value="scope">{{ tr(scope) }}</el-checkbox>
              </el-checkbox-group>
            </el-form-item>
            <el-form-item :label="tr('days')"><el-input-number v-model="form.days" :min="1" :max="365" :precision="0" /></el-form-item>
            <el-form-item :label="tr('rpm')"><el-input-number v-model="form.rpm" :min="1" :max="600" :precision="0" /></el-form-item>
          </el-form>
          <p v-if="error" role="alert">{{ error }}</p>
          <template #footer>
            <el-button v-if="token" type="primary" @click="dialog = false">{{ tr('saved') }}</el-button>
            <el-button v-else type="primary" :loading="busy" :disabled="!form.name.trim() || !form.scopes.length || !form.days || !form.rpm"
              @click="issue">{{ tr('new') }}</el-button>
          </template>
        </el-dialog>
      </div>
    </div>
  </div>
</template>
<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ArrowLeft, Plus, Refresh } from '@element-plus/icons-vue'
import { graphApi, graphError } from '@/api/agentGraph'
import { graphKeys, type Settings, type KeyAction, type KeyForm, type Scope } from '@/api/graphKeys'
import { mcConfirm } from '@/components/common/useConfirm'
import { useWorkspaceStore } from '@/stores/useWorkspaceStore'

const { t } = useI18n()
const tr = (key:string) => t('graphKeys.' + key)
const route = useRoute()
const router = useRouter()
const store = useWorkspaceStore()
const graph = computed(() => String(route.params.id))
const scopes:Scope[] = ['run','query','stop','approve']
const initial = ():KeyForm => ({ name:'', scopes:['run','query'], days:30, rpm:60 })
const form = ref(initial())
const settings = ref<Settings>()
const name = ref('')
const busy = ref(false)
const dialog = ref(false)
const token = ref('')
const error = ref('')
let epoch = 0

function date(value?:string) {
  return value ? new Date(value).toLocaleString() : '—'
}
function open() {
  form.value = initial()
  token.value = error.value = ''
  dialog.value = true
}
function clear() {
  epoch++
  token.value = name.value = error.value = ''
  dialog.value = busy.value = false
  settings.value = undefined
}
async function mutate(action?:() => Promise<unknown>) {
  if (busy.value) return
  busy.value = true
  const ticket = epoch
  error.value = ''
  try {
    if (action) await action()
    if (ticket !== epoch) return
    const result = await graphKeys.settings(graph.value)
    if (ticket === epoch) settings.value = result.data
  } catch (e) {
    if (ticket === epoch) error.value = graphError(e, t)
  } finally {
    if (ticket === epoch) busy.value = false
  }
}
function load() {
  void mutate()
}
function issue() {
  const ticket = epoch
  void mutate(async () => {
    const { data } = await graphKeys.issue(graph.value, { ...form.value, name:form.value.name.trim() })
    if (ticket === epoch && dialog.value) token.value = data.token
  })
}
async function change(id:string, action:KeyAction) {
  const ticket = epoch
  if (action === 'revoke' && !await mcConfirm({ message:tr('confirm'), tone:'danger' })) return
  if (ticket === epoch) await mutate(() => graphKeys.change(graph.value, id, action))
}
watch([graph, () => store.currentWorkspaceId], () => {
  clear()
  if (route.meta.graphSection !== 'api') return
  const ticket = epoch
  void graphApi.detail(graph.value).then(({data}) => {
    if (ticket === epoch) name.value = data.graph.name
  }).catch(() => {})
  load()
}, { immediate:true })
onBeforeUnmount(clear)
</script>
<style scoped>
.api-page { display:flex; flex-direction:column; gap:18px; }
section { padding:22px; min-width:0; }
h2 { font-size:16px; font-weight:650; margin-right:auto; }
.row { display:flex; align-items:center; flex-wrap:wrap; gap:10px; margin:6px 0; }
article { padding:12px 0; border-top:1px solid var(--mc-border-light); overflow-wrap:anywhere; }
small,p { color:var(--mc-text-secondary); font-size:13px; margin:10px 0; }
code { display:block; padding:12px; margin:14px 0; background:var(--mc-bg-muted); border-radius:8px; overflow-wrap:anywhere; }
.token { user-select:all; }
[role=alert] { color:var(--el-color-danger); }
</style>
