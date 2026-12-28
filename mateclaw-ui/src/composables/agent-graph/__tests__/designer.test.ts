import { describe, expect, it } from 'vitest'
import { nextTick } from 'vue'
import { useDraft } from '../draft'
import { addNode, branches, connect, draftKey, filterAgents, groups, inspect, kinds, readGraph, removeNode, upstream } from '../model'

const base = () => readGraph({ name:'Draft', version:1, nodes:[], edges:[] })
const roster = [{ id:'9007199254740993', name:'Agent' }]

describe('AgentGraph visual designer', () => {
  it('searches agents without merging duplicate display names or converting large IDs', () => {
    const duplicate = { id:'9007199254740995', name:'Agent', description:'other' }
    const list = [...roster, duplicate]
    expect(filterAgents(list, ' AGENT ')).toEqual(list)
    expect(filterAgents(list, duplicate.id)).toEqual([duplicate])
  })

  it('shows compilation errors only for the snapshot acknowledged by the server', () => {
    const draft = useDraft(null)
    draft.reset(base())
    const snapshot = JSON.stringify(draft.graph.value)
    const issues = [{ field:'nodes', code:'terminal', hint:'graphCompiler.terminal' }]
    draft.graph.value.name = 'editing during save'
    draft.saved(snapshot, issues)
    expect(draft.diagnostics.value).toBeUndefined()
    draft.graph.value.name = 'Draft'
    expect(draft.diagnostics.value).toEqual(issues)
    draft.saved(snapshot, [])
    expect(draft.diagnostics.value).toEqual([])
    draft.reset(base())
    expect(draft.diagnostics.value).toBeUndefined()
  })

  it('recognizes a legacy assignment only along paths downstream of its binding', () => {
    const g = base()
    const start = addNode(g,'START','Start',0,0)
    const ticket = addNode(g,'ASSIGN','Capture',220,0)
    const end = addNode(g,'END','End',440,0)
    g.nodes[1].value = 'ticket'
    g.nodes[2].config.input = '{{vars.ticket}}'
    connect(g, {source:start,target:ticket})
    connect(g, {source:ticket,target:end})
    expect(inspect(g, [], '71')).toEqual([])
    g.nodes[0].config.input = '{{vars.ticket}}'
    expect(inspect(g, [], '71')).toContainEqual(expect.objectContaining({nodeId:start,code:'variable'}))
    g.variables.push({name:'ticket',scope:'vars',type:'String',defaultValue:''})
    expect(inspect(g, [], '71')).toContainEqual(expect.objectContaining({nodeId:ticket,code:'variable'}))
  })

  it('offers all eight groups and 24 distinct kinds', () => {
    expect(Object.keys(groups)).toHaveLength(8)
    expect(new Set(kinds).size).toBe(24)
    expect(kinds.filter(branches)).toEqual(['CLASSIFY','CONDITION','PARALLEL','APPROVAL'])
  })

  it('preserves node identity, positions, dual ports and variable operations across save/reload', () => {
    const g = base()
    const start = addNode(g,'START','Start',0,-20)
    const agent = addNode(g,'AGENT','Agent',140,90)
    const condition = addNode(g,'CONDITION','Route',145,245)
    g.nodes[2].value = 'match'
    const assign = addNode(g,'ASSIGN','Set',280,455)
    const end = addNode(g,'END','End',145,700)
    g.nodes[1].agentId = roster[0].id
    g.nodes[1].config = { agentWorkspaceId:'71', input:'{{sys.query}}', timeoutSeconds:'99', onError:'stop' }
    g.variables.push({ name:'city', scope:'conversation', type:'String', defaultValue:'home' })
    g.nodes[3].assignments = [{ target:'conversation.city', operation:'SET', value:'{{' + agent + '.output}}' }]
    expect(connect(g,{source:start,target:agent})).toBe(true)
    expect(connect(g,{source:start,target:assign})).toBe(false)
    expect(connect(g,{source:agent,target:start})).toBe(false)
    expect(connect(g,{source:end,target:agent})).toBe(false)
    expect(connect(g,{source:agent,target:condition})).toBe(true)
    expect(connect(g,{source:condition,target:assign})).toBe(false)
    expect(connect(g,{source:condition,target:assign,branch:'yes'})).toBe(true)
    expect(connect(g,{source:condition,target:end,branch:'no'})).toBe(true)
    expect(connect(g,{source:assign,target:end})).toBe(true)
    g.nodes[1].label = 'Renamed'
    expect(upstream(g,assign).map(n=>n.id)).toEqual([start,agent,condition])
    expect(inspect(g,roster,'71')).toEqual([])
    const saved = readGraph(JSON.parse(JSON.stringify(g)))
    expect(saved).toEqual(g)
    expect(inspect(saved,roster,'72').some(i => i.field === 'agentId')).toBe(true)
    expect(connect(g,{source:condition,target:end,branch:'yes'},2)).toBe(true)
    expect(inspect(g,roster,'71').some(i=>i.code==='reference')).toBe(true)
    const copy = addNode(g,'AGENT','Copy',588,90,g.nodes[1])
    expect(copy).not.toBe(agent)
    g.nodes[5].config.input = 'new'
    expect(g.nodes[1].config.input).toBe('{{sys.query}}')
    removeNode(g,agent)
    expect(g.edges.some(e=>e.source===agent || e.target===agent)).toBe(false)
  })

  it('does not activate imported bindings and lists each resource to repair', () => {
    const g = base()
    const id = addNode(g,'AGENT','Legacy',0,0)
    Object.assign(g.nodes[0], { agentId:roster[0].id, value:'external prompt', modelId:'old-model',
      skillIds:['one','two'], mcpTools:[{serverId:'server',name:'tool'}],
      config:{agentWorkspaceId:'71',input:'{{env.region}}',workflowId:'old-flow',revision:'4'} })
    const draft = readGraph(g,true)
    expect(draft.nodes[0].config.agentWorkspaceId).toBeUndefined()
    const issues = inspect(draft,roster,'71')
    expect(issues.every(i => i.nodeId === id)).toBe(true)
    expect(issues.map(i=>i.code).sort()).toEqual(['agent','environment','model','skill','skill','standalone','subflow','tool'])
    draft.nodes[0].agentId = 'a300152a-e245-49e6-88c3-e5b446919b21'
    expect(inspect(draft,roster,'71')[0].reference).toBe(draft.nodes[0].agentId)
    expect(readGraph(draft,true)).toEqual(draft)
  })

  it('retains only an environment reference for HTTP credentials', () => {
    const g = base()
    addNode(g,'HTTP','HTTP',0,0)
    g.nodes[0].config.bearer = '{{env.ACCESS}}'
    expect(readGraph(g,true).nodes[0].config.credentialRef).toBe('env.ACCESS')
    g.nodes[0].config.bearer = 'private'
    const repair = readGraph(g,true)
    expect(JSON.stringify(repair)).not.toContain('private')
    expect(inspect(repair,[],'71').some(i => i.code === 'rebindCredential')).toBe(true)
    expect(readGraph(repair,true)).toEqual(repair)
    expect(()=>readGraph(g)).toThrow()
    expect(()=>readGraph({ steps:[] },true)).toThrow()
  })

  it('undoes and redoes edits, restores unsaved work only under the correct identity and clears on save', async () => {
    const key = draftKey('81','9','13')
    const state = useDraft(key)
    state.reset(base())
    addNode(state.graph.value,'START','Start',10,30)
    await nextTick()
    expect(state.dirty.value).toBe(true)
    expect(useDraft(draftKey('81','8','13')).recoverable()).toBeUndefined()
    expect(useDraft(draftKey('80','9','13')).recoverable()).toBeUndefined()
    expect(useDraft(draftKey('81','9','14')).recoverable()).toBeUndefined()
    state.undo()
    await nextTick()
    expect(state.dirty.value).toBe(false)
    state.redo()
    await nextTick()
    expect(useDraft(key).recoverable()).toEqual(state.graph.value)
    state.saved(JSON.stringify(state.graph.value))
    expect(localStorage.getItem(key)).toBeNull()
    state.graph.value.nodes[0].config.input = 'Bearer confidential'
    await nextTick()
    expect(state.cacheFailed.value).toBe(true)
    expect(localStorage.getItem(key)).toBeNull()
  })
})
