import { createApp, nextTick, reactive } from 'vue'
import { createI18n } from 'vue-i18n'
import { describe, expect, it, vi } from 'vitest'
import Inspector from '@/components/agent-graph/Inspector.vue'
import zh from '@/i18n/locales/zh-CN'
import { addNode, kinds, readGraph, type Kind } from '../model'

vi.mock('@/components/common/SkillIcon.vue', () => ({ default: { template: '<span class="icon" />' } }))

const id = '9007199254740993'
const resources = {
  models: [{ id, name: 'Model' }],
  tools: [{ id, name: 'Service', tool: 'read' }],
}

function mount(type: Kind) {
  const graph = reactive(readGraph({ version: 1, name: 'Flow', nodes: [], edges: [] }))
  addNode(graph, type, type, 0, 0)
  const node = graph.nodes[0]
  const host = document.createElement('div')
  const app = createApp(Inspector, {
    graph, node, resources, workspace: '781', variables: false,
    agents: [{ id, name: 'Alice', description: 'Review' }, { id:'123', name:'Bob' }],
  })
  app.use(createI18n({ legacy:false, locale:'zh-CN', messages:{ 'zh-CN':zh } }))
  app.mount(host)
  return { app, host, node }
}

describe('workflow node inspector', () => {
  it.each(kinds)('renders %s configuration with input and output controls', type => {
    const { app, host } = mount(type)
    try {
      expect(host.querySelector('[data-field="label"]')).toBeTruthy()
      expect(!!host.querySelector('[data-field="input"]')).toBe(type !== 'START')
      expect(!!host.querySelector('[data-field="edges"]')).toBe(type !== 'END')
      expect(host.textContent).not.toContain('graphEditor.')
    } finally { app.unmount() }
  })

  it('filters and binds a workspace agent without an independent model or tool editor', async () => {
    const { app, host, node } = mount('AGENT')
    try {
      const search = host.querySelector<HTMLInputElement>('input[type="search"]')!
      search.value = 'ali'
      search.dispatchEvent(new Event('input'))
      await nextTick()
      const picker = host.querySelector<HTMLSelectElement>('[data-field="agentId"] select')!
      expect(picker.options).toHaveLength(2)
      picker.value = id
      picker.dispatchEvent(new Event('change'))
      await nextTick()
      expect(node.agentId).toBe(id)
      expect(node.config.agentWorkspaceId).toBe('781')
      expect(host.querySelector('.agent-detail')?.textContent).toContain('Review')
      expect(host.querySelector('.agent-detail .icon')).toBeTruthy()
      expect(host.querySelector('[data-field="modelId"],[data-field="mcpTools"]')).toBeNull()
    } finally { app.unmount() }
  })

  it.each(['LLM', 'CLASSIFY', 'EXTRACT', 'MCP'] as const)('binds the selected %s resource by string ID', async type => {
    const { app, host, node } = mount(type)
    try {
      const field = type === 'MCP' ? 'mcpTools' : 'modelId'
      const picker = host.querySelector<HTMLSelectElement>(`[data-field="${field}"] select`)!
      picker.selectedIndex = 1
      picker.dispatchEvent(new Event('change'))
      await nextTick()
      if (type === 'MCP') expect(node.mcpTools).toEqual([{ serverId:id, name:'read' }])
      else expect(node.modelId).toBe(id)
    } finally { app.unmount() }
  })
})
