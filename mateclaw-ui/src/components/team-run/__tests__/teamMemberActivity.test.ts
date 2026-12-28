import { createApp, nextTick, ref } from 'vue'
import { createI18n } from 'vue-i18n'
import { expect, it } from 'vitest'
import type { TeamMemberActivity as Activity } from '@/api'
import zh from '@/i18n/locales/zh-CN'
import TeamMemberActivity from '../TeamMemberActivity.vue'

it('shows the member and keeps timeout feedback when a retry queues again', async () => {
  const rows = ref<Activity[]>([{ taskId: '12', agentId: '30', subject: '乙项预算',
    state: 'queued', retryReason: null }])
  const names = new Map([['30', '分析师']])
  const app = createApp({ components: { TeamMemberActivity }, setup: () => ({ rows, names }),
    template: '<TeamMemberActivity team-id="2" :names="names" :rows="rows" can-act />' })
  app.use(createI18n({ legacy: false, locale: 'zh', messages: { zh } }))
  const host = document.createElement('div')
  app.mount(host)
  try {
    expect(host.textContent).toContain('模型排队中 · 分析师')
    expect(host.textContent).toContain('无需处理')
    rows.value[0].state = 'interrupted'
    rows.value[0].retryReason = 'MODEL_QUEUE_TIMEOUT'
    rows.value[0].retryCount = 1
    await nextTick()
    expect(host.textContent).toContain('等待模型超时')
    expect(host.textContent).toContain('需要你处理')
    expect(host.textContent).toContain('已重试 1 次')
    rows.value[0].retryCount = 2
    for (const state of ['retrying', 'queued'] as const) {
      rows.value[0].state = state
      await nextTick()
      expect(host.textContent).toContain('重试原因 · 等待模型超时')
      expect(host.textContent).toContain('已重试 2 次')
      expect(host.textContent).toContain('无需处理')
    }
    rows.value = []
    await nextTick()
    expect(host.textContent).toBe('')
  } finally {
    app.unmount()
  }
})
