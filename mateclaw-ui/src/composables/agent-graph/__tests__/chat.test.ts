import { createApp, h, nextTick, ref } from 'vue'
import { createPinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { useWorkspaceStore } from '@/stores/useWorkspaceStore'
import { chatApi, type GraphTurn } from '@/api/agentGraphChat'
import { useGraphChat, workflowTarget, type GraphChat } from '../useGraphChat'
import { applyGraphEvent, mergeTurns, readGraphStream } from '../useGraphStream'
import { http } from '@/api'

vi.mock('@/api', () => ({ http:{ get:vi.fn(), post:vi.fn(), put:vi.fn(), delete:vi.fn() } }))
const id = '9007199254740993'
const root = '/agent-graph-chats'
const saved = { id, name:'Flow', title:'Test', available:true, revision:2, status:'IDLE' }
const runId = '9007199254740994'
const query = { tab:'workflow', workflowChatId:id }
const text = new TextEncoder()
const get = vi.mocked(http.get)
const post = vi.mocked(http.post)
let unmount:()=>void
async function setup(enabled = true) {
  const router = createRouter({ history:createMemoryHistory(), routes:[{path:'/chat',component:{}}] })
  const app = createApp({ setup() { model = useGraphChat(); return () => h('div') } })
  let model!:GraphChat
  app.use(createPinia())
  const store = useWorkspaceStore()
  store.currentWorkspaceId = '781'
  store.workspaces = [{ id:'781', effectiveRole:'member' } as typeof store.workspaces[number]]
  store.accessLoaded = true
  const feature = ref(enabled)
  app.provide('graphChatEnabled', feature)
  await router.push({ path:'/chat', query })
  app.use(router)
  app.mount(document.createElement('div'))
  unmount = () => app.unmount()
  await new Promise(resolve => setTimeout(resolve, 0))
  return { model, router, store, feature }
}
beforeEach(() => {
  localStorage.setItem('mc-workspace-id','781')
  localStorage.setItem('userId','1')
  get.mockImplementation(async url => ({ data:url === root ? { items:[saved], total:1 }
    : url.endsWith('/messages') ? {items:[],total:0} : {...saved} }) as never)
})
afterEach(() => {
  unmount?.()
  localStorage.clear()
  vi.unstubAllGlobals()
  vi.resetAllMocks()
})

describe('workflow conversation boundary', () => {
  it('prioritizes original deep links, actions and teams over the workflow tab', () => {
    expect(workflowTarget({})).toBe(false)
    expect(workflowTarget(query)).toBe(true)
    for (const key of ['agentId','conversationId','teamRunId','action']) {
      expect(workflowTarget({ ...query, [key]:'target' })).toBe(false)
    }
  })
  it('does not mount or load workflow resources when disabled', async () => {
    const { model } = await setup(false)
    expect(model.active || model.opened).toBe(false)
    expect(get).not.toHaveBeenCalled()
  })
  it('reads UTF-8 split across chunks and discards duplicate and foreign events', async () => {
    const event = { type:'message_delta', turn:1, runId, sequence:1, text:'广州' }
    const stream = new ReadableStream<Uint8Array>({ start(c) {
      for (const value of [event, event, {...event,runId:'2',sequence:2}]) {
        const data = text.encode('id:1\r\nevent:message_delta\r\ndata:' + JSON.stringify(value) + '\r\n\r\n')
        for (const byte of data) c.enqueue(Uint8Array.of(byte))
      }
      c.close()
    } })
    const turn:GraphTurn = { runId, question:'Q', status:'RUNNING', turn:1, intermediate:[], sequence:0 }
    await readGraphStream(stream, e => applyGraphEvent(turn, e))
    expect(turn.answer).toBe('广州')
    expect(() => applyGraphEvent(turn, {...event,sequence:4})).toThrow()
    const complete = { ...turn, status:'SUCCEEDED' as const, sequence:3, answer:'广州。' }
    expect(mergeTurns([turn], [complete,turn])).toEqual([complete])
  })
  it('keeps a running stream, draft, scroll position and unread status across tabs', async () => {
    const { model, router } = await setup()
    const session = model.current!
    let writer!:ReadableStreamDefaultController<Uint8Array>
    const body = new ReadableStream<Uint8Array>({ start(c) { writer = c } })
    const fetcher = vi.fn().mockResolvedValue(new Response(body, { headers:{ 'content-type':'text/event-stream' } }))
    vi.stubGlobal('fetch', fetcher)
    const emit = (sequence:number, type:string, content = '') => writer.enqueue(
      text.encode('data:' + JSON.stringify({runId, turn:1, sequence, type, text:content}) + '\n\n'))
    session.state.draft = 'start'
    const sending = session.submit()
    emit(1,'workflow_started')
    await vi.waitFor(() => expect(session.state.live).toBe(true))
    session.state.draft = 'workflow draft'
    session.state.scroll = 129
    await router.replace({ path:'/chat', query:{agentId:'4',conversationId:'ordinary'} })
    emit(2,'message_delta','first')
    await vi.waitFor(() => expect(model.unread).toBe(true))
    expect(post).not.toHaveBeenCalled()
    expect(fetcher.mock.calls[0][1].signal.aborted).toBe(false)
    emit(3,'workflow_finished','first reply')
    writer.close()
    await sending
    await router.replace({ path:'/chat', query })
    expect(model.current?.state.turns).toHaveLength(1)
    expect(model.current?.state.turns[0].answer).toBe('first reply')
    expect(model.current?.state.draft).toBe('workflow draft')
    expect(model.current?.state.scroll).toBe(129)
    expect(model.unread).toBe(false)
    expect(model.agentQuery.conversationId).toBe('ordinary')
  })
  it.each(['WAITING_INPUT','WAITING_APPROVAL'])('resumes the exact checkpoint for %s without replaying a turn', async status => {
    const { model, store } = await setup()
    store.workspaces[0].effectiveRole = 'admin'
    const session = model.current!
    const waiting = { runId, turn:2, question:'Q', sequence:3, waitId:'555', intermediate:[], status }
    const record = (row:object) => {
      get.mockImplementation(async url => ({data:url.endsWith('/messages')
        ? {items:[row],total:1} : {...saved,runId,status}}) as never)
    }
    record(waiting)
    await session.refresh()
    const target = {runId,turn:2,waitId:'555'}
    const answer = status === 'WAITING_INPUT' ? 'reply' : 'no'
    const final = { ...waiting, sequence:5, waitId:null, status:'SUCCEEDED', answer:'finished' }
    record(final)
    const frames = [{runId,turn:2,sequence:4,type:'node_started'}, {...final,type:'workflow_finished',text:'finished'}]
    const fetcher = vi.fn().mockResolvedValue(new Response(
      frames.map(event => 'data:' + JSON.stringify(event) + '\n\n').join(''),
      {headers:{'Content-Type':'text/event-stream'}}))
    vi.stubGlobal('fetch', fetcher)
    session.state.draft = 'reply'
    await session.submit(status === 'WAITING_INPUT' ? undefined : 'no')
    expect(fetcher.mock.calls[0][0]).toBe('/api/v1' + root + '/' + id + '/resume')
    expect(JSON.parse(fetcher.mock.calls[0][1].body)).toEqual({...target,answer})
    expect(session.state.turns).toEqual([final])
    expect(session.state.error).toBe('')
    expect(session.state.info?.runId).toBeNull()
  })

  it('recovers a missing event from persisted history without a duplicate reply or an offline warning', async () => {
    const {model} = await setup()
    const session = model.current!
    const first = {runId,turn:1,type:'workflow_started',sequence:1}
    const end = {...first,type:'workflow_finished',sequence:3,text:'result'}
    const savedTurn = {runId,turn:1,sequence:3,question:'Q',answer:'result',status:'SUCCEEDED',intermediate:[]}
    get.mockImplementation(async url => ({data:url.endsWith('/messages')
      ? {items:[savedTurn],total:1} : {...saved}}) as never)
    vi.stubGlobal('fetch',vi.fn().mockResolvedValue(new Response(
      [first,end].map(e => 'data:' + JSON.stringify(e) + '\n\n').join(''),
      {headers:{'Content-Type':'text/event-stream'}})))
    session.state.draft = 'Q'
    await session.submit()
    expect(session.state.turns).toEqual([savedTurn])
    expect(session.state.error).toBe('')
  })

  it('removes inaccessible history and blocks further sending after a denied refresh', async () => {
    const {model} = await setup()
    const session = model.current!
    session.state.draft = 'private'
    get.mockRejectedValueOnce({response:{status:403}})
    await session.refresh()
    expect(session.state.error).toBe('denied')
    expect(session.state.info).toBeUndefined()
    expect(session.state.turns).toEqual([])
    expect(session.state.draft).toBe('')
  })

  it('keeps workflow management and stop requests on their own routes', async () => {
    const { model } = await setup()
    const session = model.current!
    session.state.info!.runId = runId
    await session.stop()
    expect(post).toHaveBeenCalledWith(root + '/' + id + '/stop', { runId })
    await chatApi.edit(id, {pinned:true})
    await chatApi.edit(id, {archived:true})
    await chatApi.remove(id)
    expect(http.put).toHaveBeenCalledWith(root + '/' + id, {pinned:true})
    expect(http.put).toHaveBeenCalledWith(root + '/' + id, {archived:true})
    expect(http.delete).toHaveBeenCalledWith(root + '/' + id)
    expect(() => chatApi.stop(id, 'invalid')).toThrow()
  })
  it.each(['workspace','user','disabled'])('drops cached state and late responses on %s change', async kind => {
    const { model, store, feature } = await setup()
    const session = model.current!
    session.state.draft = 'private'
    let release!:()=>void
    get.mockImplementationOnce(() => new Promise(resolve => { release = () => resolve({data:saved} as never) }))
    const pending = session.refresh()
    if (kind === 'workspace') store.currentWorkspaceId = '782'
    if (kind === 'disabled') feature.value = false
    if (kind === 'user') {
      localStorage.setItem('userId','2')
      window.dispatchEvent(new Event('storage'))
    }
    release()
    await pending
    await nextTick()
    expect(model.current).toBeUndefined()
    expect(model.filtered).toEqual([])
    expect(model.opened).toBe(false)
  })
})
