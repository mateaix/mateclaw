import { createApp, nextTick, reactive } from 'vue'
import { createI18n } from 'vue-i18n'
import ElementPlus from 'element-plus'
import { expect, it, vi } from 'vitest'
import en from '@/i18n/locales/en-US'
import Tracing from '../index.vue'

const api = vi.hoisted(() => ({ get: vi.fn(), save: vi.fn(), test: vi.fn() }))
const workspace = reactive({ currentWorkspaceId: '1000000000000000001', currentWorkspace: { name: 'Test' } })
vi.mock('@/stores/useWorkspaceStore', () => ({ useWorkspaceStore: () => workspace }))
vi.mock('@/api', () => ({ tracingApi: api, agentApi: { list: async () => ({ data: [] }) } }))

function response(id: string) {
  return { data: { workspaceId: id, enabled: true, version: 'v' + id, host: 'https://example.com',
    publicKey: 'pk-' + id, hasSecret: true, agentScope: 'ALL', agentIds: [],
    content: { title: false, chat: false, llm: false, reasoning: false, tools: false, mcp: false } } }
}

it('clears drafts on workspace changes and ignores delayed responses from earlier workspaces', async () => {
  const host = document.createElement('div')
  document.body.appendChild(host)
  const first = workspace.currentWorkspaceId
  const second = '1000000000000000002'
  const third = '1000000000000000003'
  let resolveSecond!: (config: ReturnType<typeof response>) => void
  api.get.mockImplementation((id: string) => id === second
    ? new Promise(resolve => { resolveSecond = resolve }) : Promise.resolve(response(id)))
  api.save.mockResolvedValue(response(third))
  const app = createApp(Tracing)
  app.use(ElementPlus)
  app.use(createI18n({ legacy: false, locale: 'en-US', messages: { 'en-US': en } }))
  app.mount(host)
  const password = () => host.querySelector<HTMLInputElement>('input[type=password]')
  try {
    await vi.waitFor(() => expect(password()).toBeTruthy())
    password()!.value = 'draft-secret'
    password()!.dispatchEvent(new Event('input', { bubbles: true }))
    workspace.currentWorkspaceId = second
    await nextTick()
    expect(password()).toBeNull()
    workspace.currentWorkspaceId = third
    await vi.waitFor(() => expect(password()?.value).toBe(''))
    resolveSecond(response(second))
    await nextTick()
    await nextTick()
    host.querySelector('form')!.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }))
    await vi.waitFor(() => expect(api.save).toHaveBeenCalledTimes(1))
    expect(api.get).toHaveBeenCalledWith(first)
    expect(api.save).toHaveBeenCalledWith(expect.objectContaining({
      workspaceId: third, version: 'v' + third, publicKey: 'pk-' + third, secretKey: '',
    }))
  } finally {
    app.unmount()
    host.remove()
  }
})
