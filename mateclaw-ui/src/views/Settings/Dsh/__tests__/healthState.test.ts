import { afterEach, expect, it, vi } from 'vitest'
import { createApp, nextTick } from 'vue'
import DshSettings from '../index.vue'

const api = vi.hoisted(() => ({ status: vi.fn(), testConnection: vi.fn(), saveConfig: vi.fn(), history: vi.fn().mockResolvedValue({ data: [] }), addVersion: vi.fn(), install: vi.fn(), verify: vi.fn(), upgradeStatus: vi.fn(), rollback: vi.fn() }))
vi.mock('@/api', () => ({ dshApi: api }))
vi.mock('@/composables/useMcToast', () => ({ mcToast: { success: vi.fn(), error: vi.fn() } }))
let unmount: (() => void) | undefined
afterEach(() => { unmount?.(); document.body.innerHTML = ''; sessionStorage.clear(); vi.clearAllMocks() })
async function flush() { for (let i = 0; i < 10; i++) { await Promise.resolve(); await nextTick() } }

it('clears a previous successful handshake after a failed recheck', async () => {
  const ready = { state: 'READY', installed: true, enabled: false, config: {}, managed: {}, handshake: { success: true } }
  api.status.mockResolvedValueOnce({ data: ready }).mockResolvedValue({ data: { ...ready, handshake: { success: false } } })
  api.testConnection.mockResolvedValue({ data: { success: false, message: 'SDK handshake failed' } })
  const host = document.createElement('div'); document.body.append(host)
  const app = createApp(DshSettings); app.mount(host); unmount = () => app.unmount()
  await flush()
  const button = (label: string) => [...host.querySelectorAll('button')].find(item => item.textContent === label)!
  expect(button('启用 DSH').disabled).toBe(false)
  button('测试 SDK 握手').click(); await flush()
  expect(button('启用 DSH').disabled).toBe(true)
  expect(host.querySelector('.error-card')?.textContent).toContain('SDK handshake failed')
  expect(api.status).toHaveBeenCalledTimes(2)
})

it('lets an administrator repair malformed stored patches', async () => {
  api.status.mockReset()
  api.status.mockResolvedValueOnce({ data: { state: 'CONFIG_INVALID', installed: false, config: {},
    managed: { 'dsh.patch_paths': '[', 'dsh.api_key': '****' } } })
    .mockResolvedValue({ data: { state: 'READY', installed: true, config: {}, managed: { 'dsh.patch_paths': '[]' } } })
  api.saveConfig.mockResolvedValue({ data: {} })
  const host = document.createElement('div'); document.body.append(host)
  const app = createApp(DshSettings); app.mount(host); unmount = () => app.unmount()
  await flush()
  const patch = [...host.querySelectorAll('label')].find(item => item.textContent?.includes('Patch'))!.querySelector('input')!
  expect(patch.value).toBe('[')
  expect(host.querySelector<HTMLInputElement>('input[type="password"]')!.value).toBe('')
  patch.value = '[]'; patch.dispatchEvent(new Event('input', { bubbles: true })); await nextTick()
  ;[...host.querySelectorAll('button')].find(item => item.textContent === '保存配置')!.click()
  await flush()
  expect(api.saveConfig).toHaveBeenCalledWith(expect.objectContaining({ 'dsh.patch_paths': '[]' }))
  expect(host.querySelector('.state-pill')?.textContent).toBe('已安装待验证')
})


it('renders only the server catalog and keeps an installed catalog version selected', async () => {
  api.status.mockReset()
  api.status.mockResolvedValue({ data: { state: 'READY', installed: true, config: {}, managed: {},
    activeVersion: '0.2.0-rc.1', catalog: [
      { version: '0.2.1-rc.2', channel: 'next' }, { version: '0.2.0-rc.1', channel: 'retained' },
    ] } })
  const host = document.createElement('div'); document.body.append(host)
  const app = createApp(DshSettings); app.mount(host); unmount = () => app.unmount()
  await flush()
  const select = host.querySelector<HTMLSelectElement>('.version-field select')!
  expect([...select.options].map(item => item.value)).toEqual(['0.2.1-rc.2', '0.2.0-rc.1'])
  expect(select.value).toBe('0.2.0-rc.1')
})


it('blocks upgrades when no trusted catalog is available', async () => {
  api.status.mockReset()
  api.status.mockResolvedValue({ data: { state: 'READY', installed: true, config: {}, managed: {}, catalog: [] } })
  const host = document.createElement('div'); document.body.append(host)
  const app = createApp(DshSettings); app.mount(host); unmount = () => app.unmount()
  await flush()
  const install = [...host.querySelectorAll('button')].find(item => item.textContent === '安装 / 升级所选版本')!
  expect(install.disabled).toBe(true)
})

it('selects the recommended release for a fresh installation', async () => {
  api.status.mockReset()
  api.status.mockResolvedValue({ data: { installed: false, config: {}, managed: {}, recommendedVersion: 'stable', catalog: [{version:'preview'}, {version:'stable'}] } })
  const host = document.createElement('div'); document.body.append(host)
  const app = createApp(DshSettings); app.mount(host); unmount = () => app.unmount()
  await flush()
  expect(host.querySelector<HTMLSelectElement>('.version-field select')!.value).toBe('stable')
})

it('preserves unsaved configuration and blocks checks against stale settings', async () => {
  api.status.mockReset()
  api.status.mockResolvedValue({ data: { installed: true, config: {}, managed: {}, handshake: {success:true} } })
  const host = document.createElement('div'); document.body.append(host)
  const app = createApp(DshSettings); app.mount(host); unmount = () => app.unmount()
  await flush()
  const model = [...host.querySelectorAll('label')].find(item => item.textContent === '模型')!.querySelector('input')!
  model.value = 'draft-model'; model.dispatchEvent(new Event('input', {bubbles:true})); await nextTick()
  const button = [...host.querySelectorAll('button')].find(item => item.textContent === '测试 SDK 握手')!
  expect(button.disabled).toBe(true)
  expect(host.textContent).toContain('未保存')
})

it('keeps edits made while a save is in flight', async () => {
  api.status.mockReset(); api.history.mockResolvedValue({data:[]})
  api.status.mockResolvedValue({data:{installed:true,config:{},managed:{'dsh.model_name':'saved-model'}}})
  let finish!: (value: unknown) => void
  api.saveConfig.mockImplementationOnce(() => new Promise(resolve => {finish = resolve}))
  const host = document.createElement('div'); document.body.append(host)
  const app = createApp(DshSettings); app.mount(host); unmount = () => app.unmount(); await flush()
  const model = [...host.querySelectorAll('label')].find(item => item.textContent === '模型')!.querySelector('input')!
  const edit = (value: string) => {model.value=value; model.dispatchEvent(new Event('input',{bubbles:true}))}
  edit('first-draft'); await nextTick()
  ;[...host.querySelectorAll('button')].find(item => item.textContent === '保存配置')!.click(); await flush()
  edit('second-draft'); await nextTick(); finish({data:{}}); await flush()
  expect(model.value).toBe('second-draft')
  expect(host.textContent).toContain('未保存')
})

it('shows persisted history and allows rollback after reload', async () => {
  api.status.mockReset(); api.status.mockResolvedValue({data:{installed:true,config:{},managed:{}}})
  const previous = {id:'persisted',state:'COMPLETED',targetVersion:'0.2.1',previousGeneration:'old',rollbackAvailable:'true'}
  api.history.mockResolvedValue({data:[previous]}); api.upgradeStatus.mockResolvedValue({data:previous})
  const host = document.createElement('div'); document.body.append(host)
  const app = createApp(DshSettings); app.mount(host); unmount = () => app.unmount(); await flush()
  expect(host.textContent).toContain('操作历史')
  expect(host.textContent).toContain('回滚此版本和数据')
  expect(api.upgradeStatus).toHaveBeenCalledWith('persisted')
})

it('adds an official npm version, selects it, and installs with the current revision', async () => {
  api.status.mockReset(); api.history.mockResolvedValue({data:[]})
  const status = {installed:false,config:{},managed:{},configRevision:'rev-42',recommendedVersion:'0.2.2',catalog:[{version:'0.2.2'}]}
  api.status.mockResolvedValueOnce({data:status}).mockResolvedValue({data:{...status,catalog:[...status.catalog,{version:'0.2.3-alpha.4'}]}})
  api.addVersion.mockResolvedValue({data:{version:'0.2.3-alpha.4'}})
  const operation = {id:'new-install',state:'COMPLETED',targetVersion:'0.2.3-alpha.4'}
  api.install.mockResolvedValue({data:operation}); api.upgradeStatus.mockResolvedValue({data:operation})
  const host = document.createElement('div'); document.body.append(host)
  const app = createApp(DshSettings); app.mount(host); unmount = () => app.unmount(); await flush()
  const version = host.querySelector<HTMLInputElement>('input[aria-label="添加精确版本"]')!
  version.value='0.2.3-alpha.4'; version.dispatchEvent(new Event('input',{bubbles:true})); await nextTick()
  const add = [...host.querySelectorAll('button')].find(item => item.textContent === '添加版本')
  expect(add).toBeDefined(); add!.click(); await flush()
  expect(api.addVersion).toHaveBeenCalledWith('0.2.3-alpha.4')
  expect(host.querySelector<HTMLSelectElement>('.version-field select')!.value).toBe('0.2.3-alpha.4')
  ;[...host.querySelectorAll('button')].find(item => item.textContent === '安装 / 升级所选版本')!.click(); await flush()
  expect(api.install).toHaveBeenCalledWith({targetVersion:'0.2.3-alpha.4',expectedRevision:'rev-42',idempotencyKey:expect.any(String)})
  expect(host.textContent).toContain('官方 npm')
})

it('does not offer rollback when the server explicitly denies it', async () => {
  api.status.mockReset(); api.status.mockResolvedValue({data:{installed:true,config:{},managed:{}}})
  const previous = {id:'old',state:'COMPLETED',previousGeneration:'retained',rollbackAvailable:'false'}
  api.history.mockResolvedValue({data:[previous]}); api.upgradeStatus.mockResolvedValue({data:previous})
  const host = document.createElement('div'); document.body.append(host)
  const app = createApp(DshSettings); app.mount(host); unmount = () => app.unmount(); await flush()
  expect([...host.querySelectorAll('button')].filter(item => item.textContent?.startsWith('回滚'))).toHaveLength(0)
})

it('requires an installed runtime before enabling even when stale handshake evidence exists', async () => {
  api.status.mockReset(); api.status.mockResolvedValue({data:{installed:false,config:{},managed:{},handshake:{success:true}}}); api.history.mockResolvedValue({data:[]})
  const host = document.createElement('div'); document.body.append(host)
  const app = createApp(DshSettings); app.mount(host); unmount = () => app.unmount(); await flush()
  expect([...host.querySelectorAll('button')].find(item => item.textContent === '启用 DSH')!.disabled).toBe(true)
})

it('explains model validation failure with a recovery action', async () => {
  api.status.mockReset(); api.status.mockResolvedValue({data:{installed:true,config:{},managed:{}}})
  const failed = {id:'failure',state:'FAILED',errorCode:'dsh.candidate_model_check_failed',message:'Candidate failed validation'}
  api.history.mockResolvedValue({data:[failed]}); api.upgradeStatus.mockResolvedValue({data:failed})
  const host = document.createElement('div'); document.body.append(host)
  const app = createApp(DshSettings); app.mount(host); unmount = () => app.unmount(); await flush()
  expect(host.querySelector('.error-card')?.textContent).toContain('检查模型名称、API Key 和 Base URL')
})

it('blocks runtime transitions when configuration has unsaved edits', async () => {
  api.status.mockReset(); api.status.mockResolvedValue({data:{installed:true,config:{},managed:{},catalog:[{version:'0.2.2'}]}})
  const old = {id:'rollback-dirty',state:'COMPLETED',previousGeneration:'old',rollbackAvailable:'true'}
  api.history.mockResolvedValue({data:[old]}); api.upgradeStatus.mockResolvedValue({data:old})
  const host = document.createElement('div'); document.body.append(host)
  const app = createApp(DshSettings); app.mount(host); unmount = () => app.unmount(); await flush()
  const model = [...host.querySelectorAll('label')].find(item => item.textContent === '模型')!.querySelector('input')!
  model.value='dirty-model'; model.dispatchEvent(new Event('input',{bubbles:true})); await nextTick()
  const version = host.querySelector<HTMLInputElement>('input[aria-label="添加精确版本"]')!
  version.value='0.2.3'; version.dispatchEvent(new Event('input',{bubbles:true})); await nextTick()
  const buttons = [...host.querySelectorAll('button')].filter(item => item.textContent === '安装 / 升级所选版本' || item.textContent?.startsWith('回滚') || item.textContent === '添加版本')
  expect(buttons.length).toBeGreaterThanOrEqual(4)
  expect(buttons.every(button => button.disabled)).toBe(true)
  buttons.forEach(button => button.click()); await flush()
  expect(api.install).not.toHaveBeenCalled(); expect(api.rollback).not.toHaveBeenCalled(); expect(api.addVersion).not.toHaveBeenCalled()
})

it('locks configuration before install responds and refreshes generation paths without losing other drafts', async () => {
  api.status.mockReset(); api.history.mockResolvedValue({data:[]})
  const before = {installed:true,config:{},activeGeneration:'old',managed:{'dsh.executable_path':'/old/dsh','dsh.home_root':'/old/home'},catalog:[{version:'0.2.2'}]}
  api.status.mockResolvedValueOnce({data:before}).mockResolvedValue({data:{...before,activeGeneration:'new',managed:{'dsh.executable_path':'/new/dsh','dsh.home_root':'/new/home'}}})
  let finish!: (value: unknown) => void
  api.install.mockImplementationOnce(() => new Promise(resolve => {finish=resolve}))
  const done = {id:'install-lock',state:'COMPLETED'}; api.upgradeStatus.mockResolvedValue({data:done}); api.saveConfig.mockResolvedValue({data:{}})
  const host = document.createElement('div'); document.body.append(host)
  const app = createApp(DshSettings); app.mount(host); unmount = () => app.unmount(); await flush()
  ;[...host.querySelectorAll('button')].find(item => item.textContent === '高级配置')!.click(); await nextTick()
  ;[...host.querySelectorAll('button')].find(item => item.textContent === '安装 / 升级所选版本')!.click(); await nextTick()
  expect([...host.querySelectorAll<HTMLInputElement>('.form-grid input')].every(input => input.disabled)).toBe(true)
  const model = [...host.querySelectorAll('label')].find(item => item.textContent === '模型')!.querySelector('input')!
  model.value='race-draft'; model.dispatchEvent(new Event('input',{bubbles:true})); await nextTick()
  finish({data:done}); await flush()
  const executable = [...host.querySelectorAll('label')].find(item => item.textContent === '可执行文件')!.querySelector('input')!
  expect(executable.value).toBe('/new/dsh'); expect(model.value).toBe('race-draft'); expect(model.disabled).toBe(false)
  ;[...host.querySelectorAll('button')].find(item => item.textContent === '保存配置')!.click(); await flush()
  expect(api.saveConfig).toHaveBeenCalledWith(expect.objectContaining({'dsh.executable_path':'/new/dsh','dsh.home_root':'/new/home','dsh.model_name':'race-draft'}))
})

it('hydrates new generation paths after a normal completed installation', async () => {
  api.status.mockReset(); api.history.mockResolvedValue({data:[]})
  const before = {installed:true,config:{},activeGeneration:'before',managed:{'dsh.executable_path':'/before/dsh','dsh.home_root':'/before/home'},catalog:[{version:'0.2.2'}]}
  api.status.mockResolvedValueOnce({data:before}).mockResolvedValue({data:{...before,activeGeneration:'after',managed:{'dsh.executable_path':'/after/dsh','dsh.home_root':'/after/home'}}})
  const done = {id:'normal-complete',state:'COMPLETED'}; api.install.mockResolvedValue({data:done}); api.upgradeStatus.mockResolvedValue({data:done})
  const host = document.createElement('div'); document.body.append(host)
  const app = createApp(DshSettings); app.mount(host); unmount = () => app.unmount(); await flush()
  ;[...host.querySelectorAll('button')].find(item => item.textContent === '安装 / 升级所选版本')!.click(); await flush()
  ;[...host.querySelectorAll('button')].find(item => item.textContent === '高级配置')!.click(); await nextTick()
  const field = (label: string) => [...host.querySelectorAll('label')].find(item => item.textContent === label)!.querySelector('input')!
  expect(field('可执行文件').value).toBe('/after/dsh'); expect(field('独立数据根目录').value).toBe('/after/home')
  expect(field('模型').disabled).toBe(false)
  expect(host.textContent).not.toContain('有未保存的修改')
})

it('keeps saves locked while a polled completion refreshes runtime paths and after refresh failure until retry succeeds', async () => {
  api.status.mockReset()
  const before = {installed:true,config:{},activeGeneration:'old',managed:{'dsh.executable_path':'/old/dsh','dsh.home_root':'/old/home'}}
  let finishPoll!: (value: unknown) => void
  let failRefresh!: (reason: Error) => void
  api.status.mockResolvedValueOnce({data:before}).mockImplementationOnce(() => new Promise((_resolve,reject) => {failRefresh=reject})).mockResolvedValue({data:{...before,activeGeneration:'new',managed:{'dsh.executable_path':'/new/dsh','dsh.home_root':'/new/home'}}})
  api.history.mockResolvedValue({data:[{id:'polled-refresh',state:'CHECKING'}]})
  api.upgradeStatus.mockImplementationOnce(() => new Promise(resolve => {finishPoll=resolve}))
  const host = document.createElement('div'); document.body.append(host)
  const app = createApp(DshSettings); app.mount(host); unmount = () => app.unmount(); await flush()
  finishPoll({data:{id:'polled-refresh',state:'COMPLETED'}}); await flush()
  const save = [...host.querySelectorAll('button')].find(item => item.textContent === '保存配置')!
  expect(save.disabled).toBe(true)
  save.dispatchEvent(new MouseEvent('click',{bubbles:true})); await flush(); expect(api.saveConfig).not.toHaveBeenCalled()
  failRefresh(new Error('status offline')); await flush()
  expect(save.disabled).toBe(true)
  const retry = [...host.querySelectorAll('button')].find(item => item.textContent === '重试刷新运行时状态')!
  expect(retry).toBeDefined(); retry.click(); await flush()
  expect(save.disabled).toBe(false)
  ;[...host.querySelectorAll('button')].find(item => item.textContent === '高级配置')!.click(); await nextTick()
  expect([...host.querySelectorAll('label')].find(item => item.textContent === '可执行文件')!.querySelector('input')!.value).toBe('/new/dsh')
})

it('saves frontend reasoning and recovery choices and explains protocol diagnostics', async () => {
  api.status.mockReset()
  api.status.mockResolvedValue({ data: { state: 'READY', installed: true, config: {}, managed: {}, handshake: {
    success: true, compatibility: { status: 'COMPATIBLE', protocolVersion: '0.0.1' },
    effectiveParameters: { model: 'configured-model', maxTokens: 2048, reasoningEffort: 'high' },
  } } })
  api.saveConfig.mockResolvedValue({ data: {} })
  const host = document.createElement('div'); document.body.append(host)
  const app = createApp(DshSettings); app.mount(host); unmount = () => app.unmount()
  await flush()
  for (const [label, value] of [['推理档位', 'high'], ['会话模式', 'resume']]) {
    const select = [...host.querySelectorAll('label')].find(item => item.textContent?.startsWith(label))!.querySelector('select')!
    select.value = value; select.dispatchEvent(new Event('change', { bubbles: true }))
  }
  await nextTick()
  ;[...host.querySelectorAll('button')].find(item => item.textContent === '保存配置')!.click()
  await flush()
  expect(api.saveConfig).toHaveBeenCalledWith(expect.objectContaining({ 'dsh.reasoning_effort': 'high', 'dsh.session_mode': 'resume' }))
  expect(host.textContent).toContain('SDK 协议：0.0.1')
  expect(host.textContent).toContain('configured-model')
  expect(host.textContent).toContain('2048')
})
