import { http } from '@/api'
import type { GraphDetail, GraphOptions, GraphPage, GraphQuery, GraphVersion } from '@/types/agentGraph'
import type { GraphRun, PreviewRequest, RunDetail, RunQuery } from '@/types/agentGraph'

export interface AgentGraphFeatures {
  readonly enabled: boolean
  readonly chatEnabled: boolean
  readonly openApiEnabled: boolean
}

const disabled: AgentGraphFeatures = Object.freeze({
  enabled: false,
  chatEnabled: false,
  openApiEnabled: false,
})

// Discovery fails closed without blocking the existing workspace navigation.
export async function loadAgentGraphFeatures(): Promise<AgentGraphFeatures> {
  try {
    const { data } = await http.get<AgentGraphFeatures>('/agent-graph-features')
    if (data?.enabled !== true) return disabled
    return {
      enabled: true,
      chatEnabled: data.chatEnabled === true,
      openApiEnabled: data.openApiEnabled === true,
    }
  } catch {
    return disabled
  }
}

// Never coerce a rounded JavaScript number back to a persistent identifier.
export function agentGraphId(value: unknown): string {
  if (typeof value !== 'string' || !/^[1-9]\d{0,18}$/.test(value) || BigInt(value) > 9223372036854775807n) {
    throw new TypeError('Expected an AgentGraph ID as a positive decimal string')
  }
  return value
}

const base = '/agent-graphs'
const graph = (id: string) => base + '/' + agentGraphId(id)
const run = (id:string, runId:string) => graph(id) + '/runs/' + agentGraphId(runId)
export type GraphAction = 'enable' | 'disable' | 'archive' | 'unarchive'

export const graphApi = {
  preview: (id:string, body:PreviewRequest) => http.post<RunDetail>(graph(id) + '/preview', body),
  runs: (id:string, params:RunQuery) => http.get<{items:GraphRun[];total:number|string}>(graph(id) + '/runs', { params }),
  run: (id:string, runId:string) => http.get<RunDetail>(run(id, runId)),
  stop: (id:string, runId:string) => http.post<RunDetail>(run(id, runId) + '/stop'),
  resume: (id:string, runId:string, waitId:string, answer:string) =>
    http.post<RunDetail>(run(id, runId) + '/resume', { waitId, answer }),
  resources: () => http.get<GraphOptions>(base + '/resources'),
  validate: (id: string) => http.post<NonNullable<GraphDetail['diagnostics']>>(graph(id) + '/validate'),
  publish: (id: string) => http.post<number>(graph(id) + '/publish'),
  list: (params: GraphQuery, manage: boolean) =>
    http.get<GraphPage>(manage ? base : base + '/runnable', { params }),
  detail: (id: string) => http.get<GraphDetail>(graph(id)),
  create: (name: string, description: string) => http.post<GraphDetail>(base, { name, description }),
  edit: (id: string, name: string, description: string) => http.put<GraphDetail>(graph(id), { name, description }),
  copy: (id: string, name: string) => http.post<GraphDetail>(graph(id) + '/copy', { name }),
  import: (definition: unknown) => http.post<GraphDetail>(base + '/import', definition),
  export: (id: string) => http.get<Record<string, unknown>>(graph(id) + '/export'),
  save: (id: string, definition: unknown) => http.put<GraphDetail>(graph(id) + '/draft', definition),
  action: (id: string, action: GraphAction) => http.post(graph(id) + '/' + action),
  remove: (id: string) => http.delete(graph(id)),
  versions: (id: string) => http.get<GraphVersion[]>(graph(id) + '/versions'),
  version: (id: string, revision: number) => http.get<Record<string, unknown>>(graph(id) + '/versions/' + revision),
  restore: (id: string, revision: number) => http.post<GraphDetail>(graph(id) + '/versions/' + revision + '/restore'),
}

export function graphError(error: unknown, t: (key: string) => string) {
  if (error instanceof SyntaxError) return t('agentGraph.errors.json')
  const response = (error as { response?: { data?: { data?: { hint?: string, nodeId?: string, field?: string } } } })?.response
  const issue = response?.data?.data
  if (!issue?.hint || !/^(agentGraph\.errors|graphCompiler)\.[a-zA-Z]+$/.test(issue.hint)) return t('agentGraph.errors.request')
  return [t(issue.hint), issue.nodeId, issue.field].filter(Boolean).join(' · ')
}
