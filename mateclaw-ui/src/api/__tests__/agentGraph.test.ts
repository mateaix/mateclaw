import { describe, expect, it, vi } from 'vitest'
import { http } from '@/api'
import { agentGraphId, graphApi, graphError, loadAgentGraphFeatures } from '../agentGraph'

vi.mock('@/api', () => ({ http: { get: vi.fn(), post: vi.fn() } }))

describe('AgentGraph discovery', () => {
  it('hides all entries when the master flag is off or discovery fails', async () => {
    const hidden = { enabled: false, chatEnabled: false, openApiEnabled: false }
    vi.mocked(http.get)
      .mockResolvedValueOnce({ data: { ...hidden, chatEnabled: true, openApiEnabled: true } })
      .mockRejectedValueOnce(new Error('offline'))
    expect(await loadAgentGraphFeatures()).toEqual(hidden)
    expect(await loadAgentGraphFeatures()).toEqual(hidden)
  })

  it('enables only explicitly available features', async () => {
    vi.mocked(http.get).mockResolvedValueOnce({ data: { enabled: true, chatEnabled: true } })
    expect(await loadAgentGraphFeatures()).toEqual({ enabled: true, chatEnabled: true, openApiEnabled: false })
    expect(http.get).toHaveBeenCalledWith('/agent-graph-features')
  })

  it('uses isolated discovery, validation and publishing routes with localized diagnostics', async () => {
    const id = '9007199254740993'
    await graphApi.resources()
    await graphApi.validate(id)
    await graphApi.publish(id)
    expect(http.get).toHaveBeenCalledWith('/agent-graphs/resources')
    expect(http.post).toHaveBeenCalledWith('/agent-graphs/' + id + '/validate')
    expect(http.post).toHaveBeenCalledWith('/agent-graphs/' + id + '/publish')
    const issue = { hint:'graphCompiler.binding', nodeId:'review', field:'agentId' }
    expect(graphError({ response:{ data:{ data:issue } } }, key => key)).toBe('graphCompiler.binding · review · agentId')
  })

  it('round trips Snowflake strings and rejects lossy numeric inputs', () => {
    const id = '9007199254740993'
    expect(agentGraphId(JSON.parse(JSON.stringify(id)))).toBe(id)
    expect(() => agentGraphId(9007199254740992)).toThrow(TypeError)
    expect(() => agentGraphId('9223372036854775808')).toThrow(TypeError)
  })
})
