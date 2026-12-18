import { expect, it, vi } from 'vitest'
import type { ProviderInfo } from '@/types'
import { useProviderDiscovery } from '../composables/useProviderDiscovery'
import { useProviderList } from '../composables/useProviderList'

const api = vi.hoisted(() => ({
  discoverModels: vi.fn(),
  applyDiscoveredModels: vi.fn(),
  listProviders: vi.fn(),
  getActive: vi.fn(),
}))
vi.mock('@/api', () => ({ modelApi: api }))
vi.mock('vue-i18n', () => ({ useI18n: () => ({ t: (key: string) => key }) }))
vi.mock('@/composables/useMcToast', () => ({ mcToast: { error: vi.fn() } }))

const a = { id: 'first' } as ProviderInfo
const b = { id: 'second' } as ProviderInfo
const result = (id: string) => ({ data: { newCount: 1, newModels: [{ id }] } })

it('ignores stale discovery even when the same provider is reopened', async () => {
  const state = useProviderDiscovery(useProviderList())
  state.openManageModelsModal(a)
  let finish!: (value: ReturnType<typeof result>) => void
  const slow = new Promise<ReturnType<typeof result>>(resolve => { finish = resolve })
  api.discoverModels.mockReturnValueOnce(slow).mockResolvedValueOnce(result('new'))
  const stale = state.handleDiscoverModels()
  state.closeManageModelsModal()
  state.openManageModelsModal(a)
  await state.handleDiscoverModels()
  finish(result('old'))
  await stale
  expect(state.selectedNewModelIds.value).toEqual(['new'])
  expect(state.discovering.value).toBe(false)
})

it('keeps a pending discovery from offering models to another provider', async () => {
  const state = useProviderDiscovery(useProviderList())
  state.openManageModelsModal(a)
  api.discoverModels.mockResolvedValueOnce(result('first-only'))
  const pending = state.handleDiscoverModels()
  state.openManageModelsModal(b)
  await pending
  expect(state.discoverResult.value).toBeNull()
  expect(state.selectedNewModelIds.value).toEqual([])
  expect(await state.handleApplyModels()).toBe(0)
})

it('refreshes the catalog after an import without taking over the new provider dialog', async () => {
  const list = useProviderList()
  const state = useProviderDiscovery(list)
  state.openManageModelsModal(a)
  state.selectedNewModelIds.value = ['first-only']
  api.applyDiscoveredModels.mockResolvedValueOnce({ data: { added: 1 } })
  api.listProviders.mockResolvedValueOnce({ data: [a, b] })
  api.getActive.mockResolvedValueOnce({ data: null })
  const pending = state.handleApplyModels()
  state.openManageModelsModal(b)
  state.selectedNewModelIds.value = ['second-only']
  await pending
  expect(api.applyDiscoveredModels).toHaveBeenCalledWith('first', ['first-only'])
  expect(list.currentProvider.value?.id).toBe('second')
  expect(state.selectedNewModelIds.value).toEqual(['second-only'])
  expect(state.applyingModels.value).toBe(false)
})
