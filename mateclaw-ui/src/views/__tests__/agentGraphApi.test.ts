import { createApp, nextTick } from 'vue'
import { createI18n } from 'vue-i18n'
import { afterEach, expect, it, vi } from 'vitest'
import ElementPlus from 'element-plus'
import Api from '../AgentGraph/Api.vue'
import { http } from '@/api'
import { graphKeys } from '@/api/graphKeys'
import zh from '@/i18n/locales/zh-CN'

const graph = '9007199254740993'
const key = '9007199254740994'
const path = '/agent-graphs/' + graph + '/api'
vi.mock('@/api', () => ({ http:{ get:vi.fn(), put:vi.fn(), post:vi.fn() } }))
vi.mock('@/stores/useWorkspaceStore', () => ({ useWorkspaceStore:() => ({currentWorkspaceId:'781'}) }))
vi.mock('vue-router', () => ({
  useRouter:() => ({push:vi.fn()}),
  useRoute:() => ({params:{id:'9007199254740993'},meta:{graphSection:'api'}}),
}))
vi.mock('@/components/common/useConfirm', () => ({mcConfirm:async () => true}))

afterEach(() => vi.resetAllMocks())

it('uses admin routes and unrounded string identifiers', async () => {
  await graphKeys.toggle(graph,true)
  await graphKeys.change(graph,key,'disable')
  await graphKeys.change(graph,key,'enable')
  await graphKeys.change(graph,key,'revoke')
  expect(http.put).toHaveBeenCalledWith(path,{enabled:true})
  for (const action of ['disable','enable','revoke']) {
    expect(http.post).toHaveBeenCalledWith(path + '/keys/' + key + '/' + action)
  }
  expect(() => graphKeys.change(graph,'bad','revoke')).toThrow()
})

it('shows the issued secret once, clears it when closed and keeps it out of settings', async () => {
  vi.mocked(http.get).mockImplementation(async url => ({data:url.endsWith('/api')
    ? {enabled:true,keys:[],calls:[]} : {graph:{name:'Test'}}}) as never)
  vi.mocked(http.post).mockResolvedValue({data:{id:key,token:'one-time-token'}})
  const host = document.createElement('div')
  document.body.append(host)
  const app = createApp(Api)
  app.use(ElementPlus)
  app.use(createI18n({legacy:false,locale:'zh',messages:{zh}}))
  const vm = app.mount(host)
  const state = (vm.$ as any).setupState
  try {
    await vi.waitFor(() => expect(state.settings?.enabled).toBe(true))
    state.open()
    state.form.name = 'mobile'
    state.issue()
    await vi.waitFor(() => expect(host.textContent).toContain('one-time-token'))
    expect(http.post).toHaveBeenCalledWith(path + '/keys', {name:'mobile',days:30,rpm:60,scopes:['run','query']})
    expect(JSON.stringify(state.settings)).not.toContain('one-time-token')
    state.dialog = false
    await nextTick()
    await vi.waitFor(() => expect(state.token).toBe(''))
    state.open()
    await nextTick()
    expect(host.textContent).not.toContain('one-time-token')
  } finally {
    app.unmount()
    host.remove()
  }
})
