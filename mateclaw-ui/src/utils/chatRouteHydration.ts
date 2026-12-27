type IdLike = string | number

interface RouteHydrationAgent {
  id: IdLike
}

interface RouteHydrationConversation {
  conversationId: string
}

type StreamStatusLike = string | null | undefined

export function resolveRouteHydrationQuery(options: {
  routeAgentId?: string
  routeConversationId?: string
  agents: RouteHydrationAgent[]
  conversations: RouteHydrationConversation[]
}): { agentId: string; conversationId: string } {
  let agentId = options.routeAgentId || ''
  const conversationId = options.routeConversationId || ''

  if (agentId && options.agents.length > 0 && !options.agents.some(a => String(a.id) === agentId)) {
    agentId = ''
  }

  return { agentId, conversationId }
}

export function resolveConversationAgentSelection(options: {
  routeAgentId?: string
  conversationAgentId?: IdLike | null
  currentAgentId?: IdLike | null
}): string {
  if (options.routeAgentId) return options.routeAgentId
  if (options.conversationAgentId != null) return String(options.conversationAgentId)
  if (options.currentAgentId != null) return String(options.currentAgentId)
  return ''
}

export function readTeamRunRouteQuery(query: Record<string, unknown>): {
  teamRunId?: string
  historyRunId?: string
  taskId?: string
  teamId?: string
  leadConversationId?: string
} {
  const teamRunId = typeof query.teamRunId === 'string' && query.teamRunId ? query.teamRunId : undefined
  const taskId = typeof query.taskId === 'string' && query.taskId ? query.taskId : undefined
  const teamId = typeof query.teamId === 'string' && query.teamId ? query.teamId : undefined
  const leadConversationId = typeof query.leadConversationId === 'string' && query.leadConversationId
    ? query.leadConversationId
    : undefined
  return {
    ...(teamRunId ? { teamRunId } : {}),
    ...(typeof query.historyRunId === 'string' && query.historyRunId ? { historyRunId: query.historyRunId } : {}),
    ...(taskId ? { taskId } : {}),
    ...(teamId ? { teamId } : {}),
    ...(leadConversationId ? { leadConversationId } : {}),
  }
}

export function readLegacyWorkerRouteContext(
  conversationId: string,
  query: Record<string, unknown>,
): {
  runId: string
  taskId: string
  teamId: string
  leadConversationId?: string
} | null {
  if (!conversationId.startsWith('team-task-')) return null
  const route = readTeamRunRouteQuery(query)
  if (!route.teamRunId || !route.taskId || !route.teamId) return null
  return {
    runId: route.teamRunId,
    taskId: route.taskId,
    teamId: route.teamId,
    ...(route.leadConversationId ? { leadConversationId: route.leadConversationId } : {}),
  }
}

// Keep a team entry recoverable from the server's conversation list as well as its URL.
export function createChatConversationId(teamId?: string): string {
  const prefix = teamId && /^\d+$/.test(teamId) ? `conv_team_${teamId}_` : 'conv_'
  return prefix + Date.now() + '_' + Math.random().toString(36).slice(2, 8)
}

export function conversationTeamId(conversationId?: string): string | undefined {
  return /^conv_team_(\d+)_/.exec(conversationId ?? '')?.[1]
}

export function buildChatRouteQuery(options: {
  currentQuery: Record<string, unknown>
  agentId?: string
  conversationId?: string
}): Record<string, string> {
  const currentConversationId = typeof options.currentQuery.conversationId === 'string'
    ? options.currentQuery.conversationId
    : undefined
  const preserveRunQuery = !options.conversationId
    || !currentConversationId
    || currentConversationId === options.conversationId
  const runQuery = preserveRunQuery ? readTeamRunRouteQuery(options.currentQuery) : {}
  const teamId = conversationTeamId(options.conversationId)
  return {
    ...(options.agentId ? { agentId: options.agentId } : {}),
    ...(options.conversationId ? { conversationId: options.conversationId } : {}),
    ...runQuery,
    ...(teamId ? { teamId } : {}),
  }
}

export function decideConversationResume(options: {
  currentConversationId?: string
  targetConversationId: string
  snapshotStreamStatus?: StreamStatusLike
  liveStreamStatus?: StreamStatusLike
}): {
  shouldResetLocalStream: boolean
  shouldRefreshMessages: boolean
  shouldReconnectStream: boolean
} {
  const switchingConversation = options.currentConversationId !== options.targetConversationId
  const hasLiveStatus = typeof options.liveStreamStatus === 'string' && options.liveStreamStatus.length > 0
  const running = hasLiveStatus
    ? options.liveStreamStatus === 'running'
    : options.snapshotStreamStatus === 'running'

  return {
    shouldResetLocalStream: switchingConversation,
    shouldRefreshMessages: true,
    shouldReconnectStream: running,
  }
}
