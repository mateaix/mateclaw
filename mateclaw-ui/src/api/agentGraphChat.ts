import { http } from '@/api'
import { agentGraphId } from '@/api/agentGraph'
import { handleAuthFailure, updateTokenFromHeader } from '@/utils/auth'
import type { GraphRun } from '@/types/agentGraph'

export interface GraphConversation {
  id:string
  graphId:string
  name:string
  title:string
  revision:number
  lastActiveAt:string
  pinned:boolean
  archived:boolean
  available:boolean
  status:GraphRun['status'] | 'IDLE'
  runId?:string | null
}
export interface GraphTurn {
  runId:string
  turn:number
  status:GraphRun['status']
  question:string
  answer?:string | null
  intermediate:{ type:string; text:string }[]
  sequence:number
  waitId?:string | null
  createdAt?:string
}
export interface GraphEvent {
  runId:string
  turn:number
  sequence:number
  type:string
  text?:string
  waitId?:string
}
export interface Approval {
  conversationId:string
  runId:string
  turn:number
  waitId:string
  prompt:string
}
export type Reply = Pick<Approval,'runId' | 'turn' | 'waitId'> & { answer:string }
export type ChatRequest = Reply | { message:string; requestId:string }
type Page<T> = { items:T[]; total:string | number }
const base = '/agent-graph-chats'
const path = (id:string) => base + '/' + agentGraphId(id)
export const chatApi = {
  list: (archived:boolean, page:number) =>
    http.get<Page<GraphConversation>>(base, { params:{ archived, page, size:40 } }),
  create: (graphId:string) => http.post<GraphConversation>(base, { graphId:agentGraphId(graphId) }),
  get: (id:string) => http.get<GraphConversation>(path(id)),
  edit: (id:string, edit:Partial<Pick<GraphConversation,'archived' | 'pinned' | 'title'>>) =>
    http.put(path(id), edit),
  remove: (id:string) => http.delete(path(id)),
  messages: (id:string, page:number) => http.get<Page<GraphTurn>>(path(id) + '/messages', { params:{ page, size:20 } }),
  stop: (id:string, runId:string) => http.post(path(id) + '/stop', { runId:agentGraphId(runId) }),
  approvals: (page:number) => http.get<Approval[]>(base + '/approvals', { params:{ page, size:20 } }),
  approve: (id:string, reply:Reply) => http.post(path(id) + '/approve', reply),
}

export async function streamChat(id:string, body:ChatRequest, workspace:string, signal:AbortSignal) {
  const response = await fetch('/api/v1' + path(id) + ('message' in body ? '/stream' : '/resume'), {
    method:'POST', signal, body:JSON.stringify(body),
    headers:{
      'Content-Type':'application/json', Accept:'text/event-stream',
      'X-Workspace-Id':workspace, Authorization:'Bearer ' + localStorage.getItem('token'),
      'Accept-Language':localStorage.getItem('mateclaw_locale') || 'zh-CN',
    },
  })
  if (signal.aborted) return
  if (response.status === 401) handleAuthFailure()
  if (!response.ok || !response.body || !response.headers.get('content-type')?.includes('text/event-stream')) {
    throw Object.assign(new Error('Workflow chat unavailable'), { code:response.status })
  }
  updateTokenFromHeader(Object.fromEntries(response.headers.entries()))
  return response.body
}
