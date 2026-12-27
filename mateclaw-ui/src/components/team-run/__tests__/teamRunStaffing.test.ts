import { createApp, nextTick } from 'vue'
import { createI18n } from 'vue-i18n'
import { afterEach, expect, it, vi } from 'vitest'
import { teamRunApi } from '@/api'
import zh from '@/i18n/locales/zh-CN'
import TeamRunStaffing from '../TeamRunStaffing.vue'

afterEach(() => vi.restoreAllMocks())

it('opens a role in place and reuses the hiring request after a lost response', async () => {
  const lookup = vi.spyOn(teamRunApi, 'staffing').mockResolvedValue({
    data: {
      role: { subject: '核算乙', title: '核算员', duty: '核算乙的费用' },
      employees: [{ id: '9007199254740997', name: '分析师', duty: '分析数据', onTeam: false }],
      suggestedId: '9007199254740997',
      division: [
        { subject: '甲', title: '复核员', duty: '核算甲', assignee: '复核员工' },
        { subject: '核算乙', title: '核算员', duty: '核算乙的费用', assignee: null },
      ],
    },
  } as Awaited<ReturnType<typeof teamRunApi.staffing>>)
  const assign = vi.spyOn(teamRunApi, 'assign').mockRejectedValueOnce(new Error('offline'))
    .mockResolvedValueOnce({} as Awaited<ReturnType<typeof teamRunApi.assign>>)
  const host = document.createElement('div')
  const app = createApp(TeamRunStaffing, { runId: '12', subject: '核算乙' })
  app.use(createI18n({ legacy: false, locale: 'zh', messages: { zh } }))
  app.mount(host)
  try {
    expect(lookup).not.toHaveBeenCalled()
    host.querySelector('button')!.click()
    await vi.waitFor(() => expect(host.querySelector('select')).not.toBeNull())
    expect(host.querySelector('dl')!.textContent).toContain('复核员工')
    const select = host.querySelector('select')!
    expect(select.value).toBe('9007199254740997')
    select.value = 'new'
    select.dispatchEvent(new Event('change'))
    await nextTick()
    const submit = host.querySelector<HTMLButtonElement>('.staffing-form button')!
    submit.click()
    await vi.waitFor(() => expect(host.querySelector('[role=alert]')?.textContent).toBe('offline'))
    submit.click()
    await vi.waitFor(() => expect(host.querySelector('section')).toBeNull())
    expect(assign).toHaveBeenCalledTimes(2)
    expect(assign.mock.calls[0]).toEqual(['12', '核算乙', 'new', expect.any(String)])
    expect(assign.mock.calls[1]).toEqual(assign.mock.calls[0])
  } finally {
    app.unmount()
  }
})
