import { createApp, h, nextTick } from 'vue'
import { createI18n } from 'vue-i18n'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { http } from '@/api'
import { mcConfirm } from '@/components/common/useConfirm'
import PreviewPanel from '@/components/agent-graph/PreviewPanel.vue'
import zh from '@/i18n/locales/zh-CN'
import type { GraphRun, RunDetail, TraceStep } from '@/types/agentGraph'
import { addNode, readGraph } from '../model'
import { canvasStates, usePreview } from '../preview'

vi.mock('@/api', () => ({ http: { get: vi.fn(), post: vi.fn() } }))
vi.mock('@/components/common/useConfirm', () => ({ mcConfirm: vi.fn() }))

const key = 'preview:11:22:33'
const id = '9007199254740993'
const base = '/agent-graphs/33/runs/' + id
const get = vi.mocked(http.get)
const post = vi.mocked(http.post)

function frame(path:string, status:TraceStep['status']):TraceStep {
  return { path, status, branch:'', input:'', output:'', elapsedMs:5, changes:[], tools:[] }
}
function response(status:GraphRun['status'], waitId?:string):{ data:RunDetail } {
  return { data:{
    run:{ id, status, source:'PREVIEW', startedAt:'2026-12-28T00:00:00', elapsedMs:12 },
    snapshot:{ nodes:[], input:'' }, steps:[], output:'', controllable: !!waitId || status === 'RUNNING', waitId,
  } }
}
function mount() {
  const host = document.createElement('div')
  const graph = readGraph({ version:1, name:'Flow', nodes:[], edges:[] })
  addNode(graph, 'AGENT', 'review', 0, 0)
  graph.variables.push({ scope:'vars', name:'x', type:'String', defaultValue:'first' })
  const locate = vi.fn()
  let preview!:ReturnType<typeof usePreview>
  const app = createApp({
    setup() {
      preview = usePreview('33', key, () => true, k => k)
      return () => h(PreviewPanel, { preview, graph, dirty:true, onLocate:locate })
    },
  })
  app.use(createI18n({ legacy:false, locale:'zh-CN', messages:{ 'zh-CN':zh } }))
  app.mount(host)
  return { app, preview, host, graph, locate }
}

afterEach(() => {
  sessionStorage.removeItem(key)
  vi.useRealTimers()
  vi.resetAllMocks()
})

describe('draft preview', () => {
  it('requires confirmation and keeps temporary values outside the draft', async () => {
    const { app, graph, host } = mount()
    try {
      const checkbox = host.querySelector('input')!
      checkbox.checked = true
      checkbox.dispatchEvent(new Event('change'))
      await nextTick()
      const field = host.querySelector('details textarea') as HTMLTextAreaElement
      field.value = 'second'
      field.dispatchEvent(new Event('input'))
      vi.mocked(mcConfirm).mockResolvedValueOnce(false).mockResolvedValueOnce(true)
      const start = host.querySelector('button.start') as HTMLButtonElement
      start.click()
      await nextTick()
      expect(post).not.toHaveBeenCalled()
      post.mockResolvedValueOnce(response('SUCCEEDED'))
      start.click()
      await nextTick()
      expect(post).toHaveBeenCalledWith('/agent-graphs/33/preview', expect.objectContaining({
        confirmed:true, variables:{ 'vars.x':'second' }, definition:expect.objectContaining({ name:'Flow' }),
      }))
      expect(graph.variables[0].defaultValue).toBe('first')
    } finally { app.unmount() }
  })

  it('detaches without stopping and reconnects after a transient failure using only the run id', async () => {
    vi.useFakeTimers()
    const first = mount()
    post.mockResolvedValueOnce(response('RUNNING'))
    await first.preview.start({ input:'test', confirmed:true, variables:{} })
    first.app.unmount()
    expect(sessionStorage.getItem(key)).toBe(id)
    await vi.advanceTimersByTimeAsync(3000)
    expect(get).not.toHaveBeenCalled()
    expect(post).toHaveBeenCalledTimes(1)
    const { app, preview } = mount()
    try {
      get.mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce(response('WAITING_APPROVAL','ticket'))
      await preview.reconnect()
      expect(preview.warning.value).toBe('graphRun.reconnecting')
      await vi.advanceTimersByTimeAsync(3000)
      expect(get).toHaveBeenCalledWith(base)
      post.mockResolvedValueOnce(response('SUCCEEDED'))
      await preview.resume('yes')
      expect(post).toHaveBeenLastCalledWith(base + '/resume', { waitId:'ticket', answer:'yes' })
      expect(sessionStorage.getItem(key)).toBeNull()
      expect(preview.active.value).toBe(false)
    } finally { app.unmount() }
  })

  it('rejects late poll updates after cancellation and clears waiting highlights', async () => {
    vi.useFakeTimers()
    const { app, preview } = mount()
    try {
      get.mockResolvedValueOnce(response('WAITING_INPUT','key'))
      await preview.reconnect(id)
      let release!:() => void
      get.mockReturnValueOnce(new Promise(resolve => { release = () => resolve(response('RUNNING')) }))
      await vi.advanceTimersByTimeAsync(2500)
      post.mockResolvedValueOnce(response('CANCELLED'))
      await preview.stop()
      release()
      await nextTick()
      expect(post).toHaveBeenCalledWith(base + '/stop')
      expect(preview.detail.value?.run.status).toBe('CANCELLED')
      const steps = [frame('a','SUCCEEDED'), frame('b','WAITING')]
      expect(canvasStates(steps).get('b')).toBe('waiting')
      expect([...canvasStates(steps,'CANCELLED')]).toEqual([['a','succeeded']])
    } finally { app.unmount() }
  })

  it('locates the frozen failed node across iterations and renders its redacted trace', async () => {
    const { app, preview, host, locate } = mount()
    try {
      const result = response('FAILED')
      result.data.snapshot.nodes.push({ path:'loop/review', label:'Frozen', type:'AGENT', routes:{ yes:'end' } })
      result.data.steps.push(frame('loop','FAILED'), {
        ...frame('loop[2]/review','FAILED'), branch:'error', tools:['readFile'],
        changes:[{ key:'vars.x', type:'String', operation:'SET', before:'a', after:'***' }],
      })
      get.mockResolvedValueOnce(result)
      await preview.reconnect(id)
      host.querySelectorAll<HTMLButtonElement>('.path button')[1].click()
      await nextTick()
      expect(locate).toHaveBeenCalledWith('loop')
      expect(host.querySelector('.snapshot')!.textContent).toContain('Frozen')
      expect(host.textContent).toContain('yes → end')
      expect(host.textContent).toContain('readFile')
      expect(host.textContent).toContain('a → ***')
    } finally { app.unmount() }
  })
})
