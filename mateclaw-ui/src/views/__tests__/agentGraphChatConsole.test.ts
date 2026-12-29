import { createApp, nextTick, ref } from 'vue'
import { createI18n } from 'vue-i18n'
import { createMemoryHistory, createRouter } from 'vue-router'
import { createPinia } from 'pinia'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { http, conversationApi } from '@/api'
import { useWorkspaceStore } from '@/stores/useWorkspaceStore'
import zh from '@/i18n/locales/zh-CN'
import ChatConsole from '../ChatConsole.vue'

vi.mock('/logo/mateclaw_logo_s.png', () => ({ default:'/logo/mateclaw_logo_s.png' }))
vi.mock('@/utils/lazyModelViewer', () => ({ loadModelViewer:vi.fn() }))
vi.mock('@/components/common/useConfirm', () => ({ mcConfirm:async () => true }))

const original = http.defaults.adapter
const flowId = '9007199254740993'
const base = '/agent-graph-chats'
const agent = { id:'901', name:'Alice', enabled:true }
const model = { id:'890', provider:'local', name:'Model A', modelName:'model-qa', enabled:true }
const graph = { id:flowId, name:'采购审批', graphId:'888', title:'审批记录', available:true, revision:2, status:'IDLE' }
let dispose:()=>void
async function mount(query:Record<string,string> = {}, enabled = true) {
  localStorage.setItem('userId','812')
  localStorage.setItem('mc-workspace-id','781')
  const endpoints:string[] = []
  const conversation = { conversationId:'agent-01', agentId:'901', title:'普通对话', streamStatus:'idle' }
  http.defaults.adapter = async config => {
    const path = config.url!
    endpoints.push(config.method + ' ' + path)
    let data:unknown = []
    if (path === '/agents') data = [agent, {...agent,id:'902',name:'Bob'}]
    if (path === '/conversations') data = [conversation]
    if (path === '/models/options') data = [{id:'local',name:'Local'}]
    if (path === '/models/default') data = model
    if (path === '/models/active') data = {activeLlm:{providerId:'local',model:'model-qa'}}
    if (path === '/models/enabled') data = [model, {...model,id:'891',modelName:'other',name:'Model B'}]
    if (path.endsWith('/model')) Object.assign(conversation, JSON.parse(config.data))
    if (path.endsWith('/status')) data = {streamStatus:'idle'}
    if (path === '/team-runs/916') data = null
    if (path.endsWith('team-worker-context')) data = query.teamRunId
      ? {verified:true,conversationId:'agent-01',conversationKind:'team_worker',teamRunId:query.teamRunId,runId:'916',taskId:'917'}
      : null
    if (path.endsWith('/messages')) data = [{id:'11',role:'user',content:'Q'},{id:'12',role:'assistant',content:'A'}]
    if (path.endsWith('/messages') && config.params?.beforeId === 11 && config.params.limit === 10) {
      data = [{id:'9',role:'user',content:'earlier'}, {id:'10',role:'assistant',content:'tool result'}]
    }
    if (path.startsWith('/conversations/conv_') && path.endsWith('/messages')) {
      data = [{id:'31',role:'user',content:'ordinary'},{id:'32',role:'assistant',content:'first second'}]
    }
    if (path === '/chat/upload') data = {fileName:'qa.png',contentType:'image/png',storedName:'qa.png',url:'/mock/qa.png'}
    if (path === base) data = {items:[graph],total:1}
    if (path === base + '/' + flowId) data = {...graph}
    if (path === base + '/' + flowId + '/messages') data = {items:[],total:0}
    return {status:200,statusText:'OK',config,headers:{},data:{code:200,data}}
  }
  const streams = new Map<string,ReadableStreamDefaultController<Uint8Array>>()
  const fetcher = vi.fn(async (url:string, opts:RequestInit) => {
    if (url.endsWith('/stop')) return new Response('{}')
    const stream = new ReadableStream<Uint8Array>({ start(c) {
      streams.set(url, c)
      opts.signal?.addEventListener('abort', () => { try { c.close() } catch { /* Already completed. */ } })
    } })
    return new Response(stream,{ headers:{'Content-Type':'text/event-stream'} })
  })
  vi.stubGlobal('fetch', fetcher)
  const host = document.createElement('div')
  document.body.append(host)
  const app = createApp(ChatConsole)
  app.config.warnHandler = message => {
    if (!message.includes('Failed to resolve component')) console.warn(message)
  }
  const router = createRouter({history:createMemoryHistory(),routes:[{path:'/chat',component:ChatConsole}]})
  await router.push({path:'/chat',query})
  app.use(createPinia()).use(router).use(createI18n({ legacy:false, locale:'zh-CN', messages:{'zh-CN':zh} }))
  app.provide('graphChatEnabled',ref(enabled))
  const store = useWorkspaceStore()
  store.currentWorkspaceId = '781'
  store.workspaces = [{ id:'781', effectiveRole:'member' } as typeof store.workspaces[number]]
  store.accessLoaded = true
  const vm = app.mount(host)
  const state = (vm.$ as any).setupState
  dispose = () => { app.unmount(); host.remove() }
  await vi.waitFor(() => expect(state.agents.length).toBe(2))
  await vi.waitFor(() => expect(state.selectedAgentId && state.activeModels?.activeLlm?.model).toBe('model-qa'))
  const plain = '/api/v1/chat/stream'
  const workflow = '/api/v1' + base + '/' + flowId + '/stream'
  function send(type:string, data:object, url = plain) {
    streams.get(url)!.enqueue(new TextEncoder().encode('event:' + type + '\ndata:' + JSON.stringify(data) + '\n\n'))
  }
  function finish() {
    send('done', {finishReason:'stop'})
    streams.get(plain)!.close()
  }
  return { state, router, host, endpoints, fetcher, streams, plain, workflow, send, finish }
}

afterEach(() => {
  dispose?.()
  http.defaults.adapter = original
  localStorage.clear()
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

describe('agent and workflow chat integration', () => {
  it('CHAT-01/02/03/05/13/14/15 keeps two streams, drafts and unread state independent', async () => {
    const {state,router,host,streams,plain,workflow,fetcher,send,finish} = await mount()
    expect(state.graphChat.active).toBe(false)
    expect(host.querySelectorAll('.chat-tabs button')).toHaveLength(2)
    state.onAgentPicked('902')
    expect(state.currentConversationId).toMatch(/^conv_/)
    const pending = state.handleSendMessage('ordinary')
    await vi.waitFor(() => expect(streams.has(plain)).toBe(true))
    const body = JSON.parse(String(fetcher.mock.calls[0][1].body))
    expect(body).toMatchObject({ agentId:'902', conversationId:state.currentConversationId, message:'ordinary' })
    expect(body).not.toHaveProperty('graphId')
    send('message_start',{role:'assistant'})
    send('content_delta',{delta:'first'})
    state.inputText = 'agent draft'
    await router.replace({path:'/chat',query:{tab:'workflow',workflowChatId:flowId}})
    await vi.waitFor(() => expect(state.graphChat.current?.state.info?.name).toBe(graph.name))
    const session = state.graphChat.current
    session.state.draft = 'workflow'
    const other = session.submit()
    await vi.waitFor(() => expect(streams.has(workflow)).toBe(true))
    const event = (sequence:number,type:string,text='') => send(type,{runId:'919',turn:1,sequence,type,text},workflow)
    event(1,'workflow_started')
    await vi.waitFor(() => expect(session.state.live).toBe(true))
    session.state.draft = 'workflow draft'
    send('content_delta',{delta:' second'})
    await vi.waitFor(() => expect(state.messages.some((m:any) => m.content === 'first second')).toBe(true))
    finish()
    await pending
    await vi.waitFor(() => expect(state.graphChat.agentUnread).toBe(true))
    state.syncRouteState(true)
    await vi.waitFor(() => expect(state.graphChat.active).toBe(false))
    expect(router.currentRoute.value.query.conversationId).toBe(body.conversationId)
    event(2,'message_delta','workflow')
    event(3,'workflow_finished','workflow only')
    streams.get(workflow)!.close()
    await other
    expect(state.inputText).toBe('agent draft')
    expect(state.messages.filter((m:any) => m.content === 'first second')).toHaveLength(1)
    expect(session.state.draft).toBe('workflow draft')
    expect(session.state.turns[0].answer).toBe('workflow only')
    expect(state.graphChat.unread).toBe(true)
    expect(fetcher.mock.calls.every(([,opts]) => !opts.signal?.aborted)).toBe(true)
  })

  it.each([false,true])('CHAT-04/09/12/16 keeps agent deep links and model pins (graph chat %s)', async (enabled) => {
    const {state,host,endpoints} = await mount({conversationId:'agent-01',agentId:'901',tab:'workflow'},enabled)
    await vi.waitFor(() => expect(state.messages.length).toBe(2))
    expect(state.messages.map((m:any) => m.content)).toEqual(['Q','A'])
    state.selectModel('local::other')
    await vi.waitFor(() => expect(endpoints).toContain('put /conversations/agent-01/model'))
    state.newConversation()
    await state.selectConversation(state.conversations[0])
    expect(state.activeModels.activeLlm.model).toBe('other')
    expect(!!host.querySelector('.chat-tabs')).toBe(enabled)
    expect(endpoints.some(s => s.includes('agent-graph'))).toBe(false)
    const page = await conversationApi.listMessages('agent-01',{beforeId:11,limit:10})
    expect(page.data.map((m:any) => m.content)).toEqual(['earlier','tool result'])
    expect(state.messages.map((m:any) => m.content)).toEqual(['Q','A'])
  })

  it.each([false,true])('CHAT-06/07 uploads and previews files, submits them to the agent, and stops only the agent (graph chat %s)', async (enabled) => {
    const {state,endpoints,fetcher,streams,plain,send} = await mount({},enabled)
    await state.handleFileSelect([new File(['qa'],'qa.png',{type:'image/png'})])
    expect(endpoints).toContain('post /chat/upload')
    expect(state.pendingAttachments[0].previewUrl).toMatch(/^blob:/)
    const pending = state.handleSendMessage('attachment')
    await vi.waitFor(() => expect(streams.has(plain)).toBe(true))
    const body = JSON.parse(String(fetcher.mock.calls[0][1].body))
    expect(JSON.stringify(body)).toContain('qa.png')
    state.handleStopStream()
    await vi.waitFor(() => expect(fetcher.mock.calls.map(c => c[0])).toContain('/api/v1/chat/' + body.conversationId + '/stop'))
    send('done',{status:'stopped'})
    streams.get(plain)!.close()
    await pending
    expect(endpoints.some(path => path.startsWith('post /agent-graph'))).toBe(false)
  })

  it.each([false,true])('CHAT-10 keeps sidebar pin and delete scoped to the original conversation (graph chat %s)', async (enabled) => {
    const {state,host,endpoints} = await mount({conversationId:'agent-01',agentId:'901'},enabled)
    await vi.waitFor(() => expect(state.conversations.length).toBe(1))
    const sidebar = (host.querySelector('.conversation-panel') as any).__vueParentComponent.setupState
    await sidebar.togglePin(state.conversations[0])
    await sidebar.confirmDelete(state.conversations[0])
    expect(endpoints).toContain('put /conversations/agent-01/pin')
    expect(endpoints).toContain('delete /conversations/agent-01')
    expect(endpoints.some(s => s.includes('agent-graph'))).toBe(false)
  })

  it.each([false,true])('CHAT-11 restores the verified read-only team conversation on return (graph chat %s)', async (enabled) => {
    const {state,router,fetcher} = await mount({conversationId:'agent-01',agentId:'901',teamRunId:'916'},enabled)
    await vi.waitFor(() => expect(state.workerGuard.state.value).toBe('verified'))
    await router.replace({path:'/chat',query:{tab:'workflow'}})
    expect(state.workerConversationReadOnly).toBe(true)
    state.syncRouteState(true)
    await vi.waitFor(() => expect(router.currentRoute.value.query.teamRunId).toBe('916'))
    expect(state.workerConversationReadOnly).toBe(true)
    await state.handleSendMessage('blocked')
    expect(fetcher.mock.calls.filter(([url]) => url.startsWith('/api/v1/chat/'))).toHaveLength(0)
  })

  it('CHAT-16 recovers the ordinary route for a disabled workflow bookmark', async () => {
    const {state,router,endpoints} = await mount({tab:'workflow',workflowChatId:flowId},false)
    state.onAgentPicked('902')
    await vi.waitFor(() => expect(router.currentRoute.value.query.agentId).toBe('902'))
    expect(router.currentRoute.value.query.tab).toBeUndefined()
    expect(endpoints.some(s => s.includes('agent-graph'))).toBe(false)
  })

  it.each([false,true])('CHAT-08 preserves tool and approval metadata and forwards the original pending id (graph chat %s)', async (enabled) => {
    const {state,streams,fetcher,plain,send,finish} = await mount({},enabled)
    const first = state.handleSendMessage('tool')
    await vi.waitFor(() => expect(streams.has(plain)).toBe(true))
    send('tool_call_started',{toolCallId:'t1',toolName:'lookup',arguments:'{}'})
    send('tool_approval_requested',{pendingId:'approve-id',toolName:'lookup',reason:'manual',arguments:'{}'})
    send('done',{status:'awaiting_approval'})
    streams.get(plain)!.close()
    await first
    expect(state.messages.at(-1).metadata.pendingApproval.pendingId).toBe('approve-id')
    expect(state.messages.at(-1).metadata.toolCalls[0].name).toBe('lookup')
    const decision = state.handleApprove('approve-id')
    await vi.waitFor(() => expect(fetcher.mock.calls.length).toBe(2))
    expect(JSON.parse(String(fetcher.mock.calls[1][1].body)).pendingApprovalId).toBe('approve-id')
    finish()
    await decision
    await nextTick()
  })
})
