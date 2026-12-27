import { createApp } from 'vue'
import { createI18n } from 'vue-i18n'
import { createMemoryHistory, createRouter } from 'vue-router'
import { expect, it, vi } from 'vitest'
import { teamApi, type TeamTemplateRole } from '@/api'
import zh from '@/i18n/locales/zh-CN'
import TeamTemplatePicker from '../TeamTemplatePicker.vue'

it('identifies the missing role, confirms the hire, preserves available choices on conflict and opens the new team chat', async () => {
  const candidates = [{ id: '90071992547409931', name: '主持人' }, { id: '2', name: '项目经理' }]
  const roles: TeamTemplateRole[] = [
    { key: 'lead', title: '评审主持人', duty: '汇总', candidates, suggestedId: candidates[0].id },
    { key: 'delivery', title: '交付评审员', duty: '比较时间', candidates, suggestedId: '2' },
    { key: 'risk', title: '风险评审员', duty: '核查风险', candidates, suggestedId: null },
  ]
  vi.spyOn(teamApi, 'teamTemplates').mockResolvedValue({ data: [{ id: 'proposal-review', name: '方案评审团' }, { id: 'team-7', name: '专家组' }] })
  const preview = vi.spyOn(teamApi, 'templateRoles').mockImplementation(async key => ({
    data: key === 'proposal-review' ? roles.slice(0, 1) : roles,
  }))
  const create = vi.spyOn(teamApi, 'createFromTemplate').mockRejectedValueOnce(new Error('请重新选择'))
    .mockResolvedValue({ data: { id: '45', leadAgentId: candidates[0].id } } as never)
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/', component: { render: () => null } }, { path: '/chat', component: { render: () => null } },
  ] })
  const app = createApp(TeamTemplatePicker)
  app.use(router)
  app.use(createI18n({ legacy: false, locale: 'zh-CN', messages: { 'zh-CN': zh } }))
  const host = document.createElement('div')
  try {
    app.mount(host)
    host.querySelector('button')!.click()
    await vi.waitFor(() => expect(host.textContent).toContain('评审主持人'))
    const picker = host.querySelector('select')!
    picker.value = 'team-7'
    picker.dispatchEvent(new Event('change'))
    await vi.waitFor(() => expect(host.querySelector('[aria-label="风险评审员"]')).not.toBeNull())
    expect(preview).toHaveBeenLastCalledWith('team-7', 'zh-CN')
    const submit = host.querySelector<HTMLButtonElement>('button[type=submit]')!
    const risk = host.querySelectorAll('select')[3]
    expect(submit.disabled).toBe(false)
    expect(risk.selectedOptions[0].textContent).toContain('待补人')
    expect(Array.from(risk.options).filter(option => option.disabled)).toHaveLength(2)
    expect(host.textContent).toContain('复用 2 位员工')
    expect(submit.textContent).toContain('补建 1 位并进入对话')
    const send = () => host.querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true }))
    send()
    await vi.waitFor(() => expect(host.textContent).toContain('请重新选择'))
    send()
    await vi.waitFor(() => expect(router.currentRoute.value.path).toBe('/chat'))
    expect(create.mock.calls[0]).toEqual(create.mock.calls[1])
    expect(create.mock.calls[0][0]).toBe('team-7')
    expect(create.mock.calls[0][2]).toEqual({ lead: candidates[0].id, delivery: '2', risk: 'new' })
    expect(router.currentRoute.value.query).toEqual({ teamId: '45', agentId: candidates[0].id, action: 'newChat' })
  } finally {
    app.unmount()
    vi.restoreAllMocks()
  }
})
