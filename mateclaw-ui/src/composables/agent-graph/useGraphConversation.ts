import { reactive } from 'vue'
import { chatApi, streamChat, type GraphConversation, type GraphTurn, type ChatRequest } from '@/api/agentGraphChat'
import { applyGraphEvent, mergeTurns, readGraphStream } from './useGraphStream'

export function chatError(error:unknown) {
  const e = error as { response?:{status:number}; code?:number }
  switch (e?.response?.status ?? e?.code) {
    case 401: case 403: return 'denied'
    case 404: return 'missing'
    case 409: return 'conflict'
    case 429: return 'busy'
    default: return 'offline'
  }
}

export function useGraphConversation(id:string, workspace:string, valid:()=>boolean, visible:()=>boolean,
  changed:(row:GraphConversation)=>void) {
  const state = reactive({
    id, info:undefined as GraphConversation|undefined, turns:[] as GraphTurn[], total:0,
    draft:'', scroll:undefined as number|undefined, unread:false, progress:0,
    loading:false, sending:false, stopping:false, pending:'', error:'', live:false,
  })
  let epoch = 0
  let controller:AbortController|undefined
  let timer:ReturnType<typeof setTimeout>|undefined
  let disposed = false
  const current = () => !disposed && valid()
  function fail(error:unknown) {
    state.error = chatError(error)
    if (['denied','missing'].includes(state.error)) {
      state.info = undefined
      state.turns = []
      state.draft = ''
    }
  }
  function schedule() {
    clearTimeout(timer)
    if (current() && state.info?.runId && !state.sending) {
      timer = setTimeout(() => void refresh(), state.info.status === 'RUNNING' ? 1200 : 4500)
    }
  }

  async function refresh(older = false) {
    if (!current() || state.sending || (older && state.loading)) return
    clearTimeout(timer)
    const ticket = ++epoch
    state.loading = true
    try {
      const { data:info } = await chatApi.get(id)
      if (!current() || ticket !== epoch) return
      const page = older ? Math.floor(state.turns.length / 20) + 1 : 1
      const { data } = await chatApi.messages(id, page)
      if (!current() || ticket !== epoch) return
      state.turns = mergeTurns(state.turns, data.items)
      const last = state.turns.at(-1)
      if (!older && last) {
        info.status = last.status
        info.runId = last.status.startsWith('WAITING') || last.status === 'RUNNING' ? last.runId : null
      }
      if (!visible() && state.info && (info.status !== state.info.status || info.runId !== state.info.runId)) state.unread = true
      state.info = info
      state.total = Number(data.total)
      state.error = ''
      changed(info)
    } catch (e) {
      if (current() && ticket === epoch) fail(e)
    } finally {
      if (current() && ticket === epoch) {
        state.loading = false
        schedule()
      }
    }
  }

  async function submit(decision?:'yes'|'no') {
    const info = state.info
    const waiting = state.turns.at(-1)
    const text = decision || state.draft.trim()
    if (!info?.available || info.archived || !text || state.sending || state.stopping || !current()) return
    const resume = !!info.runId
    if (resume && (!waiting?.waitId || waiting.runId !== info.runId)) return
    if (!!decision !== (info.status === 'WAITING_APPROVAL')) return
    const body:ChatRequest = resume
      ? { runId:info.runId!, turn:waiting!.turn, waitId:waiting!.waitId!, answer:text }
      : { message:text, requestId:crypto.getRandomValues(new Uint32Array(4)).join('-') }
    const original = state.draft
    clearTimeout(timer)
    epoch++
    state.loading = false
    state.progress = 0
    state.sending = true
    state.error = ''
    state.pending = decision ? '' : text
    controller = new AbortController()
    let streamedRun:string|undefined
    let failure = ''
    try {
      const stream = await streamChat(id, body, workspace, controller.signal)
      if (!current() || !stream) return
      if (!decision && state.draft === original) state.draft = ''
      let turn = resume ? waiting : undefined
      if (turn) {
        turn.intermediate.push({ type:decision ? 'decision' : 'input', text })
        turn.status = 'RUNNING'
        turn.waitId = null
        state.pending = ''
      }
      state.live = true
      await readGraphStream(stream, event => {
        if (!current()) return
        if (!turn) {
          if (event.type !== 'workflow_started') throw new Error('Missing start')
          state.turns.push({ runId:event.runId, turn:event.turn, status:'RUNNING', sequence:0,
            question:text, intermediate:[], answer:'' })
          turn = state.turns.at(-1)!
          state.pending = ''
        }
        if (!applyGraphEvent(turn, event)) return
        streamedRun = turn.runId
        if (event.type === 'node_finished') state.progress++
        info.status = turn.status
        info.runId = turn.status === 'RUNNING' || turn.waitId ? turn.runId : null
        if (!visible()) state.unread = true
      })
    } catch (error) {
      if (current()) failure = chatError(error)
    } finally {
      if (current()) {
        state.sending = state.live = false
        state.pending = ''
        await refresh()
        // A dropped stream can already have a complete persisted result.
        const recovered = streamedRun && state.turns.some(row => row.runId === streamedRun && row.status !== 'RUNNING')
        if (current() && failure && !state.error && !recovered) state.error = failure
      }
    }
  }
  async function stop() {
    const run = state.info?.runId
    if (!current() || !run || state.stopping) return
    state.stopping = true
    try {
      await chatApi.stop(id, run)
      if (current() && !state.sending) await refresh()
    } catch (e) {
      if (current()) fail(e)
    } finally { state.stopping = false }
  }
  function dispose() {
    disposed = true
    clearTimeout(timer)
    controller?.abort()
  }
  return { state, refresh, submit, stop, dispose }
}
export type GraphSession = ReturnType<typeof useGraphConversation>
