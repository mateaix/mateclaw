import { createApp, h, nextTick } from 'vue'
import { createI18n } from 'vue-i18n'
import { afterEach, expect, it, vi } from 'vitest'
import en from '@/i18n/locales/en-US'
import zh from '@/i18n/locales/zh-CN'

vi.mock('@/api/index', () => ({ skillApi: {
  curatorStatus: vi.fn(), curatorReports: vi.fn().mockResolvedValue({ data: [] }),
  routines: vi.fn().mockResolvedValue({ data: { items: [{
    id: '9007199254740993', status: 'observing', qualified: true,
    representativeText: 'Reusable routine', occurrenceCount: 3, distinctDayCount: 3,
  }] } }),
  curatorSnapshots: vi.fn().mockResolvedValue({ data: [] }),
  curatorUnmanaged: vi.fn().mockResolvedValue({ data: [] }),
  curatorManaged: vi.fn().mockResolvedValue({ data: [] }),
} }))
import { skillApi } from '@/api/index'
import SkillCurator from '../index.vue'

const apps: ReturnType<typeof createApp>[] = []
afterEach(() => { apps.splice(0).forEach(app => app.unmount()); document.body.innerHTML = '' })
async function mount(budget?: { limit: number; used: number; reached: boolean }, locale = 'en') {
  vi.mocked(skillApi.curatorStatus).mockResolvedValue({ data: {
    config: { enabled: true }, control: { activated: true, paused: false },
    counts: {}, lastReport: null, ...(budget ? { learningBudget: budget } : {}),
  } } as never)
  const host = document.createElement('div'); document.body.append(host)
  const app = createApp({ render: () => h(SkillCurator) })
  app.use(createI18n({ legacy: false, locale, messages: { en, zh } }))
  app.component('el-icon', { template: '<span><slot /></span>' })
  apps.push(app); app.mount(host)
  for (let i = 0; i < 6; i++) { await Promise.resolve(); await nextTick() }
  return host
}

it.each([['en', 'Unlimited'], ['zh', '不限制']])('shows unlimited budget in %s without a zero denominator', async (locale, label) => {
  const host = await mount({ limit: 0, used: 0, reached: false }, locale)
  expect(host.querySelector('[data-test="learning-budget"]')?.textContent).toContain(label)
  expect(host.textContent).not.toContain('0/0')
})
it('shows current occupancy and configured limit', async () => {
  const host = await mount({ limit: 10, used: 4, reached: false })
  expect(host.querySelector('[data-test="learning-budget"]')?.textContent).toContain('4 / 10')
  expect(host.querySelector('[data-test="learning-budget-reached"]')).toBeNull()
})
it.each([
  ['en', 'Automatic skill creation is paused. Existing skill improvements and manual actions remain available.', en.skillCurator.routinePromote],
  ['zh', '自动新增技能已暂停，仍可改进现有技能和执行手动操作。', zh.skillCurator.routinePromote],
])('explains reached budget in %s without disabling manual promotion', async (locale, message, promoteLabel) => {
  const host = await mount({ limit: 10, used: 12, reached: true }, locale)
  expect(host.querySelector('[data-test="learning-budget"]')?.textContent).toContain('12 / 10')
  expect(host.querySelector('[data-test="learning-budget-reached"]')?.textContent).toBe(message)
  const promote = Array.from(host.querySelectorAll('button')).find(button => button.textContent?.trim() === promoteLabel)
  expect(promote).toBeDefined()
  expect(promote?.disabled).toBe(false)
})
it('hides budget status for older backends', async () => {
  const host = await mount()
  expect(host.querySelector('[data-test="learning-budget"]')).toBeNull()
  expect(host.querySelector('[data-test="learning-budget-reached"]')).toBeNull()
})
