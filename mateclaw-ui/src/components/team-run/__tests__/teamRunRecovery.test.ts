import { createApp, nextTick } from 'vue'
import { createI18n } from 'vue-i18n'
import { afterEach, expect, it, vi } from 'vitest'
import { teamApi, type TeamRunEntry, type TeamRunTask } from '@/api'
import zh from '@/i18n/locales/zh-CN'
import TeamRunEntryLink from '../TeamRunEntryLink.vue'
import TeamRunRecovery from '../TeamRunRecovery.vue'

afterEach(() => vi.restoreAllMocks())

it.each([true, false])('shows the interruption and applies workspace recovery permissions (%s)', async canRecover => {
  const task = {
    id: '5', teamId: '10', runId: '20', subject: '核算乙', reason: '缺少材料费',
    conversationId: 'child', status: 'failed', metadata: '{"recoveryRevision":2}',
  } as TeamRunTask
  vi.spyOn(teamApi, 'getTask').mockResolvedValue({
    data: { task: { assigneeName: '分析师', task } },
  } as Awaited<ReturnType<typeof teamApi.getTask>>)
  const recover = vi.spyOn(teamApi, 'recoverTask').mockResolvedValue({} as Awaited<ReturnType<typeof teamApi.recoverTask>>)
  const host = document.createElement('div')
  const app = createApp(TeamRunRecovery, { task, canRecover })
  app.use(createI18n({ legacy: false, locale: 'zh', messages: { zh } }))
  app.mount(host)
  try {
    await vi.waitFor(() => expect(host.textContent).toContain('分析师'))
    expect(host.textContent).toContain('缺少材料费')
    const form = host.querySelector('form')
    if (canRecover) {
      expect(form?.textContent).toContain('仅重试此任务')
      form!.dispatchEvent(new Event('submit', { cancelable: true }))
      form!.dispatchEvent(new Event('submit', { cancelable: true }))
      await nextTick()
      expect(recover).toHaveBeenCalledTimes(1)
      expect(recover).toHaveBeenCalledWith('10', '5', '20', 2, '')
    } else {
      expect(form).toBeNull()
    }
  } finally {
    app.unmount()
  }
})

it.each([true, false])('expands the selected assignment inline only for a permitted user (%s)', async canAct => {
  const first = { id: '5', subject: '核算乙', reason: '缺少材料费', status: 'failed', conversationId: 'first' }
  const second = { ...first, id: '6', conversationId: 'second' }
  const entry: TeamRunEntry = {
    id: '20', teamId: '10', leadAgentId: '11', leadConversationId: 'lead', title: '预算复核',
    status: 'partial', hasConclusion: true, retrying: [], attention: ['核算乙'], interruptedTasks: [first, second],
  }
  const get = vi.spyOn(teamApi, 'getTask').mockResolvedValue({ data: { task: {
    assigneeName: '分析师', task: { ...second, metadata: '{"recoveryRevision":1}' },
  } } } as Awaited<ReturnType<typeof teamApi.getTask>>)
  const recover = vi.spyOn(teamApi, 'recoverTask').mockResolvedValue({} as Awaited<ReturnType<typeof teamApi.recoverTask>>)
  const refresh = vi.fn()
  const app = createApp(TeamRunEntryLink, { entry, canAct, onRefresh: refresh })
  app.component('RouterLink', { template: '<a><slot /></a>' })
  app.use(createI18n({ legacy: false, locale: 'zh', messages: { zh } }))
  const host = document.createElement('div')
  app.mount(host)
  try {
    expect(get).not.toHaveBeenCalled()
    const buttons = host.querySelectorAll<HTMLButtonElement>('button')
    expect(buttons.length).toBe(canAct ? 2 : 0)
    if (!canAct) return
    buttons[1].click()
    await vi.waitFor(() => expect(host.querySelector('input')).not.toBeNull())
    expect(get).toHaveBeenCalledWith('10', '6')
    const input = host.querySelector('input')!
    input.value = '材料费 35 元'
    input.dispatchEvent(new Event('input'))
    await nextTick()
    expect(host.querySelector('form button')!.textContent).toBe('补充并重试')
    host.querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true }))
    await vi.waitFor(() => expect(refresh).toHaveBeenCalledTimes(1))
    expect(refresh).toHaveBeenCalledWith(true)
    expect(recover).toHaveBeenCalledExactlyOnceWith('10', '6', '20', 1, '材料费 35 元')
  } finally {
    app.unmount()
  }
})
