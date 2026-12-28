<template>
  <div class="mc-page-shell">
    <div class="mc-page-frame">
      <div class="mc-page-inner library">
        <header class="mc-page-header">
          <div>
            <div class="mc-page-kicker">{{ t('agentGraph.kicker') }}</div>
            <h1 class="mc-page-title">{{ t('agentGraph.title') }}</h1>
            <p class="mc-page-desc">{{ t(manage ? 'agentGraph.desc' : 'agentGraph.available') }}</p>
          </div>
          <div v-if="manage" class="actions">
            <input ref="file" hidden type="file" accept=".json,application/json" @change="importFile">
            <el-button :icon="Upload" :disabled="busy" @click="file?.click()">{{ t('agentGraph.import') }}</el-button>
            <el-button type="primary" :icon="Plus" @click="open('create')">{{ t('agentGraph.create') }}</el-button>
          </div>
        </header>
        <section class="toolbar mc-surface-card">
          <el-input v-model="q" :prefix-icon="Search" clearable maxlength="160" :placeholder="t('agentGraph.search')" />
          <el-radio-group v-if="manage" v-model="status">
            <el-radio-button v-for="filter in filters" :key="filter" :value="filter">
              {{ t('agentGraph.' + filter) }}
            </el-radio-button>
          </el-radio-group>
        </section>
        <el-alert v-if="error" type="error" :closable="false">
          {{ error }} <el-button link @click="load">{{ t('agentGraph.retry') }}</el-button>
        </el-alert>
        <div v-else v-loading="loading" class="cards">
          <article v-for="item in items" :key="item.id" class="mc-surface-card graph">
            <header>
              <span class="symbol"><el-icon :size="22"><Share /></el-icon></span>
              <h3 :title="item.name">{{ item.name }}</h3>
              <el-tag :type="item.archived ? 'info' : item.revision ? 'success' : 'warning'" round>
                {{ item.archived ? t('agentGraph.archived') : item.revision ? 'v' + item.revision : t('agentGraph.draft') }}
              </el-tag>
            </header>
            <template v-if="manage">
              <p>{{ item.description }}</p>
              <div class="meta">
                <span>{{ t('agentGraph.nodes', { count: item.nodeCount }) }}</span>
                <span v-if="item.revision">{{ t(item.enabled ? 'agentGraph.enabled' : 'agentGraph.disabled') }}</span>
                <span>{{ t('agentGraph.updated', { time: date(item.updateTime) }) }}</span>
              </div>
              <footer>
                <el-button v-if="!item.archived" type="primary" link @click="visit(item, 'designer')">
                  {{ t('agentGraph.editor') }}
                </el-button>
                <el-button link @click="visit(item, 'history')">{{ t('agentGraph.history') }}</el-button>
                <el-button v-if="apiEnabled && manage" link @click="visit(item, 'api')">{{ t('graphKeys.title') }}</el-button>
                <el-dropdown trigger="click" :disabled="busy" @command="command($event, item)">
                  <el-button text :icon="MoreFilled" :aria-label="t('agentGraph.more')" />
                  <template #dropdown>
                    <el-dropdown-menu>
                      <el-dropdown-item v-if="!item.archived" command="edit">{{ t('agentGraph.edit') }}</el-dropdown-item>
                      <el-dropdown-item command="copy">{{ t('agentGraph.copy') }}</el-dropdown-item>
                      <el-dropdown-item command="export">{{ t('agentGraph.export') }}</el-dropdown-item>
                      <el-dropdown-item v-if="item.revision && !item.archived" :command="item.enabled ? 'disable' : 'enable'">
                        {{ t(item.enabled ? 'agentGraph.disable' : 'agentGraph.enable') }}
                      </el-dropdown-item>
                      <el-dropdown-item :command="item.archived ? 'unarchive' : 'archive'">
                        {{ t(item.archived ? 'agentGraph.unarchive' : 'agentGraph.archive') }}
                      </el-dropdown-item>
                      <el-dropdown-item divided command="remove"><span class="danger">{{ t('agentGraph.remove') }}</span></el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
              </footer>
            </template>
          </article>
          <el-empty v-if="!loading && !items.length" class="mc-surface-card empty"
            :description="t(q || status !== 'active' ? 'agentGraph.noResults' : 'agentGraph.empty')" />
        </div>
        <el-pagination v-if="total > size" :current-page="page" :page-size="size" :total="total"
          layout="prev, pager, next" @current-change="changePage" />
        <el-dialog v-model="visible" :title="t('agentGraph.' + mode)" width="min(460px, 94vw)" destroy-on-close>
          <el-form label-position="top" @submit.prevent="save">
            <el-form-item :label="t('agentGraph.name')" required>
              <el-input v-model="name" maxlength="160" show-word-limit autofocus />
            </el-form-item>
            <el-form-item v-if="mode !== 'copy'" :label="t('agentGraph.description')">
              <el-input v-model="description" type="textarea" :rows="4" maxlength="2000" show-word-limit />
            </el-form-item>
          </el-form>
          <template #footer>
            <el-button @click="visible = false">{{ t('agentGraph.cancel') }}</el-button>
            <el-button type="primary" :loading="busy" :disabled="!name.trim()" @click="save">{{ t('agentGraph.save') }}</el-button>
          </template>
        </el-dialog>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, inject, onBeforeUnmount, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElLoading, ElMessage } from 'element-plus'
import { MoreFilled, Plus, Search, Share, Upload } from '@element-plus/icons-vue'
import { graphApi, graphError, type GraphAction } from '@/api/agentGraph'
import { graphRole } from '@/router/agentGraph'
import { readGraph } from '@/composables/agent-graph/model'
import { mcConfirm } from '@/components/common/useConfirm'
import { useWorkspaceStore } from '@/stores/useWorkspaceStore'
import type { GraphFilter, GraphSummary } from '@/types/agentGraph'

const vLoading = ElLoading.directive
const { t } = useI18n()
const router = useRouter()
const store = useWorkspaceStore()
const role = computed(() => graphRole(store))
const manage = computed(() => role.value === 'admin')
const apiEnabled = inject('graphApiEnabled', ref(false))
const filters: GraphFilter[] = ['active', 'draft', 'published', 'archived']
const status = ref<GraphFilter>('active')
const q = ref('')
const items = ref<GraphSummary[]>([])
const loading = ref(false)
const error = ref('')
const busy = ref(false)
const total = ref(0)
const page = ref(1)
const size = 12
const mode = ref<'create' | 'edit' | 'copy'>('create')
const visible = ref(false)
const selected = ref('')
const name = ref('')
const description = ref('')
const file = ref<HTMLInputElement>()
const date = (value?: string) => value ? new Date(value).toLocaleString() : ''
let sequence = 0
let mounted = true
let timer: ReturnType<typeof setTimeout>
onBeforeUnmount(() => { mounted = false; sequence++; clearTimeout(timer) })

async function load() {
  const request = ++sequence
  if (!role.value || !mounted) return
  loading.value = true
  error.value = ''
  try {
    const { data } = await graphApi.list({ q: q.value, status: manage.value ? status.value : undefined, page: page.value, size }, manage.value)
    if (sequence !== request) return
    items.value = data.items
    // Jackson serializes long counts as decimal strings, while pagination requires a number.
    total.value = Number(data.total)
    if (!items.value.length && page.value > 1) changePage(page.value - 1)
  } catch (e) {
    if (request === sequence) error.value = graphError(e, t)
  } finally {
    if (request === sequence) loading.value = false
  }
}
function changePage(next: number) {
  page.value = next
  void load()
}
watch([role, status], () => { items.value = []; visible.value = false; changePage(1) }, { immediate: true })
watch(q, () => {
  clearTimeout(timer)
  timer = setTimeout(() => changePage(1), 250)
})
function visit(item: GraphSummary, section: string) {
  void router.push('/workflows/' + item.id + '/' + section)
}
function open(action: typeof mode.value, item?: GraphSummary) {
  mode.value = action
  selected.value = item?.id ?? ''
  name.value = action === 'copy' ? t('agentGraph.copyName', { name: item?.name }).slice(0, 160) : item?.name ?? ''
  description.value = item?.description ?? ''
  visible.value = true
}
async function mutate(operation: () => Promise<unknown>, reset = false) {
  if (!mounted || !manage.value || busy.value) return
  busy.value = true
  try {
    await operation()
    if (!mounted) return
    visible.value = false
    if (reset) {
      q.value = ''
      status.value = 'active'
      page.value = 1
    }
    await load()
  } catch (e) {
    ElMessage.error(graphError(e, t))
  } finally {
    busy.value = false
  }
}
function save() {
  if (!name.value.trim()) return
  const title = name.value.trim()
  if (mode.value === 'create') return mutate(() => graphApi.create(title, description.value), true)
  if (mode.value === 'copy') return mutate(() => graphApi.copy(selected.value, title), true)
  return mutate(() => graphApi.edit(selected.value, title, description.value))
}
async function importFile(event: Event) {
  const input = event.target as HTMLInputElement
  const source = input.files?.[0]
  input.value = ''
  if (!source) return
  if (source.size > 1048576) return ElMessage.error(t('agentGraph.errors.size'))
  await mutate(async () => {
    const text = await source.text()
    if (!mounted) return
    const { data } = await graphApi.import(readGraph(JSON.parse(text), true))
    if (!mounted) return
    ElMessage.success(t('agentGraph.imported'))
    visit(data.graph, 'designer')
  }, true)
}
async function command(action: GraphAction | 'edit' | 'copy' | 'remove' | 'export', item: GraphSummary) {
  if (action === 'edit' || action === 'copy') return open(action, item)
  if (action === 'export') {
    try {
      const { data } = await graphApi.export(item.id)
      const anchor = document.createElement('a')
      anchor.href = URL.createObjectURL(new Blob([JSON.stringify(data, null, 2)], { type: 'application/json' }))
      anchor.download = item.name + '.json'
      anchor.click()
      setTimeout(() => URL.revokeObjectURL(anchor.href), 1000)
    } catch (e) { ElMessage.error(graphError(e, t)) }
    return
  }
  if ((action === 'remove' || action === 'archive') && !await mcConfirm({
    title: t('agentGraph.' + action),
    message: t('agentGraph.' + action + 'Tip', { name: item.name }),
    tone: 'danger',
  })) return
  if (action === 'remove') return mutate(() => graphApi.remove(item.id))
  return mutate(() => graphApi.action(item.id, action))
}
</script>

<style scoped>
.library { display: flex; flex-direction: column; gap: 20px; }
.toolbar, .actions, .graph header, .graph footer, .meta { display: flex; align-items: center; gap: 12px; }
.actions, .toolbar, .meta { flex-wrap: wrap; }
.toolbar { padding: 16px; justify-content: space-between; }
.toolbar .el-input { max-width: 340px; }
.cards { display: grid; gap: 16px; grid-template-columns: repeat(auto-fill, minmax(min(100%, 320px), 1fr)); min-height: 160px; }
.graph { padding: 20px; min-width: 0; }
.symbol { display: grid; place-items: center; width: 42px; height: 42px; flex-shrink: 0; border-radius: 13px; background: var(--mc-bg-muted); color: var(--mc-primary); }
h3 { margin: 0; font-size: 16px; flex: 1; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; color: var(--mc-text-primary); }
.graph p { color: var(--mc-text-secondary); font-size: 14px; line-height: 21px; height: 42px; overflow: hidden; overflow-wrap: anywhere; }
.meta { color: var(--mc-text-tertiary); font-size: 12px; gap: 8px; }
.graph footer { margin-top: 16px; padding-top: 10px; border-top: 1px solid var(--mc-border-light); }
.graph footer .el-dropdown { margin-left: auto; }
.danger { color: var(--el-color-danger); }
.empty { grid-column: 1 / -1; }
.el-pagination { align-self: center; }
</style>
