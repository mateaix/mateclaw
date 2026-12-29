import { computed, onBeforeUnmount, ref, shallowRef } from 'vue'
import { agentGraphId, graphApi, graphError } from '@/api/agentGraph'
import type { PreviewRequest, RunDetail, TraceStep } from '@/types/agentGraph'
import type { RunState } from './model'

export const canonicalPath = (path:string) => path.replace(/\[\d+\]/g, '')
export const inProgress = (status?:string) =>
  !!status && ['RUNNING','PENDING','WAITING_INPUT','WAITING_APPROVAL'].includes(status)

export function canvasStates(steps: TraceStep[], status?:string) {
  const states = new Map<string,RunState>()
  for (const step of steps) {
    if (step.path.includes('/')) continue
    const state = step.status === 'WAITING' ? 'waiting' : step.status === 'SUCCEEDED' ? 'succeeded'
      : step.status === 'RUNNING' ? 'running' : 'failed'
    states.set(step.path, state)
  }
  if (status && !inProgress(status)) {
    for (const [path, state] of states) {
      if (state === 'waiting' || state === 'running') states.delete(path)
    }
  }
  return states
}

export function usePreview(id:string, key:string, allowed:()=>boolean, t:(key:string)=>string) {
  const detail = shallowRef<RunDetail>()
  const busy = ref(false)
  const warning = ref('')
  const active = computed(() => inProgress(detail.value?.run.status))
  let generation = 0
  let timer: ReturnType<typeof setTimeout> | undefined
  let closed = false

  function current(ticket:number) {
    return !closed && ticket === generation && allowed()
  }
  function remember(runId?:string) {
    try {
      if (runId) sessionStorage.setItem(key, runId)
      else sessionStorage.removeItem(key)
    } catch { /* History remains available when browser storage is disabled. */ }
  }
  function accept(data:RunDetail) {
    detail.value = data
    warning.value = ''
    remember(active.value ? data.run.id : undefined)
    if (active.value) schedule(data.run.id, data.run.status.startsWith('WAITING') ? 2500 : 650)
  }
  function schedule(runId:string, delay:number) {
    clearTimeout(timer)
    timer = setTimeout(() => void refresh(runId), delay)
  }
  async function refresh(runId:string) {
    if (closed || !allowed()) return
    const ticket = ++generation
    try {
      const { data } = await graphApi.run(id, runId)
      if (current(ticket)) accept(data)
    } catch (e) {
      if (!current(ticket)) return
      const status = (e as {response?:{status?:number}})?.response?.status
      if (status === 401 || status === 403 || status === 404) {
        remember()
        detail.value = undefined
        warning.value = graphError(e,t)
      } else {
        warning.value = t('graphRun.reconnecting')
        schedule(runId, 3000)
      }
    }
  }
  async function send(call:()=>Promise<{ data:RunDetail }>) {
    if (busy.value || closed || !allowed()) return
    clearTimeout(timer)
    const ticket = ++generation
    busy.value = true
    try {
      const { data } = await call()
      if (!current(ticket)) return
      accept(data)
      return true
    } catch (e) {
      if (!current(ticket)) return
      warning.value = graphError(e,t)
      if (detail.value && active.value) schedule(detail.value.run.id, 1800)
    } finally {
      if (current(ticket)) busy.value = false
    }
  }
  async function reconnect(requested?:unknown) {
    try {
      const runId = requested || sessionStorage.getItem(key)
      if (runId) await refresh(agentGraphId(runId))
    } catch { remember() }
  }
  onBeforeUnmount(() => {
    closed = true
    ++generation
    clearTimeout(timer)
  })
  return {
    detail, active, busy, warning, reconnect,
    start: (body:PreviewRequest) => send(() => graphApi.preview(id, body)),
    stop: () => send(() => graphApi.stop(id, detail.value!.run.id)),
    resume: (answer:string) => {
      const target = detail.value
      if (target?.waitId) return send(() => graphApi.resume(id, target.run.id, target.waitId!, answer))
    },
  }
}
