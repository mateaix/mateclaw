<template>
  <div class="mc-page-shell">
    <div class="mc-page-frame">
      <main v-if="allowed" class="mc-page-inner definition">
        <el-button text :icon="ArrowLeft" @click="router.push('/workflows')">{{ t('agentGraph.back') }}</el-button>
        <header class="mc-page-header">
          <div>
            <div class="mc-page-kicker">{{ t(history ? 'agentGraph.history' : 'agentGraph.json') }}</div>
            <h1 class="mc-page-title">{{ graph?.name }}</h1>
            <p v-if="!history" class="mc-page-desc">{{ t('agentGraph.jsonHint') }}</p>
          </div>
          <el-button v-if="!history && graph && !graph.archived" type="primary" :icon="Check"
            :loading="saving" :disabled="!dirty" @click="save">{{ t('agentGraph.save') }}</el-button>
        </header>
        <el-alert v-if="error" type="error" :closable="false">{{ error }}</el-alert>
        <nav v-if="history" class="tabs">
          <el-button :type="runs ? 'primary' : 'default'" @click="runs = true">{{ t('graphRun.history') }}</el-button>
          <el-button :type="!runs ? 'primary' : 'default'" @click="runs = false">{{ t('graphRun.versions') }}</el-button>
        </nav>
        <RunHistory v-if="history && runs && graph" :id="id" :versions="versions" />
        <section v-else v-loading="loading" class="mc-surface-card panel">
          <template v-if="history && versions.length">
            <div class="version">
              <el-select v-model="revision" :disabled="saving" @change="showVersion">
                <el-option v-for="v in versions" :key="v.revision" :value="v.revision"
                  :label="'v' + v.revision + ' · ' + new Date(v.createTime).toLocaleString()" />
              </el-select>
              <span>{{ selected?.note }}</span>
              <el-button v-if="!graph?.archived" :disabled="!source || loading" :loading="saving" @click="restore">
                {{ t('agentGraph.restore') }}
              </el-button>
            </div>
          </template>
          <el-empty v-if="history && !loading && !versions.length" :description="t('agentGraph.noVersion')" />
          <el-input v-else-if="graph" v-model="source" type="textarea" :rows="22" resize="vertical"
            :readonly="history || graph.archived || saving" spellcheck="false"
            :aria-label="t(history ? 'agentGraph.snapshot' : 'agentGraph.json')" />
        </section>
      </main>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { onBeforeRouteLeave, useRoute, useRouter } from 'vue-router'
import { ElLoading, ElMessage } from 'element-plus'
import { ArrowLeft, Check } from '@element-plus/icons-vue'
import { agentGraphId, graphApi, graphError } from '@/api/agentGraph'
import type { GraphSummary, GraphVersion } from '@/types/agentGraph'
import { graphRole } from '@/router/agentGraph'
import { useWorkspaceStore } from '@/stores/useWorkspaceStore'
import { mcConfirm } from '@/components/common/useConfirm'
import RunHistory from '@/components/agent-graph/RunHistory.vue'

const vLoading = ElLoading.directive
const { t } = useI18n()
const route = useRoute()
const router = useRouter()
const store = useWorkspaceStore()
const id = agentGraphId(route.params.id)
const history = route.meta.graphSection === 'history'
const workspace = store.currentWorkspaceId
const allowed = computed(() => graphRole(store) === 'admin' && workspace === store.currentWorkspaceId)
const runs = ref(true)
const graph = ref<GraphSummary>()
const versions = ref<GraphVersion[]>([])
const revision = ref<number>()
const selected = computed(() => versions.value.find(v => v.revision === revision.value))
const loading = ref(false)
const saving = ref(false)
const source = ref('')
const original = ref('')
const error = ref('')
const dirty = computed(() => !history && source.value !== original.value)
let current = true
onBeforeUnmount(() => { current = false })
onBeforeRouteLeave(() => !allowed.value || !dirty.value || mcConfirm({ message: t('agentGraph.leave') }))

watch(allowed, async ok => {
  if (!ok) return
  loading.value = true
  try {
    const { data } = await graphApi.detail(id)
    if (!current) return
    graph.value = data.graph
    if (history) {
      versions.value = (await graphApi.versions(id)).data
      revision.value = versions.value[0]?.revision
      if (revision.value && current) await showVersion(revision.value)
    } else {
      original.value = source.value = JSON.stringify(data.definition, null, 2)
    }
  } catch (e) { error.value = graphError(e, t) }
  finally { loading.value = false }
}, { immediate: true })

async function showVersion(number: number) {
  loading.value = true
  error.value = source.value = ''
  try {
    const { data } = await graphApi.version(id, number)
    if (revision.value === number) source.value = JSON.stringify(data, null, 2)
  } catch (e) {
    if (revision.value === number) error.value = graphError(e, t)
  } finally {
    if (revision.value === number) loading.value = false
  }
}
async function save() {
  saving.value = true
  try {
    const { data } = await graphApi.save(id, JSON.parse(source.value))
    original.value = source.value = JSON.stringify(data.definition, null, 2)
    ElMessage.success(t('agentGraph.saved'))
  } catch (e) { ElMessage.error(graphError(e, t)) }
  finally { saving.value = false }
}
async function restore() {
  const number = revision.value
  if (!number || !await mcConfirm({ message: t('agentGraph.restoreTip', { revision: number }) })) return
  if (!current || !allowed.value) return
  saving.value = true
  try {
    await graphApi.restore(id, number)
    if (current) await router.push('/workflows/' + id + '/designer')
  } catch (e) { ElMessage.error(graphError(e, t)) }
  finally { saving.value = false }
}
</script>

<style scoped>
.definition { display: grid; grid-template-columns: minmax(0, 1fr); gap: 16px; }
.definition > .el-button { justify-self: start; }
.mc-page-title, .version span { overflow-wrap: anywhere; }
.panel { min-height: 180px; padding: 20px; }
.version { display: flex; align-items: center; flex-wrap: wrap; gap: 14px; margin-bottom: 18px; }
.version span { flex: 1; color: var(--mc-text-secondary); }
.el-select { width: min(270px, 100%); }
.panel :deep(textarea) { padding: 16px; font: 14px/1.6 ui-monospace, Consolas, monospace; }
</style>
