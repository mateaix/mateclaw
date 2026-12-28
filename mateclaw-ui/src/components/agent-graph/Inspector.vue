<template>
  <div ref="panel" class="inspector">
    <template v-if="variables">
      <fieldset v-for="(v,i) in graph.variables" :key="i" :data-field="'variables.' + i">
        <legend>{{ variableKey(v) }}</legend>
        <label>{{ tr('name') }}<input v-model.trim="v.name" maxlength="48"></label>
        <div class="pair">
          <label>{{ tr('scope') }}<select v-model="v.scope">
            <option value="vars">{{ tr('vars') }}</option><option value="conversation">{{ tr('conversation') }}</option>
          </select></label>
          <label>{{ tr('type') }}<select v-model="v.type"><option v-for="type in types" :key="type">{{ type }}</option></select></label>
        </div>
        <label>{{ tr('defaultValue') }}<textarea v-model="v.defaultValue" rows="2" /></label>
        <label>{{ tr('description') }}<input v-model="v.description"></label>
        <button @click="graph.variables.splice(i,1)">{{ tr('delete') }}</button>
      </fieldset>
      <button @click="addVariable">+ {{ tr('variables') }}</button>
    </template>
    <template v-else-if="node">
      <div class="row"><NodeBadge :kind="node.type" /><b>{{ tr(node.type) }}</b>
        <button @click="emit('duplicate')">{{ tr('copy') }}</button>
        <button @click="emit('remove')">{{ tr('delete') }}</button>
      </div>
      <label data-field="label">{{ tr('label') }}<input v-model="node.label" maxlength="120"></label>
      <label>{{ tr('description') }}<textarea v-model="node.description" rows="2" /></label>
      <label>{{ tr('output') }}<input :value="output" readonly @focus="selectText"></label>
      <template v-if="node.type === 'AGENT'">
        <label data-field="agentId">{{ tr('agentId') }}
          <input v-model="agentQuery" type="search" :placeholder="tr('agentSearch')">
          <select :value="node.config.agentWorkspaceId === workspace ? node.agentId || '' : ''" @change="chooseAgent">
            <option value="">{{ tr('pick') }}</option>
            <option v-for="a in filtered" :key="a.id" :value="a.id">{{ a.name }} · {{ a.id }}</option>
          </select>
        </label>
        <div v-if="chosen" class="agent-detail">
          <SkillIcon :value="chosen.icon || 'pi:user'" :size="24" />
          <div><b>{{ chosen.name }}</b><small>{{ chosen.description || chosen.id }}</small></div>
        </div>
        <small v-if="node.agentId && node.config.agentWorkspaceId !== workspace">{{ tr('binding') }} · {{ node.agentId }}</small>
        <div v-if="node.value" data-field="value">
          <small>{{ tr('standalone') }}</small>
          <textarea v-model="node.value" rows="3" />
          <button @click="convert">{{ tr('convert') }}</button>
          <button @click="node.value = ''">{{ tr('clear') }}</button>
        </div>
      </template>
      <label v-if="node.type !== 'START'" data-field="input">{{ tr('input') }}
        <textarea v-model="node.config.input" rows="3" :placeholder="tr('inputHint')" @focus="destination = 'input'" />
      </label>
      <label v-if="!['START','AGENT','PARALLEL'].includes(node.type)" data-field="value">{{ tr('value') }}
        <small v-if="hints.includes(node.type)">{{ tr('hint' + node.type) }}</small>
        <textarea v-model="node.value" rows="4" @focus="destination = 'value'" />
      </label>
      <label v-if="node.type !== 'START'">{{ tr('ref') }}
        <select value="" @change="insert">
          <option value="">{{ tr('pick') }}</option>
          <option v-for="ref in references" :key="ref.key" :value="ref.key">{{ ref.label }}</option>
        </select>
      </label>
      <label v-for="field in options" :key="field.key" :data-field="field.key">{{ tr(field.key) }}
        <select v-if="field.values" v-model="node.config[field.key]">
          <option disabled value="">{{ tr('pick') }}</option>
          <option v-for="option in field.values" :key="option" :value="option">{{ option }}</option>
        </select>
        <input v-else :value="node.config[field.key]" :placeholder="field.key === 'credentialRef' ? 'env.NAME' : ''"
          @input="setOption(field.key, $event)">
      </label>
      <button v-if="node.config.needsCredential" @click="delete node.config.needsCredential">{{ tr('noCredential') }}</button>
      <label v-if="node.modelId || ['LLM','CLASSIFY','EXTRACT'].includes(node.type)" data-field="modelId">
        {{ tr('modelId') }}
        <select v-if="['LLM','CLASSIFY','EXTRACT'].includes(node.type)" v-model="node.modelId" @change="ifEmptyRemoveModel">
          <option value="">{{ tr('pick') }}</option>
          <option v-for="m in resources.models" :key="m.id" :value="m.id">{{ m.name }} · {{ m.id }}</option>
        </select>
        <button v-else @click="delete node.modelId">{{ node.modelId }} · {{ tr('removeRef') }}</button>
      </label>
      <div v-if="node.type === 'MCP' || node.mcpTools?.length" data-field="mcpTools">
        <b>{{ tr('mcpTools') }}</b>
        <select v-if="node.type === 'MCP'" :value="selectedTool" @change="chooseTool">
          <option value="-1">{{ tr('pick') }}</option>
          <option v-for="(tool,i) in resources.tools" :key="tool.id + '/' + tool.tool" :value="i">
            {{ tool.name }} · {{ tool.tool }} · {{ tool.id }}
          </option>
        </select>
        <fieldset v-for="(tool,i) in node.mcpTools" :key="i">
          <small>{{ tool.serverId }} · {{ tool.name }}</small>
          <button @click="node.mcpTools?.splice(i,1)">{{ tr('removeRef') }}</button>
        </fieldset>
      </div>
      <div v-if="node.skillIds?.length" data-field="skillIds">
        <b>{{ tr('skillIds') }}</b>
        <div v-for="(skill,i) in node.skillIds" :key="i">{{ skill }}
          <button @click="node.skillIds?.splice(i,1)">{{ tr('removeRef') }}</button>
        </div>
      </div>
      <div v-if="node.type === 'ASSIGN'" data-field="assignments">
        <fieldset v-for="(a,i) in node.assignments" :key="i" :data-field="'assignments.' + i">
          <label>{{ tr('target') }}
            <select v-model="a.target">
              <option v-for="v in graph.variables" :key="variableKey(v)">{{ variableKey(v) }}</option>
            </select>
          </label>
          <select v-model="a.operation"><option v-for="op in operations" :key="op" :value="op">{{ tr(op) }}</option></select>
          <textarea v-if="!['CLEAR','RESET'].includes(a.operation)" v-model="a.value" rows="2" @focus="destination = i" />
          <button @click="node.assignments?.splice(i,1)">{{ tr('delete') }}</button>
        </fieldset>
        <button @click="addAssignment">+ {{ tr('assignments') }}</button>
      </div>
      <div class="pair">
        <label data-field="timeoutSeconds">{{ tr('timeoutSeconds') }}
          <input type="number" min="1" max="99999" :value="node.config.timeoutSeconds" @input="setOption('timeoutSeconds', $event)">
        </label>
        <label v-if="['AGENT','LLM','EXTRACT','MCP','HTTP'].includes(node.type)">{{ tr('onError') }}
          <select :value="node.config.onError || 'stop'" @change="setOption('onError', $event)">
            <option value="stop">{{ tr('stop') }}</option><option value="continue">{{ tr('continue') }}</option>
          </select>
        </label>
      </div>
      <div v-if="node.type !== 'END'" data-field="edges">
        <b>{{ tr('connections') }}</b>
        <label v-for="branch in ports" :key="branch">{{ branch ? tr(branch) : tr('destination') }}
          <select :value="connection(branch)?.target || ''" @change="link(branch,$event)">
            <option value="">{{ tr('pick') }}</option>
            <option v-for="target in targets" :key="target.id" :value="target.id">{{ target.label }}</option>
          </select>
        </label>
        <button v-for="edge in invalidEdges" :key="edge.target" @click="graph.edges.splice(graph.edges.indexOf(edge),1)">
          {{ tr('delete') }} · {{ edge.target }}
        </button>
      </div>
    </template>
    <p v-else>{{ tr('select') }}</p>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { branches, canConnect, connect, filterAgents, operations, types, upstream, variableKey,
  type Agent, type Definition, type Step } from '@/composables/agent-graph/model'
import NodeBadge from './NodeBadge.vue'
import SkillIcon from '@/components/common/SkillIcon.vue'
import type { GraphOptions } from '@/types/agentGraph'

const props = defineProps<{ graph: Definition; node?: Step; agents: Agent[]; resources: GraphOptions; workspace: string; variables: boolean }>()
const hints = ['LLM','CLASSIFY','EXTRACT','KNOWLEDGE','DOCUMENT','CODE','MCP','HTTP','AGGREGATE','LIST']
const agentQuery = ref('')
const filtered = computed(() => filterAgents(props.agents, agentQuery.value))
const chosen = computed(() => props.node?.config.agentWorkspaceId === props.workspace
  ? props.agents.find(a => a.id === props.node?.agentId) : undefined)
const selectedTool = computed(() => {
  const binding = props.node?.mcpTools?.[0]
  return props.resources.tools.findIndex(t => t.id === binding?.serverId && t.tool === binding?.name)
})
const emit = defineEmits<{ duplicate: []; remove: [] }>()
const { t } = useI18n()
const tr = (key: string) => t('graphEditor.' + key)
const panel = ref<HTMLElement>()
const destination = ref<'input' | 'value' | number>('input')
const output = computed(() => '{{' + props.node?.id + '.output}}')
const ports = computed(() => props.node && branches(props.node.type) ? ['yes', 'no'] : [''])
const targets = computed(() => props.graph.nodes.filter(n => n !== props.node && n.type !== 'START'))
const invalidEdges = computed(() => props.graph.edges.filter((e,i) => e.source === props.node?.id && !canConnect(props.graph, e, i)))
const connection = (branch: string) => props.graph.edges.find(e => e.source === props.node?.id && (e.branch || '') === branch)
function link(branch: string, event: Event) {
  if (!props.node) return
  const target = (event.target as HTMLSelectElement).value
  const existing = connection(branch)
  const index = existing ? props.graph.edges.indexOf(existing) : -1
  if (target) connect(props.graph, { source: props.node.id, target, ...(branch ? { branch } : {}) }, index)
  else if (index >= 0) props.graph.edges.splice(index,1)
}
const references = computed(() => {
  const node = props.node
  const keys = ['sys.query', 'input', ...props.graph.variables.map(variableKey)]
  if (node && ['LOOP','ITERATE'].includes(node.type)) keys.push('index','item','previous')
  const refs = keys.map(key => ({ key, label: key }))
  if (node) for (const n of upstream(props.graph, node.id)) {
    refs.push({ key: n.id + '.output', label: n.label + ' · ' + n.id + '.output' })
  }
  return refs
})
const options = computed(() => {
  const result: { key: string; values?: string[] }[] = []
  const kind = props.node?.type || ''
  if (kind === 'HTTP') result.push({ key:'method', values:['GET','POST'] }, { key:'url' }, { key:'credentialRef' })
  if (kind === 'CONDITION') result.push({ key:'operator', values:['contains','equals','gt','lt','starts'] })
  if (kind === 'LIST') result.push({ key:'mode', values:['unique','sort','count','join','first','last','reverse','filter'] })
  if (kind === 'KNOWLEDGE') result.push({ key:'limit' })
  if (kind === 'AGGREGATE') result.push({ key:'mode', values:['first','join'] })
  if (['AGGREGATE','LIST','JOIN'].includes(kind)) result.push({ key:'separator' })
  if (['LOOP','ITERATE'].includes(kind)) result.push({ key:'limit' }, { key:'until' })
  if (['LOOP','ITERATE','SUBFLOW'].includes(kind)) result.push({ key:'workflowId' }, { key:'revision' })
  return result
})
function setOption(key: string, event: Event) {
  const v = (event.target as HTMLInputElement).value
  if (!props.node) return
  if (key === 'credentialRef' && v) delete props.node.config.needsCredential
  if (v) props.node.config[key] = v
  else delete props.node.config[key]
}
function chooseAgent(event: Event) {
  const id = (event.target as HTMLSelectElement).value
  if (!props.node) return
  if (!id) {
    delete props.node.agentId
    delete props.node.config.agentWorkspaceId
  } else {
    props.node.agentId = id
    props.node.config.agentWorkspaceId = props.workspace
  }
}
function selectText(event: Event) { (event.target as HTMLInputElement).select() }
function convert() {
  const n = props.node!
  n.config.input = [n.config.input, n.value].filter(Boolean).join('\n')
  n.value = ''
}
function ifEmptyRemoveModel() {
  if (props.node && !props.node.modelId) delete props.node.modelId
}
function insert(event: Event) {
  const el = event.target as HTMLSelectElement
  if (!el.value || !props.node) return
  const refText = '{{' + el.value + '}}'
  const dest = destination.value
  const assignment = typeof dest === 'number' && props.node.assignments?.[dest]
  if (assignment) assignment.value += refText
  else if (dest === 'value') props.node.value += refText
  else props.node.config.input = (props.node.config.input || '') + refText
  el.value = ''
}
function addVariable() {
  let i = 1
  while (props.graph.variables.some(v => v.name === 'var' + i)) i++
  props.graph.variables.push({ name:'var' + i, scope:'vars', type:'String', defaultValue:'' })
}
function addAssignment() {
  const list = props.node!.assignments ??= []
  const variable = props.graph.variables[0]
  list.push({ target: variable ? variableKey(variable) : 'vars.value', operation:'SET', value:'' })
}
function chooseTool(event: Event) {
  const tool = props.resources.tools[Number((event.target as HTMLSelectElement).value)]
  if (props.node) props.node.mcpTools = tool ? [{ serverId: tool.id, name: tool.tool }] : []
}
function focus(field: string) {
  const box = Array.from(panel.value?.querySelectorAll<HTMLElement>('[data-field]') || []).find(el => el.dataset.field === field)
  box?.scrollIntoView({ block:'center' })
  box?.querySelector<HTMLElement>('input,textarea,select,button')?.focus()
}
defineExpose({ focus })
</script>

<style scoped>
.agent-detail { display:flex; align-items:center; gap:10px; overflow-wrap:anywhere; }
.agent-detail small { display:block; margin-top:4px; }
.inspector { display:flex; flex-direction:column; gap:14px; font-size:13px; padding:14px; overflow-wrap:anywhere; }
.inspector > * { flex-shrink:0; }
.inspector label { display:grid; min-width:0; gap:6px; color:var(--mc-text-secondary); }
.inspector :is(input,select,textarea) { color:var(--mc-text-primary); background:var(--mc-bg); border:1px solid var(--mc-border); border-radius:8px; font:inherit; width:100%; min-width:0; padding:8px; }
.inspector :is(input,select,textarea):focus { outline:2px solid var(--mc-primary); }
.inspector textarea { resize:vertical; }
.inspector button { cursor:pointer; background:var(--mc-bg-muted); padding:6px 10px; color:var(--mc-primary); border-radius:7px; font-size:12px; }
fieldset { min-width:0; display:grid; padding:10px; gap:9px; border:1px solid var(--mc-border); border-radius:10px; }
legend { color:var(--mc-primary); }
.row,.pair { display:flex; align-items:center; gap:8px; }
.row b,.pair label { flex:1; }
</style>
