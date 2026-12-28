import type { RouteRecordRaw } from 'vue-router'
import type { useWorkspaceStore } from '@/stores/useWorkspaceStore'
import { agentGraphId, loadAgentGraphFeatures } from '@/api/agentGraph'

type Access = Pick<ReturnType<typeof useWorkspaceStore>, 'accessLoaded' | 'isGlobalAdmin' | 'isAtLeast' | 'currentWorkspaceId'>
type Section = 'library' | 'designer' | 'history' | 'api'

export function graphRole(store: Access) {
  if (!store.accessLoaded || !store.currentWorkspaceId) return null
  if (store.isGlobalAdmin || store.isAtLeast('admin')) return 'admin'
  return store.isAtLeast('member') ? 'member' : null
}

export async function canVisitGraph(store: Access, section: Section, id: unknown) {
  const role = graphRole(store)
  if (!role || (section !== 'library' && role !== 'admin')) return false
  if (section !== 'library') {
    try { agentGraphId(id) } catch { return false }
  }
  const workspace = store.currentWorkspaceId
  const features = await loadAgentGraphFeatures()
  return features.enabled && (section !== 'api' || features.openApiEnabled)
    && store.currentWorkspaceId === workspace && graphRole(store) === role
}

export const agentGraphRoutes: RouteRecordRaw[] = [
  {
    path: 'workflows',
    name: 'AgentGraphs',
    component: () => import('@/views/AgentGraph/Library.vue'),
    meta: { title: 'Workflows', graphSection: 'library' },
  },
  {
    path: 'workflows/:id/designer',
    name: 'AgentGraphDesigner',
    component: () => import('@/views/AgentGraph/Designer.vue'),
    meta: { title: 'Workflow draft', graphSection: 'designer' },
  },
  {
    path: 'workflows/:id/history',
    name: 'AgentGraphHistory',
    component: () => import('@/views/AgentGraph/Definition.vue'),
    meta: { title: 'Workflow versions', graphSection: 'history' },
  },
  {
    path: 'workflows/:id/api',
    name: 'AgentGraphApi',
    component: () => import('@/views/AgentGraph/Api.vue'),
    meta: { title: 'Workflow API', graphSection: 'api' },
  },
]
