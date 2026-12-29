import { createApp } from 'vue'
import { createI18n } from 'vue-i18n'
import { createMemoryHistory, createRouter } from 'vue-router'
import { expect, it, vi } from 'vitest'
import { teamApi, teamRunApi } from '@/api'
import zh from '@/i18n/locales/zh-CN'
import EmployeeTeamRoster from '../EmployeeTeamRoster.vue'

vi.mock('@/composables/useTeamEvents', () => ({ subscribeTeamEvents: () => () => {} }))

it('starts a review with the selected team and recovers its saved conclusion on demand', async () => {
  const team = { id: '90071992547409933', leadAgentId: '10', name: '方案评审团', status: 'active' }
  const run = {
    id: '21', teamId: team.id, title: '上线评审', status: 'completed', tasks: [],
    progress: { total: 2, done: 2, failed: 0, inReview: 0, percent: 100 },
  }
  vi.spyOn(teamApi, 'list').mockResolvedValue({ data: [{ team }] } as never)
  const entry = { ...run, leadAgentId: team.leadAgentId, leadConversationId: 'original-lead', attention: [], retrying: [], hasConclusion: true }
  vi.spyOn(teamRunApi, 'roster').mockResolvedValue({ data: [entry] } as never)
  const list = vi.spyOn(teamRunApi, 'listByTeamPage').mockResolvedValue({
    data: { items: [{ ...run, entry }], nextCursor: null },
  } as never)
  vi.spyOn(teamRunApi, 'get').mockResolvedValue({ data: { ...run, finalSummary: '建议先灰度。' } } as never)
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/chat', component: { render: () => null } },
  ] })
  const app = createApp(EmployeeTeamRoster, { agents: [{ id: '10', enabled: true }], search: '评审' })
  app.use(router)
  app.use(createI18n({ legacy: false, locale: 'zh-CN', messages: { 'zh-CN': zh } }))
  const host = document.createElement('div')
  try {
    app.mount(host)
    await vi.waitFor(() => expect(host.textContent).toContain('发起任务'))
    const link = host.querySelector('a')!
    expect(router.resolve(link.getAttribute('href')!).query).toEqual({
      teamId: team.id, agentId: '10', action: 'newChat',
    })
    const cardQuery = { teamId: team.id, agentId: team.leadAgentId, conversationId: 'original-lead', historyRunId: run.id }
    const checkEntry = () => {
      const entryLink = host.querySelector('a[data-progress-link]')!
      expect(entryLink.textContent).toContain('已有结论')
      expect(router.resolve(entryLink.getAttribute('href')!).query).toEqual(cardQuery)
    }
    checkEntry()
    expect(list).not.toHaveBeenCalled()
    host.querySelector('button')!.click()
    await vi.waitFor(() => expect(host.querySelector('[data-team-run-row]')).not.toBeNull())
    checkEntry()
    host.querySelector<HTMLButtonElement>('[data-team-run-row]')!.click()
    await vi.waitFor(() => expect(host.textContent).toContain('建议先灰度。'))
  } finally {
    app.unmount()
    vi.restoreAllMocks()
  }
})
