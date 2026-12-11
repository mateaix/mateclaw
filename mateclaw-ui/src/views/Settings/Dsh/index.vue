<template>
  <div class="settings-section dsh-page">
    <div class="section-header">
      <div>
        <div class="mc-page-kicker">运行时管理</div>
        <h2 class="section-title">DeepSeek Harness</h2>
        <p class="section-desc">使用 SDK profile 接入。分别检查文件、SDK 握手与真实模型任务，选择可信版本安装或升级。</p>
      </div>
      <span class="state-pill" :class="`state-${state.toLowerCase()}`">{{ stateLabel }}</span>
    </div>

    <div class="dsh-steps mc-surface-card">
      <div v-for="step in steps" :key="step.id" class="dsh-step" :class="{ done: step.done, active: step.active }">
        <span class="step-index">{{ step.done ? '✓' : step.id }}</span>
        <div><strong>{{ step.title }}</strong><small>{{ step.description }}</small></div>
      </div>
    </div>

    <div v-if="error" class="settings-card error-card">{{ error }}<button v-if="runtimeRefreshFailed" class="btn-secondary" :disabled="busy" @click="retryRuntimeRefresh">重试刷新运行时状态</button></div>
    <div v-if="loading" class="settings-card loading-card">正在读取 DSH 运行时状态...</div>

    <template v-else>
      <div class="settings-card">
        <div class="card-heading"><div><h3>运行时配置</h3><p>托管配置优先于 application.yml 和旧环境变量。</p></div><div class="card-heading-actions"><span v-if="status.config?.apiKeyConfigured" class="configured-badge">API Key 已配置</span><button class="btn-secondary" @click="advanced = !advanced" :aria-expanded="advanced">{{ advanced ? '收起高级配置' : '高级配置' }}</button></div></div>
        <p class="muted-note config-hint">留空的连接参数可继承已有 Provider 配置；API Key 留空保持当前值。</p><div class="form-grid">
          <label v-if="advanced"><span>可执行文件</span><input :disabled="runtimeLocked" v-model="form.executable_path" placeholder="/absolute/path/to/dsh" /></label>
          <label v-if="advanced"><span>SDK Profile</span><input :disabled="runtimeLocked" v-model="form.profile" readonly /></label>
          <label v-if="advanced"><span>独立数据根目录</span><input :disabled="runtimeLocked" v-model="form.home_root" placeholder="留空使用托管目录" /></label>
          <label v-if="advanced"><span>可选 Patch 绝对路径（JSON 数组）</span><input :disabled="runtimeLocked" v-model="form.patch_paths" placeholder='["/path/to/patch.yml"]' /></label>
          <label v-if="form.cordis_config_path"><span>旧 Cordis 配置（迁移时清空，不会自动转为 Patch）</span><input :disabled="runtimeLocked" v-model="form.cordis_config_path" /></label>
          <label v-if="advanced"><span>工作目录</span><input :disabled="runtimeLocked" v-model="form.working_directory" placeholder="/path/to/workspace" /></label>
          <label><span>DeepSeek Base URL</span><input :disabled="runtimeLocked" v-model="form.base_url" placeholder="https://api.deepseek.com/anthropic" /></label>
          <label><span>模型</span><input :disabled="runtimeLocked" v-model="form.model_name" placeholder="deepseek-v4-flash" /></label>
          <label><span>推理档位</span><select :disabled="runtimeLocked" v-model="form.reasoning_effort"><option value="inherit">继承当前会话设置 / 运行时默认</option><option value="off">关闭（需模型支持）</option><option value="low">低</option><option value="medium">中</option><option value="high">高</option><option value="max">最高（需模型支持）</option></select></label>
          <label><span>会话模式</span><select :disabled="runtimeLocked" v-model="form.session_mode"><option value="fresh">兼容模式 · 每轮新会话</option><option value="resume">恢复模式 · 保留原生上下文</option></select></label>
          <label><span>API Key</span><input :disabled="runtimeLocked" v-model="form.api_key" type="password" autocomplete="new-password" placeholder="留空表示保持当前值" /></label>
        </div>
        <p class="muted-note">推理档位优先使用聊天中选择的档位；继承时由运行时决定。恢复模式在下次提问时连接同一会话，不会自动重发中断的消息；失败时请查看提示或切回兼容模式。配置修订或升级回滚后需在兼容模式运行一轮再开启恢复，避免沿用过期上下文。兼容模式运行过的会话再次开启恢复时，将创建新的原生会话。</p>
        <p v-if="dirty" class="muted-note">有未保存的修改，请先保存，再安装、添加版本、回滚、检测或启用。</p><div class="actions"><button class="btn-secondary" :disabled="busy || runtimeLocked" @click="save">保存配置</button><button class="btn-primary" :disabled="busy || runtimeLocked" @click="saveAndTest">保存并检测</button><button class="btn-secondary" :disabled="busy || runtimeLocked || dirty" @click="verify">验证配置</button></div>
      </div>

      <div class="settings-card install-card">
        <div class="card-heading"><div><h3>版本升级与连接</h3><p>版本元数据由服务端从官方 npm 获取；添加版本后仍需安装并完成本机验证。升级会排空活动任务，在副本中验证后切换，并保留旧数据。</p></div></div>
        <div class="actions"><button class="btn-secondary" :disabled="catalogBusy || refresh.refreshing || catalogUnsupported" @click="refreshCatalog">刷新版本清单</button></div>
        <p v-if="catalogUnsupported" class="muted-note" role="status">当前服务端不支持后台刷新，保留已有版本清单</p>
        <p v-else class="muted-note" role="status">{{ refresh.refreshing ? '正在后台刷新版本清单' : refresh.stale ? '清单已过期，保留上次可用版本' : '版本清单可用' }} · 上次成功：{{ refresh.lastSuccessAt || '尚无记录' }}<span v-if="refresh.errorCode || catalogError"> · 刷新失败，请检查官方 npm 连接后重试；现有版本仍保留。</span></p>
        <div v-if="policyAvailable" class="policy-panel">
          <div class="policy-heading"><h4>版本管理策略</h4><label class="refresh-toggle"><input :disabled="policyBusy" v-model="policy.refreshEnabled" type="checkbox" /><span>后台自动刷新</span></label></div>
          <div class="form-grid policy-grid">
          <label><span>刷新间隔（分钟，5–1440）</span><input :disabled="policyBusy" v-model.number="policy.refreshIntervalMinutes" type="number" min="5" max="1440" /></label>
          <label><span>检测并发数（1–4）</span><input :disabled="policyBusy" v-model.number="policy.checkConcurrency" type="number" min="1" max="4" /></label>
          </div>
          <div class="policy-footer"><span class="muted-note">定期更新可安装版本，不会自动升级运行时。</span><button class="btn-secondary" :disabled="policyBusy" @click="savePolicy">保存管理策略</button></div>
        </div><p v-if="policyMessage" class="muted-note">{{ policyMessage }}</p>
        <div class="version-panel"><h4>选择安装版本</h4>
        <label class="version-field">目标版本 <select v-model="targetVersion" :disabled="busy || runtimeLocked"><option v-for="release in status.catalog || []" :key="release.version" :value="release.version">{{ release.version }} · {{ release.channel === 'alpha' ? '实验预览' : release.version.includes('-') ? '预发布' : '正式版' }}</option></select></label>
        <div class="version-add"><label for="dsh-exact-version">添加其他版本</label><div class="actions version-actions"><input id="dsh-exact-version" v-model="exactVersion" aria-label="添加精确版本" placeholder="精确版本，例如 0.2.3-alpha.4" /><button class="btn-secondary" :disabled="busy || runtimeLocked || dirty || !exactVersion.trim()" @click="addVersion">添加版本</button></div></div><p v-if="selectedRelease" class="muted-note">Node.js：{{ selectedRelease.nodeRange || '由服务端检测' }} · {{ selectedRelease.version === status.recommendedVersion ? '推荐版本' : '显式选择版本' }} · 来源：{{ selectedRelease.source || '服务端可信清单' }}</p><p class="muted-note">当前版本：{{ status.activeVersion || '未知 / 外部安装' }}。候选版本需完成本机检测，不代表已通过所有平台验证。</p>
        <div class="actions install-actions">
          <button class="btn-secondary" :disabled="busy || runtimeLocked || dirty || !targetVersion" @click="diagnose">安装前诊断</button>
          <button class="btn-primary" :disabled="busy || runtimeLocked || dirty || !targetVersion" @click="install">安装 / 升级所选版本</button>
        </div></div>
        <div class="connection-panel"><h4>连接检测与启用</h4><p class="muted-note">先验证 SDK 握手，再测试真实模型；模型测试会调用已配置的模型。</p><div class="connection-actions"><div class="actions">
          <button class="btn-secondary" :disabled="busy || runtimeLocked || dirty || !status.installed" @click="testConnection">测试 SDK 握手</button>
          <button class="btn-secondary" :disabled="busy || runtimeLocked || dirty || !status.installed" @click="testTask">测试真实模型</button>
          </div><div class="actions runtime-actions"><button v-if="status.enabled" class="btn-danger" :disabled="busy || runtimeLocked" @click="disable">停用</button>
          <button v-else class="btn-primary" :disabled="busy || dirty || !canEnable" @click="enable">启用 DSH</button>
        </div>
        </div></div>
        <p class="muted-note">安装前会检测本机平台、Node.js 与版本完整性。</p>
        <div v-if="diagnostics" class="muted-note" role="status">
          <strong>安装前诊断 · {{ diagnostics.targetVersion }} · {{ diagnostics.ready ? '可安装' : '请先修复或确认以下问题' }}</strong>
          <p>检查时间：{{ diagnostics.checkedAt || '未知' }}</p>
          <div v-for="check in diagnostics.checks" :key="check.id"><strong>{{ diagnosticName(check.id) }}：{{ diagnosticStatus(check.status) }}</strong><p v-if="check.actual">当前：{{ check.actual }}</p><p v-if="check.required">要求：{{ check.required }}</p><p>{{ diagnosticGuidance(check) }}</p></div>
        </div>
        <p v-if="diagnosticsLegacy" class="muted-note">当前服务端不支持安装前诊断；安装时将使用旧版检查。</p>
        <div v-if="operation.id" class="muted-note" role="status">
          <strong>{{ phaseLabel(operation.state) }}</strong><span v-if="operation.installStage"> · {{ installStageLabel(operation.installStage) }}</span><span v-if="operation.installStageUpdatedAt || operation.updatedAt"> · 更新时间：{{ operation.installStageUpdatedAt || operation.updatedAt }}</span> · {{ operationMessage(operation) }}
          <p v-if="operation.blockedAt">阻塞开始：{{ operation.blockedAt }} · 解除：{{ operation.unblockedAt || '尚未解除' }}<span v-if="operation.blockedDurationMs != null"> · 实际阻塞 {{ operation.blockedDurationMs }} ms</span></p>
          <p v-if="operation.precheckStatus">预检查：{{ operation.precheckStatus }} · {{ operation.precheckCheckedAt || '尚未完成' }} · 检测并发：{{ operation.checkConcurrency || 1 }}</p>
          <p v-if="operation.cleanupPending && operation.cleanupPending !== 'false'">等待清理完成；运行时写入保持锁定。</p>
          <p v-if="operation.homesChecked">已检查 {{ operation.homesChecked }} 个数据目录 · SDK {{ operation.handshakeStatus }} · 模型 {{ operation.taskStatus }}</p>
          <button v-if="canRollback(operation)" class="btn-secondary" :disabled="busy || runtimeLocked || dirty" @click="rollback(operation.id)">回滚版本和数据</button>
        </div>
        <div v-if="history.length" class="muted-note"><h4>操作历史</h4><div v-for="item in history" :key="item.id"><button class="btn-secondary" :disabled="runtimeLocked" @click="selectOperation(item)">{{ item.targetVersion || item.kind || '版本操作' }} · {{ phaseLabel(item.state) }} · {{ item.createdAt }}</button><button v-if="canRollback(item)" class="btn-secondary" :disabled="busy || runtimeLocked || dirty" @click="rollback(item.id)">回滚此版本和数据</button></div></div>
        <p class="muted-note">回滚会恢复所选旧版本的运行时配置和 DSH 数据快照，保留新版本数据供核对；不会撤销工具写入工作目录的文件，也不会删除 MateClaw 聊天记录。</p>
        <p class="muted-note">DSH 自带工具由其 profile 管理，不提供 MateClaw 宿主审批；启用成员文件隔离时禁止运行。</p>
      </div>

      <div class="settings-card diagnostics-card">
        <div class="card-heading"><div><h3>检测结果</h3><p>敏感信息只显示是否已配置。</p></div></div>
        <p v-if="status.handshake?.compatibility" class="muted-note" role="status">SDK 协议：{{ status.handshake.compatibility.protocolVersion }} · {{ status.handshake.compatibility.status === 'COMPATIBLE' ? '基础协议兼容（恢复能力在使用时验证）' : '旧版协议未验证，请使用兼容模式' }}。握手通过不等于真实模型任务通过。</p>
        <p v-if="status.handshake?.effectiveParameters" class="muted-note">检测模型：{{ status.handshake.effectiveParameters.model }} · 输出上限：{{ status.handshake.effectiveParameters.maxTokens }} · 推理档位：{{ status.handshake.effectiveParameters.reasoningEffort || '运行时默认' }}</p>
        <dl><div><dt>文件检查</dt><dd>{{ checkLabel(status.fileCheck) }}</dd></div><div><dt>SDK 握手</dt><dd>{{ checkLabel(status.handshake) }}</dd></div><div><dt>模型任务</dt><dd>{{ checkLabel(status.taskCheck) }}</dd></div><div><dt>状态</dt><dd>{{ stateLabel }}</dd></div><div><dt>可执行文件</dt><dd>{{ status.config?.executablePath || '未配置' }}</dd></div><div><dt>工作目录</dt><dd>{{ status.config?.workingDirectory || '未配置' }}</dd></div><div><dt>API Key</dt><dd>{{ status.config?.apiKeyConfigured ? '已配置' : '未配置' }}</dd></div></dl>
      </div>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, reactive, ref, watch } from 'vue'
import { dshApi } from '@/api'
import { mcToast } from '@/composables/useMcToast'
import {
  createEmptyDshConfigForm,
  formToManagedConfig,
  managedConfigToForm,
} from './configMapping'

const loading = ref(true)
const busy = ref(false)
const error = ref('')
interface Check { success?: boolean; message?: string; compatibility?: { status?: string; protocolVersion?: string; sessionResume?: string }; effectiveParameters?: { model?: string; maxTokens?: number; reasoningEffort?: string } }
interface Release { version: string; channel?: string; nodeRange?: string; source?: string }
interface DshStatus { state?: string; readiness?: string; installed: boolean; enabled: boolean; config: { apiKeyConfigured?: boolean; executablePath?: string; workingDirectory?: string }; managed?: Record<string, string>; configRevision?: string; activeVersion?: string; activeGeneration?: string; recommendedVersion?: string; catalog?: Release[]; fileCheck?: Check; handshake?: Check; taskCheck?: Check; artifactManifestConfigured?: boolean }
type Operation = Record<string, any>
const status = reactive<DshStatus>({ state: 'NOT_INSTALLED', installed: false, enabled: false, config: {}, artifactManifestConfigured: false })
const form = reactive(createEmptyDshConfigForm())
const targetVersion = ref('')
interface DiagnosticCheck { id: string; status: string; code?: string; actual?: string; required?: string; message?: string; remediation?: string }
interface Diagnostics { targetVersion: string; checkedAt?: string; ready: boolean; checks: DiagnosticCheck[] }
const diagnostics = ref<Diagnostics>()
const diagnosticsLegacy = ref(false)
let diagnosticRequest = 0
watch(targetVersion, () => { diagnosticRequest++; diagnostics.value = undefined; diagnosticsLegacy.value = false }, { flush: 'sync' })
const exactVersion = ref('')
const advanced = ref(false)
const baseline = ref(JSON.stringify(form))
const dirty = computed(() => JSON.stringify(form) !== baseline.value)
const history = ref<Operation[]>([])
const selectedRelease = computed(() => status.catalog?.find(item => item.version === targetVersion.value))
const operation = reactive<Operation>({})
const operationStarting = ref(false)
const runtimeRefreshing = ref(false)
const runtimeRefreshFailed = ref(false)
const runtimeLocked = computed(() => operationStarting.value || runtimeRefreshing.value || upgrading.value)
const upgrading = computed(() => !!operation.cleanupPending && operation.cleanupPending !== 'false' || !!operation.id && !['COMPLETED', 'FAILED', 'INTERRUPTED'].includes(operation.state || ''))
let pollTimer: ReturnType<typeof setTimeout> | undefined
let disposed = false
function checkLabel(check?: Check) { return typeof check?.success !== 'boolean' ? '尚未检测' : check.success ? '通过' : '未通过' }
const state = computed(() => {
  const reported = status.readiness || status.state || 'NOT_INSTALLED'
  return reported === 'READY' && status.handshake?.success !== true ? 'INSTALLED_UNCHECKED' : reported
})
const stateLabel = computed(() => ({ MIGRATION_REQUIRED: '需要迁移旧配置', UNVERIFIED_VERSION: '版本待验证', NOT_INSTALLED: '未安装', INSTALLING: '安装中', INSTALLED_UNCONFIGURED: '已安装待验证', CONFIG_INVALID: '配置不完整', CHECKING: '检测中', CHECK_FAILED: '检测失败', INSTALLED_UNCHECKED: '已安装待验证', SDK_CONNECTED: 'SDK 已连接，模型任务待检测', MODEL_VERIFIED: '模型任务已验证', READY: '已就绪', ENABLED: '已启用' } as Record<string, string>)[state.value] || state.value)
const canEnable = computed(() => status.installed && status.handshake?.success === true && !['CONFIG_INVALID', 'MIGRATION_REQUIRED'].includes(state.value) && !runtimeLocked.value)
const steps = computed(() => [
  { id: 1, title: '安装', description: status.installed ? '运行时已发现' : '安装固定 SDK 版本', done: status.installed, active: !status.installed },
  { id: 2, title: '配置', description: status.config?.workingDirectory ? '连接参数已解析' : '填写运行目录，可复用已有 Provider Key', done: !!status.config?.workingDirectory && state.value !== 'CONFIG_INVALID', active: status.installed && state.value === 'CONFIG_INVALID' },
  { id: 3, title: '验证', description: canEnable.value ? 'SDK 握手已通过' : '完成 SDK 握手测试', done: canEnable.value, active: false },
  { id: 4, title: '启用', description: status.enabled ? 'DSH 已接管运行时' : '启用后新任务使用托管配置', done: status.enabled, active: canEnable.value && !status.enabled },
])

function applyResponse(response: { data?: DshStatus } | DshStatus) {
  const data = ('data' in response ? response.data : response) as DshStatus
  const generationChanged = !!data.activeGeneration && data.activeGeneration !== status.activeGeneration
  Object.assign(status, data)
  if (generationChanged && data.managed && dirty.value) {
    const incoming = managedConfigToForm(data.managed)
    const previous = JSON.parse(baseline.value) as typeof form
    for (const field of ['executable_path', 'home_root', 'profile', 'patch_paths', 'cordis_config_path'] as const) {
      form[field] = incoming[field]
      previous[field] = incoming[field]
    }
    baseline.value = JSON.stringify(previous)
  }
  const versions: string[] = (data?.catalog || []).map((release: { version: string }) => release.version)
  if (!versions.includes(targetVersion.value)) {
    targetVersion.value = data.activeVersion && versions.includes(data.activeVersion) ? data.activeVersion : data.recommendedVersion && versions.includes(data.recommendedVersion) ? data.recommendedVersion : versions[0] || ''
  }
  if (data.managed && !dirty.value) {
    Object.assign(form, managedConfigToForm(data.managed))
    baseline.value = JSON.stringify(form)
    try { formToManagedConfig(form) } catch { advanced.value = true }
  }
}

const refresh = reactive<{ refreshing?: boolean; stale?: boolean; lastSuccessAt?: string; errorCode?: string }>({})
const catalogBusy = ref(false)
const catalogError = ref(false)
const catalogUnsupported = ref(false)
let catalogRequest = 0
let catalogTimer: ReturnType<typeof setTimeout> | undefined
const policy = reactive({ refreshEnabled: true, refreshIntervalMinutes: 60, checkConcurrency: 2 })
const policyAvailable = ref(false)
const policyBusy = ref(false)
const policyMessage = ref('')
async function loadPolicy() {
  try { if (!dshApi.policy) return; const response = await dshApi.policy(); if (!disposed && response) { Object.assign(policy, response.data ?? response); policyAvailable.value = true } } catch { /* Optional on older servers. */ }
}
async function savePolicy() {
  if (policyBusy.value) return
  if (!Number.isInteger(policy.refreshIntervalMinutes) || policy.refreshIntervalMinutes < 5 || policy.refreshIntervalMinutes > 1440 || !Number.isInteger(policy.checkConcurrency) || policy.checkConcurrency < 1 || policy.checkConcurrency > 4) { policyMessage.value = '请填写有效的刷新间隔和检测并发数。'; return }
  policyBusy.value = true
  try { await dshApi.savePolicy({ ...policy }); if (!disposed) policyMessage.value = '管理策略已保存' } catch { if (!disposed) policyMessage.value = '保存管理策略失败，请重试。' } finally { policyBusy.value = false }
}
async function loadCatalog() {
  const request = ++catalogRequest
  if (catalogTimer) clearTimeout(catalogTimer)
  try {
    if (!dshApi.catalog) return
    const response = await dshApi.catalog(); if (disposed || request !== catalogRequest || !response) return
    const data = response.data ?? response
    if (Array.isArray(data.catalog)) {
      const selected = status.catalog?.find(item => item.version === targetVersion.value)
      status.catalog = data.catalog.slice()
      if (selected && !status.catalog!.some(item => item.version === selected.version)) status.catalog!.push(selected)
    }
    if (data.recommendedVersion) status.recommendedVersion = data.recommendedVersion
    Object.assign(refresh, data.refresh || {})
    catalogError.value = false
    if (catalogTimer) clearTimeout(catalogTimer)
    if (refresh.refreshing) catalogTimer = setTimeout(loadCatalog, 2000)
  } catch { if (!disposed && request === catalogRequest) { catalogError.value = true; if (refresh.refreshing) catalogTimer = setTimeout(loadCatalog, 5000) } }
}
async function refreshCatalog() {
  if (catalogBusy.value || disposed) return
  catalogBusy.value = true
  try { const response = await dshApi.refreshCatalog(); if (disposed) return; Object.assign(refresh, response?.data ?? response ?? {}); await loadCatalog() } catch (e: any) { if (!disposed) { if ([404, 405].includes(e?.response?.status)) { catalogUnsupported.value = true; catalogError.value = false } else catalogError.value = true } } finally { catalogBusy.value = false }
}

async function load() { if (!status.managed) loading.value = true; error.value = ''; try { const response = await dshApi.status(); if (disposed) return false; applyResponse(response); return true } catch (e: any) { error.value = e?.message || '读取 DSH 状态失败'; return false } finally { loading.value = false } }
async function run(action: () => Promise<any>, message: string) {
  if (busy.value || disposed || runtimeLocked.value) return
  busy.value = true; error.value = ''
  try {
    const response: any = await action()
    const data = response?.data ?? response
    if (data?.success === false) throw new Error(data.message || '检测未通过')
    await load()
    mcToast.success(message)
  } catch (e: any) {
    // A failed recheck must invalidate the previously displayed health evidence.
    status.handshake = {}; status.taskCheck = {}
    await load()
    error.value = e?.message || '操作失败'
    mcToast.error(error.value)
  } finally { busy.value = false }
}
async function persistDraft() {
  const saved = JSON.stringify(form)
  const result = await dshApi.saveConfig(formToManagedConfig(form))
  const savedForm = JSON.parse(saved) as typeof form
  savedForm.api_key = ''
  baseline.value = JSON.stringify(savedForm)
  if (JSON.stringify(form) === saved) form.api_key = ''
  return result
}
function save() { return run(persistDraft, 'DSH 配置已保存') }
function saveAndTest() { return run(async () => { await persistDraft(); const response = await dshApi.testConnection(); return response }, 'DSH 配置已保存并完成 SDK 检测') }
function addVersion() { if (dirty.value || runtimeLocked.value) return; return run(async () => { const version = exactVersion.value.trim(); const response = await dshApi.addVersion(version); targetVersion.value = version; exactVersion.value = ''; return response }, '版本已添加') }
function phaseLabel(phase?: string) { return ({PRECHECKING:'安装前候选检测（仍可接收任务）', CLEANUP_PENDING:'等待检测进程清理，运行时仍锁定', COMPLETED:'已完成', FAILED:'失败，请检查原因后重试', INTERRUPTED:'已中断，可重试', QUEUED:'等待执行', PREPARING:'准备候选版本', SNAPSHOTTING:'备份运行时数据', CHECKING:'检测 SDK 与模型', ACTIVATING:'激活候选版本', DRAINING:'等待活动任务结束', INSTALLING:'安装候选版本', VALIDATING:'验证候选版本', SWITCHING:'切换版本', ROLLING_BACK:'恢复旧版本'} as Record<string,string>)[phase || ''] || phase || '等待状态' }
function installStageLabel(stage: string) { return ({ DIAGNOSING: '诊断安装环境', RESOLVING: '解析可信版本', INSTALLING: '安装依赖', VERIFYING: '验证安装结果' } as Record<string,string>)[stage] || '安装阶段未知' }
function diagnosticStatus(value: string) { return ({ PASS:'通过', FAIL:'未通过', WARN:'警告', UNKNOWN:'未知，尚未确认' } as Record<string,string>)[value] || '未知，尚未确认' }
function diagnosticName(id: string) { return ({ platform:'本机平台', node:'Node.js', npm:'npm', storage:'安装存储空间', writable:'安装目录权限', disk:'磁盘空间' } as Record<string,string>)[id] || id }
const integrityGuidance = '请保留当前运行时，联系管理员核对官方版本元数据与候选版本锁定文件，确认候选包和可执行文件的完整性后再重试。'
const installGuidance: Record<string,string> = {
  'dsh.catalog_integrity_mismatch': integrityGuidance,
  'dsh.frozen_lock_changed': integrityGuidance,
  'dsh.package_integrity_mismatch': integrityGuidance,
  'dsh.package_version_mismatch': integrityGuidance,
  'dsh.executable_missing': integrityGuidance,
  'dsh.executable_unavailable': integrityGuidance,
  'dsh.node_timeout': '检测 Node.js 超时，请检查服务进程可运行 node --version，确认 PATH 和进程权限后重新诊断。',
  'dsh.npm_timeout': '检测 npm 超时，请检查服务进程可运行 npm --version，确认 PATH 和进程权限后重新诊断。',
  'dsh.npm_range_unsupported': '无法确认 npm 版本范围，请安装 npm 11.16.0 或更新版本后重新诊断。',
  'dsh.install_root_unverified': '无法确认安装目录权限，请检查运行服务用户的目录访问权限后重新诊断。',
  'dsh.disk_space_unverified': '无法确认可用磁盘空间，请检查安装目录所在磁盘的剩余空间和访问权限后重新诊断。',
  'dsh.node_range_unsupported': '适配器无法解析此 Node.js 版本范围，请选择使用受支持版本范围的可信版本，或联系管理员更新适配器后重新诊断。',
  'dsh.unsupported_platform': '当前平台不受支持，请使用受支持的平台安装。',
  'dsh.install_script_policy_required': '此版本需要尚未审核的依赖安装脚本，请联系管理员审核脚本策略或选择其他可信版本。',
  'dsh.official_registry_unavailable': '无法获取官方 npm 版本，请检查精确版本号、网络和代理配置后重试。',
  'dsh.node_missing': '请安装 Node.js，并确保服务进程的 PATH 可找到 node，然后重启服务并重新诊断。',
  'dsh.npm_missing': '请安装 npm，并确保服务进程的 PATH 可找到 npm，然后重启服务并重新诊断。',
  'dsh.node_version_unverified': '无法确认 Node.js 版本，请检查服务进程可运行 node --version，并重新诊断。',
  'dsh.npm_version_unverified': '无法确认 npm 版本，请检查服务进程可运行 npm --version，并重新诊断。',
  'dsh.node_version_unsupported': '请安装满足所选版本要求的 Node.js，重启服务后重新诊断。',
  'dsh.npm_version_unsupported': '请升级 npm 至 11.16.0 或更新版本，以支持依赖脚本策略，重启服务后重新诊断。',
  'dsh.platform_unsupported': '当前平台不受支持，请使用受支持的平台安装。',
  'dsh.install_root_unwritable': '安装目录不可写，请为运行 MateClaw 的用户配置可写目录并重新诊断。',
  'dsh.disk_space_low': '可用空间低于安装预留空间估算，请核对实际安装需求，必要时清理磁盘或更换安装目录后重新诊断。',
  'dsh.install_timeout': '安装超时，请检查官方 npm 网络连接和代理设置后重试。',
  'dsh.registry_untrusted': '软件源不可信，请使用官方 npm 软件源后重试。',
  'dsh.install_scripts_forbidden': '安装脚本策略不允许此版本，请选择符合策略的可信版本。',
  'dsh.integrity_mismatch': integrityGuidance,
  'dsh.candidate_file_check_failed': '候选版本文件检查失败，请重新安装可信版本。',
  'dsh.candidate_handshake_failed': '候选版本 SDK 握手失败，请检查 SDK profile 和连接配置后重试。',
}
function diagnosticGuidance(check: DiagnosticCheck) { return installGuidance[check.code || ''] || (check.status === 'PASS' ? '检查通过。' : '此项尚未确认，请核对当前值与要求，修复后重新诊断。') }
function operationMessage(item: Operation) {
  const guidance = ({
    'dsh.install_failed': '安装失败，请检查 Node.js / npm 是否满足要求，以及官方 npm 网络连接，然后重试。',
    'dsh.candidate_model_check_failed': '候选版本模型检测未通过，请检查模型名称、API Key 和 Base URL 后重试。',
    'dsh.stale_configuration': '配置已发生变化，请刷新状态后重试。未保存的修改会保留。',
    'dsh.drain_timeout': '等待活动任务结束超时，请等待任务完成后重试。',
  } as Record<string, string>)[item.errorCode || '']
  return installGuidance[item.errorCode || ''] || guidance || (item.errorCode ? '操作未完成，请重新诊断并核对配置后重试。' : item.message) || ''
}
function canRollback(item: Operation) { return item.rollbackAvailable === 'true' || (item.rollbackAvailable == null && item.state === 'COMPLETED' && !!item.previousGeneration) }
async function loadHistory() { if (!dshApi.history) return; const response = await dshApi.history(); if (!disposed) history.value = response.data || [] }
async function selectOperation(item: Operation) { if (runtimeLocked.value) return; if (pollTimer) clearTimeout(pollTimer); Object.keys(operation).forEach(key => delete operation[key]); Object.assign(operation, item); await pollOperation() }
function verify() { return run(dshApi.verify, 'DSH 配置验证完成') }
async function checkBeforeInstall(version: string) {
  const request = ++diagnosticRequest
  diagnostics.value = undefined; diagnosticsLegacy.value = false
  try {
    if (!dshApi.diagnostics) { diagnosticsLegacy.value = true; return true }
    const response = await dshApi.diagnostics({ targetVersion: version })
    if (disposed || request !== diagnosticRequest || targetVersion.value !== version) return false
    const result = response?.data ?? response
    if (result?.targetVersion !== version || typeof result.ready !== 'boolean' || !Array.isArray(result.checks)) throw new Error('invalid diagnostics')
    diagnostics.value = result
    return result.ready === true
  } catch (e: any) {
    if (disposed || request !== diagnosticRequest || targetVersion.value !== version) return false
    if ([404, 405].includes(e?.response?.status)) { diagnosticsLegacy.value = true; return true }
    error.value = '安装前诊断失败，请检查服务端连接后重试。'
    return false
  }
}
async function diagnose() {
  if (busy.value || disposed || dirty.value || runtimeLocked.value || !targetVersion.value) return
  busy.value = true; error.value = ''
  try { await checkBeforeInstall(targetVersion.value) } finally { busy.value = false }
}
async function install() {
  const version = targetVersion.value
  if (!version) return
  return startOperation(async () => {
    if (!await checkBeforeInstall(version) || disposed || targetVersion.value !== version || dirty.value) return undefined
    return dshApi.install({ targetVersion: version, expectedRevision: status.configRevision || '', idempotencyKey: crypto.randomUUID() })
  })
}
async function rollback(id: string) {
  if (dirty.value || busy.value || runtimeLocked.value) return
  if (!window.confirm('恢复所选旧版本的运行时配置和 DSH 数据快照？升级后的内部会话状态不会合并回旧版本；工作目录文件保持现状，新数据将保留。')) return
  return startOperation(() => dshApi.rollback(id, { expectedRevision: status.configRevision || '', idempotencyKey: crypto.randomUUID() }))
}
async function startOperation(action: () => Promise<any>) {
  if (busy.value || disposed || dirty.value || runtimeLocked.value) return
  operationStarting.value = true
  busy.value = true; error.value = ''
  try {
    const response: any = await action()
    if (disposed || !response) return
    Object.keys(operation).forEach(key => delete operation[key])
    Object.assign(operation, response?.data ?? response)
    try { await loadHistory() } catch { /* Polling remains available on older servers. */ }
    await pollOperation()
  } catch (e: any) { error.value = e?.message || '升级操作失败' }
  finally { operationStarting.value = false; busy.value = false }
}
async function pollOperation() {
  if (disposed || !operation.id) return
  const id = operation.id
  try {
    const response = await dshApi.upgradeStatus(id)
    if (disposed || operation.id !== id) return
    const next = response?.data ?? response
    if (['COMPLETED', 'FAILED', 'INTERRUPTED'].includes(next.state || '')) runtimeRefreshing.value = true
    Object.assign(operation, next)
    if (upgrading.value) pollTimer = setTimeout(pollOperation, 2000)
    else { await refreshRuntimeStatus() }
  } catch (e: any) { if (disposed || operation.id !== id) return; error.value = e?.message || '读取升级状态失败'; pollTimer = setTimeout(pollOperation, 5000) }
}
async function refreshRuntimeStatus() {
  runtimeRefreshing.value = true
  const refreshed = await load()
  if (disposed) return
  runtimeRefreshFailed.value = !refreshed
  if (!refreshed) {
    error.value = `${error.value || '读取状态失败'}。运行时切换后的配置尚未确认，保存已锁定，请重试刷新。`
    return
  }
  runtimeRefreshing.value = false
  try { await loadHistory() } catch { /* History is optional for legacy servers. */ }
  if (operation.state !== 'COMPLETED') error.value = operationMessage(operation) || '升级未完成'
}
async function retryRuntimeRefresh() {
  if (busy.value || disposed) return
  busy.value = true
  try { await refreshRuntimeStatus() } finally { busy.value = false }
}
function testConnection() { return run(async () => { const response: any = await dshApi.testConnection(); const data = response?.data ?? response; if (data?.success === false) throw new Error(data.message || 'DSH SDK 握手失败'); return response }, 'DSH SDK 握手通过') }
function testTask() { return run(dshApi.testTask, 'DSH 模型任务通过') }
function enable() { return run(dshApi.enable, 'DSH 已启用') }
function disable() { return run(dshApi.disable, 'DSH 已停用') }
onMounted(async () => { await load(); await Promise.all([loadCatalog(), loadPolicy()]); try { await loadHistory(); const item = history.value.find(item => !['COMPLETED', 'FAILED', 'INTERRUPTED'].includes(item.state || '')) || history.value[0]; if (item && !disposed) await selectOperation(item) } catch { /* Older servers may not expose operation history. */ } })
onUnmounted(() => { disposed = true; if (catalogTimer) clearTimeout(catalogTimer); if (pollTimer) clearTimeout(pollTimer) })
</script>

<style scoped>
.dsh-page {
  --dsh-action-bg: var(--mc-primary-hover);
  width: 100%;
  min-width: 0;
  color-scheme: light;
}
html.dark .dsh-page {
  --dsh-action-bg: var(--mc-primary);
  color-scheme: dark;
}
.section-header { display: flex; justify-content: space-between; align-items: flex-start; gap: 20px; margin-bottom: 18px; }
.section-header > div { min-width: 0; flex: 1; }
.state-pill { flex: 0 0 auto; white-space: nowrap; align-self: flex-start; }
.section-title { margin: 3px 0 6px; font-size: 24px; color: var(--mc-text-primary); }
.section-desc, .card-heading p { margin: 0; color: var(--mc-text-secondary); font-size: 13px; line-height: 1.6; }
.state-pill, .configured-badge {
  display: inline-flex; border: 1px solid var(--mc-border); border-radius: 999px;
  padding: 6px 10px; color: var(--mc-text-secondary); font-size: 12px;
  background: var(--mc-bg-muted); max-width: 100%; overflow-wrap: anywhere;
}
.state-enabled, .configured-badge {
  color: var(--mc-success);
  border-color: color-mix(in srgb, var(--mc-success) 35%, var(--mc-border));
  background: color-mix(in srgb, var(--mc-success) 10%, var(--mc-bg-elevated));
}
.dsh-steps { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 10px; padding: 14px; margin-bottom: 14px; }
.dsh-step { display: flex; align-items: center; gap: 9px; padding: 10px; color: var(--mc-text-secondary); border-radius: 10px; min-width: 0; }
.dsh-step.active { background: var(--mc-primary-bg); color: var(--mc-text-primary); }
.dsh-step.done { color: var(--mc-success); }
.step-index { display: grid; place-items: center; width: 24px; height: 24px; border: 1px solid currentColor; border-radius: 50%; font-size: 11px; flex: 0 0 auto; }
.dsh-step strong, .dsh-step small { display: block; }
.dsh-step strong { font-size: 13px; }
.dsh-step small { margin-top: 3px; font-size: 11px; line-height: 1.5; }
.settings-card {
  padding: 22px; margin-bottom: 16px; border: 1px solid var(--mc-border);
  border-radius: 14px; background: var(--mc-bg-elevated); box-shadow: var(--mc-shadow-soft);
  min-width: 0;
}
.card-heading { display: flex; justify-content: space-between; gap: 16px; align-items: flex-start; margin-bottom: 18px; }
.card-heading > div { min-width: 0; }
.card-heading h3 { margin: 0 0 6px; font-size: 16px; color: var(--mc-text-primary); }
.card-heading-actions { display: flex; align-items: center; justify-content: flex-end; flex-wrap: wrap; gap: 10px; flex-shrink: 0; }
.form-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 18px 20px; }
.form-grid label, .version-field { display: flex; flex-direction: column; gap: 8px; min-width: 0; color: var(--mc-text-secondary); font-size: 13px; line-height: 1.5; }
.dsh-page input:not([type="checkbox"]), .dsh-page select {
  box-sizing: border-box; width: 100%; min-width: 0; min-height: 40px;
  padding: 9px 12px; border: 1px solid var(--mc-input-border); border-radius: 9px;
  background: var(--mc-input-bg); color: var(--mc-input-text); font: inherit; font-size: 13px;
  transition: border-color .15s ease, box-shadow .15s ease, background-color .15s ease;
}
.dsh-page input::placeholder { color: var(--mc-text-secondary); opacity: .75; }
.dsh-page input:not([type="checkbox"]):hover:not(:disabled):not(:focus), .dsh-page select:hover:not(:disabled):not(:focus) { border-color: var(--mc-border-strong); }
.dsh-page input:not([type="checkbox"]):focus, .dsh-page select:focus {
  outline: 2px solid color-mix(in srgb, var(--mc-primary) 45%, transparent);
  outline-offset: 2px; border-color: var(--mc-primary);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--mc-primary) 12%, transparent);
}
.dsh-page input[readonly] { background: var(--mc-bg-muted); color: var(--mc-text-secondary); }
.dsh-page input:disabled, .dsh-page select:disabled { background: var(--mc-bg-muted); color: var(--mc-text-secondary); cursor: not-allowed; }
.form-grid .checkbox-field { flex-direction: row; align-items: center; justify-content: space-between; align-self: end; min-height: 40px; }
.dsh-page input[type="checkbox"] { width: 18px; height: 18px; min-height: 0; margin: 0; flex: 0 0 18px; accent-color: var(--mc-primary); cursor: pointer; }
.dsh-page input[type="checkbox"]:focus-visible { outline: 2px solid var(--mc-primary); outline-offset: 3px; }
.policy-panel { margin-top: 20px; padding: 18px; background: var(--mc-bg-muted); border: 1px solid var(--mc-border-light); border-radius: 12px; }
.policy-heading { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 14px; margin-bottom: 18px; }
.policy-heading h4, .version-panel h4, .connection-panel h4 { margin: 0; font-size: 14px; font-weight: 600; color: var(--mc-text-primary); }
.refresh-toggle { display: inline-flex; align-items: center; gap: 9px; font-size: 13px; color: var(--mc-text-secondary); cursor: pointer; }
.policy-grid { margin: 0; }
.policy-footer { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 12px; margin-top: 18px; padding-top: 14px; border-top: 1px solid var(--mc-border); }
.policy-footer .muted-note { margin: 0; flex: 1 1 220px; }
.version-panel, .connection-panel { margin-top: 24px; padding-top: 22px; border-top: 1px solid var(--mc-border-light); }
.version-add { margin-top: 18px; }
.version-add > label { color: var(--mc-text-secondary); font-size: 13px; }
.version-add .version-actions { margin-top: 8px; }
.connection-actions { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 0 20px; }
.runtime-actions { margin-left: auto; }
.policy-grid > button { align-self: end; justify-self: start; }
.version-field { margin-top: 16px; }
.actions { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; margin-top: 20px; min-width: 0; }
.version-actions input { flex: 1 1 260px; }
.btn-primary, .btn-secondary, .btn-danger {
  border: 1px solid var(--mc-border); border-radius: 9px; padding: 9px 14px;
  min-height: 38px; font: inherit; font-size: 13px; line-height: 1.4;
  cursor: pointer; max-width: 100%; overflow-wrap: anywhere;
  transition: background-color .15s ease, border-color .15s ease;
}
.btn-primary { color: var(--mc-text-inverse); background: var(--dsh-action-bg); border-color: var(--dsh-action-bg); font-weight: 600; }
.btn-primary:hover:not(:disabled) { background: color-mix(in srgb, var(--dsh-action-bg) 90%, var(--mc-text-primary)); }
.btn-secondary { color: var(--mc-text-primary); background: var(--mc-bg-elevated); }
.btn-secondary:hover:not(:disabled) { background: var(--mc-bg-hover); border-color: var(--mc-border-strong); }
.btn-danger { color: var(--mc-danger); background: var(--mc-danger-bg); border-color: var(--mc-danger-border); }
.btn-danger:hover:not(:disabled) { border-color: var(--mc-danger); }
.btn-primary:focus-visible, .btn-secondary:focus-visible, .btn-danger:focus-visible { outline: 2px solid var(--mc-primary); outline-offset: 3px; }
.btn-primary:disabled, .btn-secondary:disabled, .btn-danger:disabled {
  color: var(--mc-text-tertiary); background: var(--mc-bg-muted);
  border-color: var(--mc-border-light); cursor: not-allowed;
}
.error-card { color: var(--mc-danger); background: var(--mc-danger-bg); border-color: var(--mc-danger-border); }
.loading-card { color: var(--mc-text-secondary); }
.muted-note { margin: 14px 0 0; color: var(--mc-text-secondary); font-size: 12px; line-height: 1.7; overflow-wrap: anywhere; }
.config-hint { margin: 0 0 20px; }
.muted-note > p { margin: 8px 0; }
dl { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 16px; margin: 0; }
dt { color: var(--mc-text-secondary); font-size: 12px; }
dd { margin: 4px 0 0; color: var(--mc-text-primary); font-size: 13px; overflow-wrap: anywhere; }
@media (max-width: 760px) {
  .dsh-steps { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .form-grid, dl { grid-template-columns: minmax(0, 1fr); }
  .section-header, .card-heading { flex-direction: column; }
  .card-heading-actions { justify-content: flex-start; flex-shrink: 1; }
  .settings-card { padding: 18px; }
  .policy-panel { padding: 14px; }
  .runtime-actions { margin-left: 0; }
}
@media (prefers-reduced-motion: reduce) {
  .dsh-page input, .dsh-page select, .dsh-page button { transition: none; }
}
</style>
