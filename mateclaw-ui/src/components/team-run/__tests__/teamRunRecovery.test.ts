import { createApp, nextTick } from 'vue'
import { createI18n } from 'vue-i18n'
import { afterEach, expect, it, vi } from 'vitest'
import { teamApi, type TeamRunTask } from '@/api'
import zh from '@/i18n/locales/zh-CN'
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
