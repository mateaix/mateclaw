export const groups = {
  base: ['START', 'END'],
  ai: ['AGENT', 'LLM', 'CLASSIFY', 'EXTRACT'],
  knowledge: ['KNOWLEDGE', 'DOCUMENT'],
  logic: ['CONDITION', 'LOOP', 'ITERATE', 'PARALLEL', 'JOIN'],
  data: ['ASSIGN', 'AGGREGATE', 'TEMPLATE', 'LIST'],
  tools: ['MCP', 'HTTP', 'CODE'],
  interaction: ['INPUT', 'OUTPUT', 'APPROVAL'],
  reuse: ['SUBFLOW'],
} as const

export type Kind = typeof groups[keyof typeof groups][number]
export const kinds = Object.values(groups).flat()
export const types = ['String', 'Number', 'Boolean', 'Object', 'Array'] as const
export const operations = ['SET', 'ADD', 'APPEND', 'CLEAR', 'RESET'] as const
export type Variable = {
  scope: 'vars' | 'conversation'
  name: string
  type: typeof types[number]
  description?: string
  defaultValue: string
}
export type Assignment = { target: string; operation: typeof operations[number]; value: string }
export type Step = {
  id: string
  type: Kind
  x: number
  y: number
  label: string
  description?: string
  value: string
  config: Record<string, string>
  agentId?: string
  modelId?: string
  mcpTools?: { serverId: string; name: string }[]
  skillIds?: string[]
  assignments?: Assignment[]
}
export type Link = { source: string; target: string; branch?: string | null }
export type Definition = { version: 1; name: string; nodes: Step[]; edges: Link[]; variables: Variable[] }
export type Agent = { id: string; name: string; icon?: string; description?: string }

export function filterAgents(agents: Agent[], query: string) {
  const term = query.trim().toLowerCase()
  return agents.filter(a => a.name.toLowerCase().includes(term) || a.id.includes(term))
}
export type Issue = { nodeId?: string; field: string; code: string; reference?: string; hint?: string }
export type RunState = 'idle' | 'running' | 'succeeded' | 'failed' | 'waiting'

export const branches = (type: Kind) => ['CONDITION', 'CLASSIFY', 'PARALLEL', 'APPROVAL'].includes(type)
export const variableKey = (v: Variable) => v.scope + '.' + v.name
export const draftKey = (workspace: string, user: string, id: string) =>
  'mateclaw:agent-graph:v1:' + JSON.stringify([workspace, user, id])

const settings = ['input', 'limit', 'method', 'mode', 'operator', 'revision', 'separator', 'until', 'url',
  'workflowId', 'credentialRef', 'agentWorkspaceId', 'onError', 'timeoutSeconds', 'needsCredential']
const secretName = /api[-_]?key|password|token|secret|authorization|cookie/i
const secret = /authorization\s*[:=]|bearer\s+\S+|enc:v1:|-----BEGIN .*PRIVATE KEY|(?:api[-_]?key|password|token|secret|cookie)["'\s]*[:=]|https?:\/\/[^/\s]*@/i

function requireShape(condition: unknown): asserts condition {
  if (!condition) throw new SyntaxError('Invalid workflow definition')
}

function fields(value: unknown, keys: string[]) {
  requireShape(value && typeof value === 'object' && !Array.isArray(value))
  requireShape(Object.keys(value).every(k => keys.includes(k)))
}

function strings(...values: unknown[]) {
  requireShape(values.every(v => v == null || (typeof v === 'string' && !secret.test(v))))
}

// Never use a label as an identity or implicitly resolve an external resource by name.
export function readGraph(raw: unknown, external = false): Definition {
  const graph: Definition = JSON.parse(JSON.stringify(raw))
  fields(graph, ['name', 'version', 'nodes', 'edges', 'variables'])
  requireShape(graph.version === 1 && typeof graph.name === 'string')
  strings(graph.name)
  graph.variables ??= []
  requireShape(Array.isArray(graph.variables) && Array.isArray(graph.nodes) && Array.isArray(graph.edges))
  requireShape(graph.nodes.length <= 1000 && graph.edges.length <= 4000)
  const ids = new Set<string>()
  graph.nodes.forEach((node, i) => {
    fields(node, ['id', 'type', 'label', 'value', 'description', 'config', 'agentId', 'modelId', 'x', 'y',
      'assignments', 'mcpTools', 'skillIds'])
    strings(node.id, node.label, node.value, node.description, node.agentId, node.modelId)
    requireShape(node.id && !ids.has(node.id) && kinds.includes(node.type))
    ids.add(node.id)
    node.label ??= node.type
    node.value ??= ''
    node.x ??= (i % 3) * 270
    node.y ??= Math.floor(i / 3) * 165
    requireShape(Number.isFinite(node.x) && Number.isFinite(node.y))
    node.config ??= {}
    const c = node.config
    if (external) {
      delete c.agentWorkspaceId
      if (c.bearer != null) {
        const match = /^(\{\{)?(env\.[A-Za-z_]\w*)(\}\})?$/.exec(c.bearer)
        requireShape(node.type === 'HTTP' && typeof c.bearer === 'string' && !c.credentialRef)
        // A bare legacy name cannot be distinguished from a pasted token. Keep only a repair flag.
        if (match && !!match[1] === !!match[3]) c.credentialRef = match[2]
        else if (c.bearer) c.needsCredential = 'true'
        delete c.bearer
      }
    }
    fields(c, settings)
    requireShape(c.needsCredential == null || (node.type === 'HTTP' && c.needsCredential === 'true' && !c.credentialRef))
    strings(...Object.values(c))
    requireShape(!c.url?.includes('?') && (!c.credentialRef || /^env\.[A-Za-z_]\w*$/.test(c.credentialRef)))
    for (const key of ['mcpTools', 'skillIds', 'assignments'] as const) {
      requireShape(node[key] == null || Array.isArray(node[key]))
    }
    node.mcpTools?.forEach(tool => {
      fields(tool, ['serverId', 'name'])
      strings(tool.serverId, tool.name)
    })
    strings(...(node.skillIds || []))
    node.assignments?.forEach(a => {
      fields(a, ['target', 'operation', 'value'])
      strings(a.target, a.value)
      requireShape(operations.includes(a.operation) && !secretName.test(a.target))
    })
  })
  graph.edges.forEach(edge => {
    fields(edge, ['source', 'target', 'branch'])
    strings(edge.source, edge.target, edge.branch)
    requireShape(ids.has(edge.source) && ids.has(edge.target))
  })
  graph.variables.forEach(v => {
    fields(v, ['scope', 'name', 'type', 'description', 'defaultValue'])
    strings(v.name, v.description, v.defaultValue)
    requireShape(['vars', 'conversation'].includes(v.scope) && types.includes(v.type) && !secretName.test(v.name))
  })
  return graph
}

export function canConnect(graph: Definition, link: Link, replacing = -1) {
  const from = graph.nodes.find(n => n.id === link.source)
  const to = graph.nodes.find(n => n.id === link.target)
  if (!from || !to || from === to || from.type === 'END' || to.type === 'START') return false
  if (branches(from.type) ? !['yes', 'no'].includes(link.branch || '') : !!link.branch) return false
  return !graph.edges.some((e, index) => index !== replacing &&
    e.source === link.source && (e.branch || '') === (link.branch || ''))
}

export function connect(graph: Definition, link: Link, replacing = -1) {
  if (!canConnect(graph, link, replacing)) return false
  if (replacing < 0) graph.edges.push(link)
  else graph.edges.splice(replacing, 1, link)
  return true
}

export function addNode(graph: Definition, type: Kind, label: string, x: number, y: number, copy?: Step) {
  const id = 'n_' + Array.from(crypto.getRandomValues(new Uint8Array(8)), b => b.toString(16).padStart(2,'0')).join('')
  const step: Step = copy ? JSON.parse(JSON.stringify(copy)) : { type, value: '', config: {} }
  Object.assign(step, { id, label, x, y })
  graph.nodes.push(step)
  return id
}

export function removeNode(graph: Definition, id: string) {
  graph.nodes = graph.nodes.filter(n => n.id !== id)
  graph.edges = graph.edges.filter(e => e.source !== id && e.target !== id)
}

export function upstream(graph: Definition, id: string) {
  const ancestors = new Set<string>()
  const pending = [id]
  while (pending.length) {
    const parent = pending.pop()
    for (const e of graph.edges) {
      if (e.target !== parent || e.source === id || ancestors.has(e.source)) continue
      ancestors.add(e.source)
      pending.push(e.source)
    }
  }
  return graph.nodes.filter(n => ancestors.has(n.id))
}

export function inspect(graph: Definition, agents: Agent[], workspace: string) {
  const issues: Issue[] = []
  const variables = new Set<string>()
  const bindings = new Map<string, string>()
  for (const [i, v] of graph.variables.entries()) {
    const key = variableKey(v)
    if (!/^[a-zA-Z][\w-]{0,47}$/.test(v.name) || variables.has(key)) {
      issues.push({ field: 'variables.' + i, code: 'variable', reference: key })
    }
    variables.add(key)
  }
  for (const n of graph.nodes) {
    if (n.type !== 'ASSIGN' || n.assignments?.length || !/^[a-zA-Z][\w-]{0,47}$/.test(n.value)) continue
    const key = 'vars.' + n.value
    if (variables.has(key) || bindings.has(key)) {
      issues.push({ nodeId:n.id, field:'value', code:'variable', reference:key })
    } else bindings.set(key, n.id)
  }
  for (const n of graph.nodes) {
    const issue = (field: string, code: string, reference?: string) =>
      issues.push({ nodeId: n.id, field, code, reference })
    const c = n.config
    if (!n.label.trim()) issue('label', 'required')
    if (n.type === 'AGENT') {
      if (!n.agentId || c.agentWorkspaceId !== workspace || !agents.some(a => a.id === n.agentId)) {
        issue('agentId', 'agent', n.agentId)
      }
      if (n.value) issue('value', 'standalone')
    }
    if (n.modelId || ['CLASSIFY', 'LLM', 'EXTRACT'].includes(n.type)) issue('modelId', 'model', n.modelId)
    if (n.type === 'MCP' && !n.mcpTools?.length) issue('mcpTools', 'tool')
    n.mcpTools?.forEach(tool => issue('mcpTools', 'tool', tool.serverId + ' / ' + tool.name))
    n.skillIds?.forEach(id => issue('skillIds', 'skill', id))
    if (n.type === 'SUBFLOW' || c.workflowId) issue('workflowId', 'subflow', [c.workflowId, c.revision].filter(Boolean).join(' / '))
    if (n.type === 'HTTP' && !c.url) issue('url', 'required')
    if (c.needsCredential) issue('credentialRef', 'rebindCredential')
    if (['CONDITION', 'TEMPLATE', 'CODE'].includes(n.type) && !n.value.trim()) issue('value', 'required')
    if (c.timeoutSeconds && !/^[1-9]\d{0,4}$/.test(c.timeoutSeconds)) issue('timeoutSeconds', 'timeout')
    if (c.credentialRef) issue('credentialRef', 'environment', c.credentialRef)
    if (n.type === 'ASSIGN' && !n.assignments?.length && !/^[a-zA-Z][\w-]{0,47}$/.test(n.value)) issue('assignments', 'required')
    n.assignments?.forEach((a, i) => {
      if (!variables.has(a.target)) issue('assignments.' + i, 'variable', a.target)
    })
    const values = { value: n.value, ...c, ...Object.fromEntries((n.assignments || []).map((a, i) => ['assignments.' + i, a.value])) }
    for (const [field, value] of Object.entries(values)) {
      for (const match of String(value).matchAll(/\{\{\s*([\w-]+)\.([\w-]+)/g)) {
        const [, scope, key] = match
        if (scope === 'env') issue(field, 'environment', scope + '.' + key)
        else if (scope === 'vars' || scope === 'conversation') {
          const source = bindings.get(scope + '.' + key)
          if (!variables.has(scope + '.' + key) && (!source || !upstream(graph, n.id).some(a => a.id === source))) {
            issue(field, 'variable', scope + '.' + key)
          }
        } else if (!['sys','input','item','previous'].includes(scope) &&
          !upstream(graph, n.id).some(a => a.id === scope)) issue(field, 'reference', scope)
      }
    }
    if (branches(n.type)) {
      for (const branch of ['yes', 'no']) {
        if (!graph.edges.some(e => e.source === n.id && e.branch === branch)) issue('edges', 'branch', branch)
      }
    }
  }
  graph.edges.forEach((e, index) => {
    if (!canConnect(graph, e, index)) issues.push({ nodeId: e.source, field: 'edges', code: 'port' })
  })
  return issues
}
