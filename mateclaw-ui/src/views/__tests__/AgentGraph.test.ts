import { createApp, type App } from 'vue'
import { createI18n } from 'vue-i18n'
import ElementPlus from 'element-plus'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { http } from '@/api'
import { agentGraphRoutes, canVisitGraph } from '@/router/agentGraph'
import Library from '../AgentGraph/Library.vue'
import layout from '../layout/MainLayout.vue?raw'
import routes from '@/router/index.ts?raw'
import triggers from '../Scheduler/TriggersPanel.vue?raw'
import zh from '@/i18n/locales/zh-CN'
import en from '@/i18n/locales/en-US'

const workspace = vi.hoisted(() => ({
  currentWorkspaceId: '781',
  accessLoaded: true,
  isGlobalAdmin: false,
  isAtLeast: vi.fn((_role?: string) => true),
}))

vi.mock('@/api', () => ({ http: { get: vi.fn() } }))
vi.mock('@/stores/useWorkspaceStore', () => ({ useWorkspaceStore: () => workspace }))
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }))

let app: App | undefined
afterEach(() => {
  app?.unmount()
  app = undefined
  vi.resetAllMocks()
})

describe('AgentGraph navigation', () => {
  it('keeps the two libraries, menu entries and trigger source separate', () => {
    const graph = layout.indexOf("path: '/workflows'")
    expect(graph).toBeGreaterThan(0)
    expect(graph).toBeLessThan(layout.indexOf("path: '/enterprise'"))
    expect(layout).toContain('graphVisible.value ?')
    expect(routes).toContain("name: 'SettingsWorkflows'")
    expect(routes).toContain("import('@/views/Workflows.vue')")
    expect(routes).toContain('...agentGraphRoutes')
    expect(triggers).toContain('workflowApi.list(')
    expect(triggers).not.toContain('graphApi')
    expect(agentGraphRoutes.map(r => r.path)).toEqual([
      'workflows', 'workflows/:id/designer', 'workflows/:id/history', 'workflows/:id/api',
    ])
    expect(agentGraphRoutes.every(r => typeof r.component === 'function')).toBe(true)
  })

  it('denies direct links when disabled, unprivileged or outside the released scope', async () => {
    const id = '9007199254740993'
    vi.mocked(http.get).mockResolvedValueOnce({ data: { enabled: false } })
    expect(await canVisitGraph(workspace, 'library', undefined)).toBe(false)
    vi.mocked(http.get).mockResolvedValue({ data: { enabled: true } })
    expect(await canVisitGraph(workspace, 'designer', id)).toBe(true)
    expect(await canVisitGraph(workspace, 'designer', '1.2')).toBe(false)
    expect(await canVisitGraph(workspace, 'api', id)).toBe(false)
    vi.mocked(http.get).mockResolvedValue({ data: { enabled: true, openApiEnabled: true } })
    expect(await canVisitGraph(workspace, 'api', id)).toBe(true)
    workspace.isAtLeast.mockImplementation((role?: string) => role === 'member')
    expect(await canVisitGraph(workspace, 'api', id)).toBe(false)
    expect(await canVisitGraph(workspace, 'library', undefined)).toBe(true)
    expect(await canVisitGraph(workspace, 'history', id)).toBe(false)
    expect(await canVisitGraph(workspace, 'designer', id)).toBe(false)
    workspace.isAtLeast.mockReturnValue(false)
    expect(await canVisitGraph(workspace, 'library', undefined)).toBe(false)
  })

  it.each([true, false])('renders the library with management access %s', async manage => {
    workspace.isAtLeast.mockImplementation((role?: string) => manage || role === 'member')
    vi.mocked(http.get).mockResolvedValue({ data: {
      items: [{ id: '9007199254740993', name: 'Test graph', revision: 2, nodeCount: 5 }], total: '15',
    } })
    const root = document.createElement('div')
    app = createApp(Library)
    app.use(ElementPlus)
    app.use(createI18n({ legacy: false, locale: 'zh', messages: { zh: { agentGraph: zh.agentGraph }, en: { agentGraph: en.agentGraph } } }))
    app.mount(root)
    await vi.waitFor(() => expect(root.textContent).toContain('Test graph'))
    expect(root.textContent).toContain('v2')
    expect(root.querySelector('.el-pagination')).not.toBeNull()
    expect(root.textContent?.includes(zh.agentGraph.create)).toBe(manage)
    expect(root.textContent?.includes(zh.agentGraph.editor)).toBe(manage)
    expect(http.get).toHaveBeenCalledWith(manage ? '/agent-graphs' : '/agent-graphs/runnable', expect.any(Object))
    expect(Object.keys(zh.agentGraph)).toEqual(Object.keys(en.agentGraph))
  })
})
