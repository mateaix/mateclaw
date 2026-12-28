import { http } from '@/api'
import { agentGraphId } from './agentGraph'

export type Scope = 'run' | 'query' | 'stop' | 'approve'
export type KeyAction = 'enable' | 'disable' | 'revoke'
export type KeyForm = { name:string; scopes:Scope[]; days:number; rpm:number }
export type GraphKey = Omit<KeyForm,'days'> & {
  id:string; enabled:boolean; expiresAt:string; lastUsedAt?:string; revokedAt?:string
}
type Call = { keyId:string; operation:string; status:number; time:string }
export type Settings = { enabled:boolean; keys:GraphKey[]; calls:Call[] }
const path = (graph:string) => '/agent-graphs/' + agentGraphId(graph) + '/api'

export const graphKeys = {
  settings: (graph:string) => http.get<Settings>(path(graph)),
  toggle: (graph:string, enabled:boolean) => http.put(path(graph), { enabled }),
  issue: (graph:string, form:KeyForm) => http.post<{ id:string; token:string }>(path(graph) + '/keys', form),
  change: (graph:string, key:string, action:KeyAction) =>
    http.post(path(graph) + '/keys/' + agentGraphId(key) + '/' + action),
}
