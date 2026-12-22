import { createApp, nextTick } from 'vue'
import { createI18n } from 'vue-i18n'
import { afterEach, expect, it, vi } from 'vitest'
import { templateApi } from '@/api/index'
import SalesWorkbench from '../SalesWorkbench.vue'

const template = { id: 'data-analyst', nameZh: '数据分析师', name: 'Data Analyst' }
const employee = { id: '9007199254740993123', name: template.nameZh, agentType: 'react' as const }
const cleanup: (() => void)[] = []
afterEach(() => {
  cleanup.splice(0).forEach((fn) => fn())
  vi.restoreAllMocks()
})

async function mount(existing = false, canCreate = true) {
  vi.spyOn(templateApi, 'list').mockResolvedValue({ data: [template] } as never)
  const stage = vi.fn()
  const host = document.createElement('div')
  const app = createApp(SalesWorkbench, {
    agents: existing ? [employee] : [],
    canCreate,
    model: 'model',
    onStage: stage,
  })
  app.use(createI18n({ legacy: false, locale: 'zh-CN' }))
  app.mount(host)
  let mounted = true
  const dispose = () => {
    if (mounted) app.unmount()
    mounted = false
  }
  cleanup.push(dispose)
  const dialog = host.querySelector('dialog')!
  dialog.showModal = vi.fn()
  dialog.close = vi.fn()
  host.querySelector<HTMLButtonElement>('.entry')!.click()
  await Promise.resolve()
  await nextTick()
  const select = host.querySelector('select')!
  const submit = host.querySelector<HTMLButtonElement>('.primary')!
  async function choose(id: string) {
    select.value = id
    select.dispatchEvent(new Event('change'))
    await nextTick()
  }
  return { stage, host, choose, submit, dispose }
}

it('uses explicit selection, avoids a duplicate name and never submits preview results', async () => {
  const { host, choose, stage, submit } = await mount(true)
  expect(host.querySelector('option[value=new]')).toBeNull()
  expect(submit.disabled).toBe(true)
  await choose(employee.id)
  submit.click()
  expect(stage).toHaveBeenCalledWith(employee.id, expect.not.stringContaining('220'), undefined)
})

it('clears sample data when switching input mode and hides creation from viewers', async () => {
  const { host } = await mount(false, false)
  host.querySelector<HTMLButtonElement>('[aria-pressed=false]')!.click()
  await nextTick()
  expect(host.querySelector('textarea')!.value).toBe('')
  expect(host.querySelector('aside')).toBeNull()
  expect(host.querySelector('option[value=new]')).toBeNull()
})

it.each([false, true])('coalesces clicks and ignores disposed views (disposed=%s)', async (disposed) => {
  const { choose, submit, stage, dispose } = await mount()
  const apply = vi.spyOn(templateApi, 'apply').mockResolvedValue({ data: employee } as never)
  await choose('new')
  submit.click()
  submit.click()
  if (disposed) dispose()
  await nextTick()
  expect(apply).toHaveBeenCalledTimes(1)
  if (disposed) expect(stage).not.toHaveBeenCalled()
  else expect(stage).toHaveBeenCalledWith(employee.id, expect.stringContaining('140'), employee)
})
