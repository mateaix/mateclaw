import { createApp, h, nextTick, reactive } from 'vue'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
vi.mock('vue-i18n', () => ({ useI18n: () => ({ t: (key: string) => key }) }))
vi.mock('@/api', () => ({ skillApi: { setLocked: vi.fn(), suggestions: vi.fn(), applySuggestion: vi.fn(), dismissSuggestion: vi.fn(), get: vi.fn() } }))
vi.mock('@/components/common/useConfirm', () => ({ mcConfirm: vi.fn().mockResolvedValue(true) }))
import { skillApi } from '@/api'
import { mcConfirm } from '@/components/common/useConfirm'
import SkillEvolutionPanel from '../SkillEvolutionPanel.vue'
import type { Skill } from '@/types'
const apps: ReturnType<typeof createApp>[] = []
const proposal = { id: '9007199254740995', action: 'patch', reason: 'Improve steps', oldText: 'before', newText: '<script>after</script>', baseHash: 'a', status: 'pending', createTime: '2026-11-30', applicable: true }
const skill = (id = '9007199254740993', locked = true): Skill => ({ id, name: 'example', skillType: 'custom', enabled: true, locked, origin: 'agent', createTime: '2026-11-30' })
beforeEach(() => { vi.resetAllMocks(); vi.mocked(mcConfirm).mockResolvedValue(true); vi.mocked(skillApi.suggestions).mockResolvedValue({ data: [proposal] } as never) })
afterEach(() => { apps.splice(0).forEach(a => a.unmount()); document.body.innerHTML = '' })
function mount(initial = skill()) {
  const state = reactive({ skill: initial }), updated = vi.fn()
  const host = document.createElement('div'); document.body.append(host)
  const app = createApp({ render: () => h(SkillEvolutionPanel, { skill: state.skill, onUpdated: updated }) }); apps.push(app); app.mount(host)
  return { state, host, updated }
}
async function flush() { await Promise.resolve(); await nextTick(); await Promise.resolve(); await nextTick() }
it.each([
  [{ builtin: true, origin: 'agent' }, 'builtin'],
  [{ origin: 'routine' }, 'autonomous'],
  [{ origin: 'user' }, 'human'],
  [{ origin: null, sourceConversationId: 'old-conversation' }, 'human'],
  [{ origin: 'unknown' }, 'human'],
] as const)('classifies ownership conservatively: %o', async (fields, source) => {
  const { host } = mount({ ...skill(), ...fields }); await flush()
  expect(host.textContent).toContain(`skills.evolution.origins.${source}`)
})
it('shows escaped proposals and requires unlocking before an explicit apply', async () => {
  const { host } = mount(); await flush()
  expect(host.textContent).toContain('Improve steps')
  expect(host.textContent).toContain('<script>after</script>')
  expect(host.querySelector('script')).toBeNull()
  expect((host.querySelector('[data-test="apply"]') as HTMLButtonElement).disabled).toBe(true)
})
it('updates lock state only after a successful response and suppresses duplicate clicks', async () => {
  let resolve!: (result: any) => void
  vi.mocked(skillApi.setLocked).mockReturnValue(new Promise(r => { resolve = r }) as never)
  const { host, updated } = mount(); await flush()
  const button = host.querySelector('[data-test="lock"]') as HTMLButtonElement
  button.click(); await nextTick(); button.click()
  expect(skillApi.setLocked).toHaveBeenCalledTimes(1)
  expect(skillApi.setLocked).toHaveBeenCalledWith('9007199254740993', false)
  resolve({ data: skill('9007199254740993', false) }); await flush()
  expect(updated).toHaveBeenCalledWith(expect.objectContaining({ locked: false }))
  expect((host.querySelector('[data-test="apply"]') as HTMLButtonElement).disabled).toBe(false)
})
it('keeps the lock and proposal state when a request fails', async () => {
  vi.mocked(skillApi.setLocked).mockRejectedValue(new Error('Permission denied'))
  const { host, updated } = mount(); await flush()
  ;(host.querySelector('[data-test="lock"]') as HTMLButtonElement).click(); await flush()
  expect(host.textContent).toContain('Permission denied')
  expect(updated).not.toHaveBeenCalled()
  expect((host.querySelector('[data-test="apply"]') as HTMLButtonElement).disabled).toBe(true)
})
it('never displays a late response from a previously selected skill', async () => {
  let resolve!: (result: any) => void
  vi.mocked(skillApi.suggestions).mockReturnValueOnce(new Promise(r => { resolve = r }) as never)
  const { state, host } = mount()
  state.skill = skill('9007199254740997'); await flush()
  resolve({ data: [{ ...proposal, reason: 'WRONG SKILL' }] }); await flush()
  expect(host.textContent).not.toContain('WRONG SKILL')
})
it('dismisses only the selected stable proposal and retains server errors for review', async () => {
  vi.mocked(skillApi.dismissSuggestion).mockRejectedValue(new Error('Suggestion changed'))
  const { host } = mount(); await flush()
  ;(host.querySelector('[data-test="dismiss"]') as HTMLButtonElement).click(); await flush()
  expect(skillApi.dismissSuggestion).toHaveBeenCalledWith('9007199254740993', '9007199254740995')
  expect(host.textContent).toContain('Suggestion changed')
  expect(host.textContent).toContain('Improve steps')
})
it('applies only after confirmation and refreshes the canonical skill', async () => {
  vi.mocked(skillApi.applySuggestion).mockResolvedValue({} as never)
  vi.mocked(skillApi.get).mockResolvedValue({ data: { ...skill('9007199254740993', false), version: '2' } } as never)
  const { host, updated } = mount(skill('9007199254740993', false)); await flush()
  vi.mocked(skillApi.suggestions).mockResolvedValue({ data: [{ ...proposal, status: 'applied' }] } as never)
  ;(host.querySelector('[data-test="apply"]') as HTMLButtonElement).click(); await flush(); await flush()
  expect(mcConfirm).toHaveBeenCalledOnce()
  expect(skillApi.applySuggestion).toHaveBeenCalledWith('9007199254740993', '9007199254740995')
  expect(updated).toHaveBeenCalledWith(expect.objectContaining({ version: '2' }))
})
it('does not apply cancelled or stale proposals', async () => {
  const { host, updated } = mount(skill('9007199254740993', false)); await flush()
  vi.mocked(mcConfirm).mockResolvedValueOnce(false)
  ;(host.querySelector('[data-test="apply"]') as HTMLButtonElement).click(); await flush()
  expect(skillApi.applySuggestion).not.toHaveBeenCalled()
  vi.mocked(skillApi.applySuggestion).mockRejectedValueOnce(new Error('Skill changed; review a new proposal'))
  ;(host.querySelector('[data-test="apply"]') as HTMLButtonElement).click(); await flush()
  expect(host.textContent).toContain('Skill changed; review a new proposal')
  expect(updated).not.toHaveBeenCalled()
})
