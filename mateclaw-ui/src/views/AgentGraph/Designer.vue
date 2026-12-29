<template>
  <Teleport to="body" :disabled="!full">
    <section v-if="allowed" class="ag-designer" :class="{ full }" @keydown.esc="full = false">
      <header class="bar">
        <el-button text :icon="ArrowLeft" :title="t('agentGraph.back')" @click="router.push('/workflows')" />
        <b class="title">{{ graph.name || t('agentGraph.title') }}</b>
        <small v-if="dirty">{{ tr('dirty') }}</small>
        <el-button text :icon="RefreshLeft" :title="tr('undo')" :disabled="!past.length" @click="undo" />
        <el-button text :icon="RefreshRight" :title="tr('redo')" :disabled="!future.length" @click="redo" />
        <el-button text :icon="Upload" :title="t('agentGraph.import')" :disabled="!ready" @click="file?.click()" />
        <input type="file" hidden ref="file" accept=".json,application/json" @change="importFile">
        <el-button text :icon="Download" :title="t('agentGraph.export')" :disabled="!ready" @click="download" />
        <el-button text :icon="FullScreen" :title="tr(full ? 'exit' : 'full')" @click="full = !full" />
        <el-button :disabled="!ready || !!recovery" @click="togglePreview">{{ t('graphRun.preview') }}</el-button>
        <el-button type="primary" :disabled="!dirty || !ready" :loading="saving" @click="save">{{ t('agentGraph.save') }}</el-button>
        <el-button :disabled="dirty || !ready || saving || !!recovery" :loading="publishing" @click="publish">{{ tr('publish') }}</el-button>
      </header>
      <el-alert v-if="error || cacheFailed" type="warning" :closable="false" :title="error || tr('cacheFailed')" />
      <div v-if="recovery" class="recovery">
        <span>{{ tr('restore') }}</span>
        <el-button size="small" type="primary" @click="resolveDraft(true)">{{ tr('recover') }}</el-button>
        <el-button size="small" @click="resolveDraft(false)">{{ tr('discard') }}</el-button>
      </div>
      <section class="work" v-loading="loading" :inert="!ready || !!recovery">
        <aside v-if="left" class="palette">
          <div class="panel-title">{{ tr('nodes') }}<button @click="left = false" :title="tr('collapse')">×</button></div>
          <el-input v-model="query" clearable :placeholder="tr('search')" :prefix-icon="Search" />
          <template v-for="(list,group) in groups" :key="group">
            <details v-if="list.some(matches)" open>
              <summary>{{ tr(group) }}</summary>
              <button v-for="kind in list.filter(matches)" :key="kind" class="tool" :data-kind="kind"
                draggable="true" @dragstart="drag($event,kind)" @click="add(kind)">
                <NodeBadge :kind="kind" />{{ tr(kind) }}
              </button>
            </details>
          </template>
        </aside>
        <div class="canvas" ref="canvas" @dragover.prevent @drop.prevent="drop">
          <div class="floating">
            <button @click="toggleLeft" :class="{ active:left }">{{ tr('nodes') }}</button>
            <button @click="toggleRight(false)" :class="{ active:right && !variables }">{{ tr('props') }}</button>
            <button @click="toggleRight(true)" :class="{ active:right && variables }">{{ tr('variables') }}</button>
          </div>
          <VueFlow v-if="ready" :id="flowId" :nodes="nodes" :edges="edges" :delete-key-code="null"
            :min-zoom="0.2" :max-zoom="2" :connection-mode="ConnectionMode.Strict" :edges-updatable="true"
            :default-edge-options="{ type:'smoothstep', markerEnd: MarkerType.ArrowClosed }"
            @nodes-initialized="initialFit" @connect="draw" @edge-update="reconnect" @node-drag-stop="moved"
            @node-click="pick($event.node.id)" @pane-click="clear" @edge-click="pickEdge($event.edge.id)">
            <template #node-agentgraph="{ data }"><GraphNode :data="data" /></template>
            <Background :gap="20" pattern-color="var(--mc-border)" />
            <MiniMap pannable zoomable node-color="var(--mc-primary)" />
          </VueFlow>
          <div class="hint" v-if="!loading && !graph.nodes.length">{{ tr('empty') }}</div>
          <div class="floating zoom">
            <button :title="tr('zoomOut')" @click="flow.zoomOut()">−</button>
            <button :title="tr('fit')" @click="fit">{{ tr('fit') }}</button>
            <button :title="tr('zoomIn')" @click="flow.zoomIn()">+</button>
            <button v-if="edgeIndex >= 0" @click="remove">{{ tr('delete') }}</button>
          </div>
        </div>
        <aside class="properties" v-if="right">
          <div class="panel-title">{{ tr(variables ? 'variables' : 'props') }}
            <button @click="right = false" :title="tr('collapse')">×</button>
          </div>
          <Inspector :key="variables ? 'variables' : active" ref="inspector" :node="selected" :variables="variables"
            :workspace="workspace" :agents="agents" :resources="resources" :graph="graph" @duplicate="duplicate" @remove="remove" />
        </aside>
      </section>
      <section class="debug" :class="{ expanded: previewOpen }">
        <button class="panel-title" @click="previewOpen = false; debug = !debug" :aria-expanded="debug">
          {{ tr('debug') }} · {{ issues.length }} <span>{{ graph.nodes.length }} {{ tr('count') }} · {{ graph.edges.length }} {{ tr('connections') }}</span>
          <span v-if="preview.detail.value">{{ t('graphRun.status.' + preview.detail.value.run.status) }}</span>
          {{ debug ? '−' : '+' }}
        </button>
        <div v-if="debug && !previewOpen" class="issues">
          <p>{{ tr('inactive') }} {{ issues.length ? '' : tr('clean') }}</p>
          <button v-for="(issue,i) in issues" :key="i" @click="locate(issue)">
            <b>{{ graph.nodes.find(n => n.id === issue.nodeId)?.label || tr('variables') }}</b>
            {{ issue.field }} · {{ issue.hint ? t(issue.hint) : tr(issue.code) }} {{ issue.reference }}
          </button>
        </div>
        <div v-show="previewOpen" class="preview-panel">
          <PreviewPanel :graph="graph" :dirty="dirty" :preview="preview" @locate="focusStep"
            @history="router.push('/workflows/' + id + '/history')" />
        </div>
      </section>
    </section>
  </Teleport>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { onBeforeRouteLeave, useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElLoading, ElMessage } from 'element-plus'
import { ArrowLeft, Download, FullScreen, RefreshLeft, RefreshRight, Search, Upload } from '@element-plus/icons-vue'
import { VueFlow, ConnectionMode, MarkerType, useVueFlow, type Connection, type EdgeUpdateEvent, type NodeDragEvent } from '@vue-flow/core'
import { Background } from '@vue-flow/background'
import { MiniMap } from '@vue-flow/minimap'
import '@vue-flow/core/dist/style.css'
import '@vue-flow/core/dist/theme-default.css'
import '@vue-flow/minimap/dist/style.css'
import { agentApi } from '@/api'
import { agentGraphId, graphApi, graphError } from '@/api/agentGraph'
import type { GraphOptions } from '@/types/agentGraph'
import { mcConfirm } from '@/components/common/useConfirm'
import { graphRole } from '@/router/agentGraph'
import { useWorkspaceStore } from '@/stores/useWorkspaceStore'
import GraphNode from '@/components/agent-graph/GraphNode.vue'
import NodeBadge from '@/components/agent-graph/NodeBadge.vue'
import Inspector from '@/components/agent-graph/Inspector.vue'
import PreviewPanel from '@/components/agent-graph/PreviewPanel.vue'
import { canvasStates, usePreview } from '@/composables/agent-graph/preview'
import { addNode, connect, draftKey, groups, inspect, kinds, readGraph, removeNode,
  type Agent, type Definition, type Issue, type Kind } from '@/composables/agent-graph/model'
import { useDraft } from '@/composables/agent-graph/draft'

const vLoading = ElLoading.directive
const { t } = useI18n()
const tr = (key:string) => t('graphEditor.' + key)
const router = useRouter()
const store = useWorkspaceStore()
const workspace = store.currentWorkspaceId!
const user = localStorage.getItem('userId')
const id = agentGraphId(useRoute().params.id)
const allowed = computed(() => graphRole(store) === 'admin' && workspace === store.currentWorkspaceId)
const flowId = 'agent-graph-' + workspace + '-' + id
const flow = useVueFlow(flowId)
const { graph, dirty, diagnostics, past, future, reset, recoverable, saved, cacheFailed, cache, undo, redo } =
  useDraft(user ? draftKey(workspace, user, id) : null)
const agents = ref<Agent[]>([])
const ready = ref(false)
const loading = ref(true)
const saving = ref(false)
const publishing = ref(false)
const resources = ref<GraphOptions>({ models: [], tools: [] })
const error = ref('')
const recovery = ref<Definition>()
const full = ref(false)
const narrow = () => window.innerWidth < 1080
const left = ref(!narrow())
const right = ref(false)
const variables = ref(false)
const debug = ref(false)
const previewOpen = ref(false)
const runQuery = useRoute().query.run
const preview = usePreview(id, 'agent-graph:preview:' + workspace + ':' + user + ':' + id,
  () => allowed.value && user === localStorage.getItem('userId'), t)
const states = computed(() => canvasStates(preview.detail.value?.steps ?? [], preview.detail.value?.run.status))
function togglePreview() {
  previewOpen.value = !previewOpen.value
  debug.value = false
}
function focusStep(nodeId:string) {
  const step = graph.value.nodes.find(n => n.id === nodeId)
  if (!step) return
  pick(nodeId)
  void flow.setCenter(step.x + 105, step.y + 55, { zoom:1 })
}
const query = ref('')
const file = ref<HTMLInputElement>()
const canvas = ref<HTMLElement>()
const inspector = ref<InstanceType<typeof Inspector>>()
const active = ref('')
const selected = computed(() => graph.value.nodes.find(n => n.id === active.value))
const edgeIndex = ref(-1)
const issues = computed(() => {
  const local = inspect(graph.value, agents.value, workspace)
  const server = diagnostics.value
  if (!server) return local
  if (server.length) return [...server, ...local]
  return local.filter(issue => !['environment', 'subflow', 'model', 'tool'].includes(issue.code))
})
const nodes = computed(() => graph.value.nodes.map(step => ({
  id: step.id, type: 'agentgraph', position: { x:step.x, y:step.y },
  data: { step, chosen:active.value === step.id, state:states.value.get(step.id) || 'idle', count:issues.value.filter(i => i.nodeId === step.id).length,
    summary: step.description || agents.value.find(a => a.id === step.agentId && step.config.agentWorkspaceId === workspace)?.name
      || step.config.input || step.value || step.config.url || step.id },
})))
const edges = computed(() => graph.value.edges.map((edge, i) => ({
  id:'link-' + i, source:edge.source, target:edge.target, sourceHandle:edge.branch || 'out', targetHandle:'in',
  style: { stroke: edgeIndex.value === i ? 'var(--mc-primary)' : edge.branch === 'no' ? 'var(--el-color-warning)' : 'var(--mc-text-tertiary)', strokeWidth:2 },
})))
let current = true
let initialized = false
function initialFit() {
  if (!initialized && graph.value.nodes.length) {
    initialized = true
    fit()
  }
}
function fit() { void flow.fitView({ padding:0.18, maxZoom:1 }) }
function clear() { active.value = ''; edgeIndex.value = -1 }
function toggleLeft() { left.value = !left.value; if (narrow()) right.value = false }
function toggleRight(vars:boolean) {
  right.value = !right.value || variables.value !== vars
  variables.value = vars
  if (narrow()) left.value = false
}
function pick(nodeId:string) {
  clear()
  active.value = nodeId
  variables.value = false
  right.value = true
  if (narrow()) left.value = false
}
function pickEdge(edgeId:string) {
  clear()
  edgeIndex.value = edges.value.findIndex(e => e.id === edgeId)
}
async function locate(issue:Issue) {
  if (issue.nodeId) pick(issue.nodeId)
  else { variables.value = true; right.value = true; if (narrow()) left.value = false }
  await nextTick()
  const n = selected.value
  if (n && issue.nodeId) void flow.setCenter(n.x + 105, n.y + 55, { zoom:1 })
  const field = issue.field.split('/')[0].replace(/^config\./,'').replace(/^(assignments\.\d+)\..+$/, '$1')
  inspector.value?.focus(field === 'edges.branch' ? 'edges' : field)
}
function matches(kind:Kind) {
  return (kind + ' ' + tr(kind)).toLowerCase().includes(query.value.trim().toLowerCase())
}
function drag(event:DragEvent, kind:Kind) { event.dataTransfer?.setData('application/x-mate-node',kind) }
function drop(event:DragEvent) {
  const kind = event.dataTransfer?.getData('application/x-mate-node') as Kind
  if (kinds.includes(kind)) add(kind,event)
}
async function add(kind:Kind, event?:DragEvent) {
  if (!ready.value || !canvas.value) return
  const rect = canvas.value.getBoundingClientRect()
  const point = flow.project({ x:event ? event.clientX-rect.left : rect.width/2, y:event ? event.clientY-rect.top : rect.height/2 })
  let x = Math.round(point.x-105), y = Math.round(point.y-50)
  if (!event && selected.value) { x = selected.value.x; y = selected.value.y + 170 }
  while (graph.value.nodes.some(n => Math.abs(n.x-x) < 220 && Math.abs(n.y-y) < 140)) x += 245
  pick(addNode(graph.value,kind,tr(kind),x,y))
  await nextTick()
  if (!event) fit()
}
function duplicate() {
  const n = selected.value
  if (n) {
    let x = n.x + 240
    while (graph.value.nodes.some(item => Math.abs(item.x-x) < 220 && Math.abs(item.y-n.y) < 140)) x += 240
    pick(addNode(graph.value,n.type,t('agentGraph.copyName',{ name:n.label }),x,n.y,n))
    void nextTick(fit)
  }
}
function remove() {
  if (selected.value) removeNode(graph.value,active.value)
  else if (edgeIndex.value >= 0) graph.value.edges.splice(edgeIndex.value,1)
  clear()
}
function moved({ nodes: changed }: NodeDragEvent) {
  for (const node of changed) {
    const step = graph.value.nodes.find(n => n.id === node.id)
    if (step) { step.x = Math.round(node.position.x); step.y = Math.round(node.position.y) }
  }
}
function draw(c:Connection, replacing = -1) {
  const branch = c.sourceHandle === 'out' ? undefined : c.sourceHandle
  if (!connect(graph.value,{ source:c.source, target:c.target, ...(branch ? { branch } : {}) }, replacing)) {
    ElMessage.warning(tr('port'))
  }
}
function reconnect({ edge, connection }: EdgeUpdateEvent) {
  const i = edges.value.findIndex(e => e.id === edge.id)
  if (i >= 0) draw(connection,i)
}
function resolveDraft(restore:boolean) {
  if (restore && recovery.value) {
    recovery.value.name = graph.value.name
    graph.value = recovery.value
    debug.value = true
    void nextTick(fit)
  }
  recovery.value = undefined
  cache()
}
async function publish() {
  if (publishing.value || dirty.value || !allowed.value || !current || recovery.value || saving.value) return
  publishing.value = true
  const snapshot = JSON.stringify(graph.value)
  try {
    const { data } = await graphApi.validate(id)
    if (!current || !allowed.value || dirty.value || snapshot !== JSON.stringify(graph.value)) return
    saved(snapshot, data)
    if (data.length) {
      previewOpen.value = false
      debug.value = true
      await locate(data[0])
      return
    }
    if (!await mcConfirm({ message: tr('publishTip') })) return
    if (!current || !allowed.value || dirty.value || snapshot !== JSON.stringify(graph.value) ||
        user !== localStorage.getItem('userId')) return
    const result = await graphApi.publish(id)
    ElMessage.success(t('graphEditor.published', { revision: result.data }))
  } catch (e) {
    ElMessage.error(graphError(e,t))
  } finally { publishing.value = false }
}

async function save() {
  if (!current || saving.value || !allowed.value || recovery.value || user !== localStorage.getItem('userId')) return
  saving.value = true
  const snapshot = JSON.stringify(graph.value)
  try {
    const { data } = await graphApi.save(id,readGraph(graph.value))
    if (!current) return
    saved(snapshot, data.diagnostics)
    if (diagnostics.value?.length) {
      previewOpen.value = false
      debug.value = true
    }
    ElMessage.success(t('agentGraph.saved'))
  } catch (e) {
    ElMessage.error(e instanceof SyntaxError ? tr('invalid') : graphError(e,t))
  } finally { saving.value = false }
}
async function importFile(event:Event) {
  const input = event.target as HTMLInputElement
  const source = input.files?.[0]
  input.value = ''
  if (!source || recovery.value) return
  if (source.size > 1048576) return ElMessage.error(t('agentGraph.errors.size'))
  try {
    const next = readGraph(JSON.parse(await source.text()),true)
    if (graph.value.nodes.length && !await mcConfirm({ message:tr('replace') })) return
    if (!current) return
    next.name = graph.value.name
    graph.value = next
    clear()
    debug.value = true
    await nextTick()
    fit()
  } catch { ElMessage.error(tr('invalid')) }
}
function download() {
  try {
    const copy = readGraph(graph.value,true)
    const anchor = document.createElement('a')
    anchor.href = URL.createObjectURL(new Blob([JSON.stringify(copy,null,2)], { type:'application/json' }))
    anchor.download = graph.value.name + '.json'
    anchor.click()
    setTimeout(() => URL.revokeObjectURL(anchor.href),1000)
  } catch { ElMessage.error(tr('invalid')) }
}
function unload(event:BeforeUnloadEvent) {
  if (dirty.value) { event.preventDefault(); event.returnValue = '' }
}
function keys(event:KeyboardEvent) {
  if (!allowed.value || !ready.value || recovery.value || (event.target as HTMLElement)?.closest?.('input,textarea,select,[contenteditable],.el-dialog')) return
  if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 'z') {
    event.preventDefault()
    if (event.shiftKey) redo()
    else undo()
  } else if (event.key === 'Delete' && (selected.value || edgeIndex.value >= 0)) remove()
  else if (event.key === 'Escape') full.value = false
}
onBeforeRouteLeave(() => !allowed.value || !dirty.value || mcConfirm({ message:tr('leave') }))
onBeforeUnmount(() => {
  current = false
  window.removeEventListener('beforeunload',unload)
  window.removeEventListener('keydown',keys)
})
onMounted(async () => {
  if (!allowed.value) return
  window.addEventListener('beforeunload',unload)
  window.addEventListener('keydown',keys)
  try {
    const [detail, roster, options] = await Promise.allSettled([
      graphApi.detail(id), agentApi.list({ enabled:true }), graphApi.resources(),
    ])
    if (!current || !allowed.value) return
    if (detail.status === 'rejected') throw detail.reason
    if (detail.value.data.graph.archived) return void router.replace('/workflows')
    if (roster.status === 'fulfilled') {
      agents.value = (roster.value.data || []).filter((a:Agent) => typeof a.id === 'string')
    } else error.value = tr('agentsFailed')
    if (options.status === 'fulfilled') resources.value = options.value.data
    else error.value = tr('resourcesFailed')
    reset(readGraph(detail.value.data.definition))
    recovery.value = recoverable()
    ready.value = true
    debug.value = !!issues.value.length
    await preview.reconnect(runQuery)
    if (current && (preview.detail.value || preview.warning.value)) {
      previewOpen.value = true
      debug.value = false
    }
  } catch (e) { error.value = e instanceof SyntaxError ? tr('invalid') : graphError(e,t) }
  finally { loading.value = false }
})
</script>

<style scoped>
.ag-designer { display:flex; flex-direction:column; width:100%; height:100%; min-height:400px; background:var(--mc-bg); color:var(--mc-text-primary); font-size:13px; container-type:inline-size; }
.ag-designer.full { position:fixed; inset:0; z-index:1900; height:100dvh; }
.bar,.recovery,.panel-title,.floating { display:flex; align-items:center; gap:6px; }
.bar,.recovery { flex-wrap:wrap; padding:10px 14px; background:var(--mc-bg-elevated); border-bottom:1px solid var(--mc-border); }
.bar .el-button { margin:0; padding:7px 9px; }
.bar small { color:var(--el-color-warning); }
.title { font-size:16px; flex:1; min-width:90px; white-space:nowrap; overflow:hidden; text-overflow:ellipsis; }
.work { display:flex; min-height:0; flex:1; position:relative; }
aside { background:var(--mc-bg-elevated); overflow:auto; border-inline:1px solid var(--mc-border-light); }
.palette { width:192px; flex:none; padding:0 12px 12px; }
.properties { width:300px; flex:none; }
.properties .panel-title { padding-inline:14px; }
.panel-title { width:100%; font-weight:600; padding:12px 0; justify-content:space-between; }
aside .panel-title { position:sticky; top:0; z-index:2; background:var(--mc-bg-elevated); }
.ag-designer button:not(.el-button), summary { cursor:pointer; }
.panel-title button { font-size:18px; width:26px; }
summary { margin:14px 0 6px; color:var(--mc-text-secondary); font-size:12px; font-weight:600; }
.tool { display:flex; align-items:center; gap:10px; width:100%; border-radius:9px; padding:7px; text-align:left; }
.tool:hover,.floating button.active,.issues button:hover { color:var(--mc-primary); background:var(--mc-bg-muted); }
.canvas { flex:1; position:relative; min-width:0; background:var(--mc-bg); }
.floating { position:absolute; z-index:6; left:14px; top:12px; background:var(--mc-bg-elevated); border-radius:10px; box-shadow:var(--mc-shadow-soft); border:1px solid var(--mc-border); padding:4px; gap:2px; }
.floating button { padding:6px 9px; border-radius:7px; }
.floating button:hover { color:var(--mc-primary); }
.zoom { top:auto; bottom:12px; }
.hint { position:absolute; top:45%; width:100%; pointer-events:none; color:var(--mc-text-secondary); text-align:center; padding:15px; }
.debug { max-height:26%; display:flex; flex-direction:column; border-top:1px solid var(--mc-border); background:var(--mc-bg-elevated); }
.debug .panel-title { padding:10px 16px; }
.debug.expanded { max-height:50%; }
.preview-panel { min-height:0; overflow:auto; }
.debug span,.issues p { color:var(--mc-text-secondary); font-weight:400; }
.issues { overflow:auto; padding:0 12px 10px; font-size:12px; }
.issues button { display:block; width:100%; color:var(--mc-text-secondary); padding:6px; text-align:left; overflow-wrap:anywhere; }
.issues b { color:var(--el-color-warning); margin-right:8px; }
.canvas :deep(.vue-flow__minimap) { width:138px; height:86px; border:1px solid var(--mc-border); background:var(--mc-bg-elevated); border-radius:9px; overflow:hidden; }
.canvas :deep(.vue-flow__minimap-mask) { fill:var(--mc-bg-muted); opacity:.65; }
.canvas :deep(.vue-flow__edge.selected .vue-flow__edge-path) { stroke:var(--mc-primary); }
@container (max-width: 860px) {
  aside { position:absolute; top:58px; bottom:0; z-index:8; max-width:100%; box-shadow:var(--mc-shadow-soft); }
  .properties { right:0; }
  .canvas :deep(.vue-flow__minimap) { width:92px; height:58px; }
  .bar { padding:6px; gap:2px; }
  .bar .el-button { padding:5px 7px; }
}
</style>
