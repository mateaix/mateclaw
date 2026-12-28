export type GraphFilter = 'active' | 'draft' | 'published' | 'archived'

export interface GraphSummary {
  id: string
  name: string
  revision: number | null
  description?: string
  nodeCount?: number
  enabled?: boolean
  archived?: boolean
  updateTime?: string
}

export interface GraphOptions {
  models: { id: string; name: string }[]
  tools: { id: string; name: string; tool: string }[]
}

export const runStatuses = ['PENDING','RUNNING','WAITING_INPUT','WAITING_APPROVAL','SUCCEEDED','FAILED','CANCELLED','TIMEOUT'] as const
export type GraphRun = {
  id: string
  status: typeof runStatuses[number]
  revision?: number | null
  source: string
  startedAt: string
  elapsedMs: number | string | null
}
export type PreviewRequest = {
  input: string
  variables: Record<string,string>
  definition?: unknown
  confirmed: boolean
}
export type TraceStep = {
  path: string
  status: GraphRun['status'] | 'WAITING'
  branch: string
  elapsedMs: number | string
  input: string
  output: string
  tools: string[]
  changes: { key:string; type:string; operation:string; before:string; after:string }[]
}
export type RunDetail = {
  run: GraphRun
  snapshot: {
    input: string
    nodes: { path:string; label:string; type:string; routes:Record<string,string> }[]
  }
  steps: TraceStep[]
  output: string
  failure?: { nodeId?:string; field:string; hint:string; code:string } | null
  controllable: boolean
  waitId?: string | null
}
export type RunQuery = {
  from?: string
  to?: string
  status?: string
  source?: string
  revision?: number
  page: number
  size: number
}

export interface GraphDetail {
  graph: GraphSummary
  definition: Record<string, unknown>
  diagnostics?: { nodeId?: string; field: string; code: string; hint: string }[]
}

export interface GraphVersion {
  revision: number
  note: string | null
  createdBy: string
  createTime: string
}

export interface GraphQuery {
  page: number
  size: number
  q: string
  status?: GraphFilter
}

export interface GraphPage {
  items: GraphSummary[]
  total: string | number
}
