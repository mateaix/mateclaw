import { getCurrentScope, onScopeDispose, ref, toValue, watch, type MaybeRefOrGetter, type Ref } from 'vue'
import { teamRunApi, type TeamRun, type TeamRunPage } from '@/api'
import { subscribeTeamEvents, type TeamBoardEvent } from '@/composables/useTeamEvents'

type ApiResult<T> = T | { data: T }

export interface TeamRunsDependencies {
  listByConversation: (conversationId: string, cursor?: string) => Promise<ApiResult<TeamRun[] | TeamRunPage>>
  getRun: (runId: string) => Promise<ApiResult<TeamRun>>
  subscribe: (teamId: string, onEvent: (event: TeamBoardEvent) => void) => () => void
}

export interface UseTeamRunsOptions {
  teamId?: MaybeRefOrGetter<string | undefined>
  linkedRunId?: MaybeRefOrGetter<string | undefined>
  dependencies?: TeamRunsDependencies
}

const defaultDependencies: TeamRunsDependencies = {
  listByConversation: (conversationId, cursor) => teamRunApi.listByConversationPage(conversationId, {
    ...(cursor ? { cursor } : {}),
    limit: 20,
  }),
  getRun: runId => teamRunApi.get(runId),
  subscribe: subscribeTeamEvents,
}

function dataOf<T>(result: ApiResult<T>): T {
  return result !== null && typeof result === 'object' && 'data' in result
    ? (result as { data: T }).data
    : result as T
}

function uniqueRuns(runs: TeamRun[]): TeamRun[] {
  const byId = new Map<string, TeamRun>()
  for (const run of runs) {
    const current = byId.get(run.id)
    if (current?.projectionCompleteness === 'full' && run.projectionCompleteness !== 'full') continue
    byId.set(run.id, run)
  }
  return [...byId.values()]
}

function pageItems(value: TeamRun[] | TeamRunPage): TeamRun[] {
  return Array.isArray(value) ? value : value?.items ?? []
}

export function useTeamRuns(
  conversationId: MaybeRefOrGetter<string>,
  options: UseTeamRunsOptions = {},
): {
  runs: Ref<TeamRun[]>
  loading: Ref<boolean>
  error: Ref<unknown>
  nextCursor: Ref<string | null>
  loadingMore: Ref<boolean>
  refresh: () => Promise<void>
  loadMore: () => Promise<void>
  refreshRun: (runId: string) => Promise<void>
  stop: () => void
} {
  const dependencies = options.dependencies ?? defaultDependencies
  const runs = ref<TeamRun[]>([])
  const loading = ref(false)
  const error = ref<unknown>(null)
  const nextCursor = ref<string | null>(null)
  const loadingMore = ref(false)
  const subscriptions = new Map<string, () => void>()
  const inFlight = new Map<string, Promise<void>>()
  const trailingRefresh = new Set<string>()
  let generation = 0
  let stopped = false

  const cleanupSubscriptions = () => {
    subscriptions.forEach(cleanup => cleanup())
    subscriptions.clear()
  }

  const ensureSubscriptions = () => {
    const subscriptionGeneration = generation
    const teamIds = new Set(runs.value.map(run => run.teamId))
    const currentTeam = toValue(options.teamId)
    if (currentTeam) teamIds.add(currentTeam)
    for (const teamId of teamIds) {
      if (subscriptions.has(teamId)) continue
      subscriptions.set(teamId, dependencies.subscribe(teamId, (event) => {
        if (!stopped && subscriptionGeneration === generation) handleEvent(event)
      }))
    }
  }

  const replaceRun = (nextRun: TeamRun) => {
    const index = runs.value.findIndex(run => run.id === nextRun.id)
    if (index < 0) runs.value = [...runs.value, nextRun]
    else runs.value = runs.value.map((run, position) => position === index ? nextRun : run)
    ensureSubscriptions()
  }

  const refreshRun = (runId: string, requireTrailing = false): Promise<void> => {
    const activeGeneration = generation
    const requestKey = `${activeGeneration}:${runId}`
    const existing = inFlight.get(requestKey)
    if (existing) {
      if (requireTrailing) trailingRefresh.add(requestKey)
      return existing
    }
    const request = dependencies.getRun(runId)
      .then((result) => {
        if (!stopped && activeGeneration === generation) replaceRun(dataOf(result))
      })
      .catch((cause) => {
        if (!stopped && activeGeneration === generation) error.value = cause
      })
      .finally(() => {
        inFlight.delete(requestKey)
        if (!stopped && activeGeneration === generation && trailingRefresh.delete(requestKey)) {
          void refreshRun(runId)
        }
      })
    inFlight.set(requestKey, request)
    return request
  }

  function handleEvent(event: TeamBoardEvent) {
    const runId = typeof event.data.runId === 'string' ? event.data.runId : undefined
    if (!runId) return
    const index = runs.value.findIndex(run => run.id === runId)
    const eventConversationId = typeof event.data.leadConversationId === 'string'
      ? event.data.leadConversationId
      : undefined
    const linkedRunId = options.linkedRunId ? toValue(options.linkedRunId) : undefined
    if (index < 0 && runId !== linkedRunId && eventConversationId !== toValue(conversationId)) return
    if (index >= 0) {
      const current = runs.value[index]
      const status = typeof event.data.status === 'string' ? event.data.status as TeamRun['status'] : current.status
      const progress = event.data.progress && typeof event.data.progress === 'object'
        ? event.data.progress as TeamRun['progress']
        : current.progress
      runs.value = runs.value.map((run, position) => position === index
        ? { ...current, status, progress }
        : run)
    }
    const terminalEvent = ['completed', 'failed', 'cancelled', 'stopped'].includes(
      typeof event.data.status === 'string' ? event.data.status : '',
    ) || ['team_run_completed', 'team_run_failed', 'team_run_cancelled', 'team_run_stopped'].includes(event.event)
    const taskTransition = ['team_task_model_admission', 'team_task_retrying', 'team_task_retried', 'team_task_dispatched', 'team_task_failed',
      'team_task_completed', 'team_task_awaiting_approval', 'team_task_in_review'].includes(event.event)
    void refreshRun(runId, terminalEvent || taskTransition)
  }

  const refresh = async () => {
    const activeGeneration = ++generation
    runs.value = []
    nextCursor.value = null
    loadingMore.value = false
    cleanupSubscriptions()
    ensureSubscriptions()
    inFlight.clear()
    trailingRefresh.clear()
    loading.value = true
    error.value = null
    try {
      const id = toValue(conversationId)
      const linkedRunId = options.linkedRunId ? toValue(options.linkedRunId) : undefined
      const [listedResult, linkedResult] = await Promise.allSettled([
        id ? dependencies.listByConversation(id) : Promise.resolve([]),
        linkedRunId ? dependencies.getRun(linkedRunId) : Promise.resolve(undefined),
      ])
      if (stopped || activeGeneration !== generation) return
      const listedPayload = listedResult.status === 'fulfilled' ? dataOf(listedResult.value) : []
      const listed = pageItems(listedPayload)
      nextCursor.value = Array.isArray(listedPayload) ? null : listedPayload.nextCursor
      const linked = linkedResult.status === 'fulfilled' && linkedResult.value
        ? dataOf(linkedResult.value)
        : undefined
      runs.value = uniqueRuns([...listed, ...(linked ? [linked] : []), ...runs.value])
      if (linkedResult.status === 'rejected') error.value = linkedResult.reason
      else if (listedResult.status === 'rejected') error.value = listedResult.reason
      ensureSubscriptions()
    } catch (cause) {
      if (!stopped && activeGeneration === generation) error.value = cause
    } finally {
      if (!stopped && activeGeneration === generation) loading.value = false
    }
  }

  const loadMore = async () => {
    const cursor = nextCursor.value
    const id = toValue(conversationId)
    const activeGeneration = generation
    if (!cursor || !id || loadingMore.value) return
    loadingMore.value = true
    try {
      const payload = dataOf(await dependencies.listByConversation(id, cursor))
      if (stopped || activeGeneration !== generation) return
      runs.value = uniqueRuns([...runs.value, ...pageItems(payload)])
      nextCursor.value = Array.isArray(payload) ? null : payload.nextCursor
      ensureSubscriptions()
    } catch (cause) {
      if (!stopped && activeGeneration === generation) error.value = cause
    } finally {
      if (!stopped && activeGeneration === generation) loadingMore.value = false
    }
  }

  const stopWatch = watch(
    [() => toValue(conversationId), () => toValue(options.teamId), () => options.linkedRunId ? toValue(options.linkedRunId) : undefined],
    () => { void refresh() },
    { immediate: true },
  )

  const stop = () => {
    if (stopped) return
    stopped = true
    generation += 1
    stopWatch()
    cleanupSubscriptions()
    trailingRefresh.clear()
  }
  if (getCurrentScope()) onScopeDispose(stop)

  return { runs, loading, loadingMore, error, nextCursor, refresh, loadMore, refreshRun, stop }
}
