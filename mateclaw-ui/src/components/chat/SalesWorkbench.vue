<script setup lang="ts">
import { computed, ref, onBeforeUnmount } from 'vue'
import { useI18n } from 'vue-i18n'
import { templateApi } from '@/api/index'
import type { Agent } from '@/types'
import { readSalesSheet, salesDraft, sample } from './salesAnalysis'

const props = defineProps<{
  agents: Agent[]
  canCreate: boolean
  model: string
}>()
const emit = defineEmits<{ stage: [id: string, draft: string, created?: Agent] }>()
const { locale } = useI18n()
const zh = computed(() => locale.value.startsWith('zh'))
const dialog = ref<HTMLDialogElement>()
const own = ref(false)
const data = ref('')
const selected = ref('')
const busy = ref(false)
const error = ref('')
const available = ref(false)
let generation = 0
onBeforeUnmount(() => generation++)

async function open() {
  own.value = false
  data.value = sample(zh.value)
  error.value = ''
  available.value = false
  selected.value = ''
  dialog.value?.showModal()
  const ticket = ++generation
  try {
    const response = await templateApi.list()
    if (ticket !== generation) return
    const template = response.data.find((item: { id: string }) => item.id === 'data-analyst')
    const name = zh.value ? template?.nameZh : template?.name
    available.value = !!template && !props.agents.some((agent) => agent.name === name)
    if (available.value && props.canCreate && !props.agents.length) selected.value = 'new'
    if (!props.agents.length && (!available.value || !props.canCreate)) {
      error.value = zh.value
        ? '没有可用员工，请联系工作区管理员。'
        : 'No employees available. Contact your workspace administrator.'
    }
  } catch {
    if (ticket === generation)
      error.value = zh.value
        ? '无法加载模板，请选已有员工或重新打开。'
        : 'Templates unavailable. Select an employee or reopen.'
  }
}

function switchMode(custom: boolean) {
  if (custom === own.value) return
  own.value = custom
  data.value = custom ? '' : sample(zh.value)
  error.value = ''
}

async function importFile(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) return
  const ticket = generation
  busy.value = true
  error.value = ''
  data.value = ''
  try {
    if (file.size > 1024 * 1024 || !/\.xlsx$/i.test(file.name)) throw new Error()
    const text = await readSalesSheet(await file.arrayBuffer())
    if (ticket === generation) data.value = text
  } catch {
    if (ticket === generation)
      error.value = zh.value
        ? '请使用 1 MB 内的单表 .xlsx，最多 200 行、30 列、1 万字符，仅含值。也可以直接粘贴。'
        : 'Use a single values-only .xlsx sheet up to 1 MB, 200 rows and 30 columns and 10,000 characters, or paste data.'
  } finally {
    busy.value = false
  }
}

async function stage() {
  if (busy.value || !data.value.trim() || !props.model) return
  const ticket = generation
  busy.value = true
  error.value = ''
  try {
    let created: Agent | undefined
    let id = selected.value
    if (id === 'new' && available.value && props.canCreate) {
      const response = await templateApi.apply('data-analyst')
      if (ticket !== generation) return
      created = response.data
      if (!created?.id) throw new Error()
      id = String(created.id)
    } else if (!props.agents.some((a) => String(a.id) === id)) throw new Error()
    emit('stage', id, salesDraft(data.value, zh.value), created)
    dialog.value?.close()
  } catch {
    error.value = zh.value
      ? '未能确认员工，请刷新员工列表后重试。'
      : 'Unable to confirm employee. Refresh before retrying.'
    available.value = false
    selected.value = ''
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <section class="sales">
    <button class="entry" @click="open">
      <svg width="34" height="34" viewBox="0 0 32 32" aria-hidden="true">
        <rect width="32" height="32" rx="9" fill="currentColor" opacity=".12" />
        <path d="M9 23v-5m7 5V13m7 10V8" stroke="currentColor" stroke-width="3" stroke-linecap="round" />
      </svg>
      <span
        ><strong>{{ zh ? '分析销售变化' : 'Analyze sales' }}</strong>
        <small>{{ zh ? '数据分析师 · 样例、粘贴或 Excel' : 'Data analyst · Sample, paste or Excel' }}</small>
      </span>
      <b>{{ zh ? '开始体验 →' : 'Try it →' }}</b>
    </button>
    <dialog
      ref="dialog"
      aria-labelledby="sales-heading"
      @cancel="busy && $event.preventDefault()"
      @close="generation++"
    >
      <h2 id="sales-heading">{{ zh ? '分析销售变化' : 'Analyze sales' }}</h2>
      <fieldset :disabled="busy">
        <div class="row">
          <button :aria-pressed="!own" @click="switchMode(false)">{{ zh ? '示例数据' : 'Sample' }}</button>
          <button :aria-pressed="own" @click="switchMode(true)">{{ zh ? '我的数据' : 'My data' }}</button>
        </div>
        <template v-if="own">
          <input type="file" accept=".xlsx" @change="importFile" />
          <small>{{
            zh
              ? '本地读取单张明细表。请核对下方内容，只有确认发送的文字会交给模型。'
              : 'One sheet, processed locally. Review the extracted text before sending.'
          }}</small>
        </template>
        <textarea
          v-model="data"
          rows="5"
          maxlength="10000"
          :aria-label="zh ? '销售数据' : 'Sales data'"
          :placeholder="zh ? '粘贴渠道和两期销售额，注明单位' : 'Paste channels, two periods and units'"
          @input="error = ''"
        />
        <aside v-if="!own && data === sample(zh)">
          {{
            zh
              ? '静态示例 · 总额 200 → 220 万元，增长 10%。线上增加 40 万元，门店减少 20 万元。'
              : 'Static preview · 200 → 220 (+10%). Online +40, store −20.'
          }}
        </aside>
        <label
          >{{ zh ? '执行员工' : 'Employee' }}
          <select v-model="selected">
            <option disabled value="">{{ zh ? '请选择执行员工' : 'Choose employee' }}</option>
            <option v-for="agent in agents" :key="agent.id" :value="String(agent.id)">
              {{ agent.name }}
            </option>
            <option v-if="available && canCreate" value="new">
              {{ zh ? '＋ 新建数据分析师' : '+ Create data analyst' }}
            </option>
          </select>
        </label>
        <small v-if="selected === 'new'">{{
          zh ? '新员工会保留在当前工作区。' : 'The new employee stays in this workspace.'
        }}</small>
        <small
          >{{ zh ? '当前模型' : 'Current model' }} · {{ model }} ·
          {{ zh ? '填入后可编辑，需手动发送' : 'Review and send manually' }}</small
        >
        <p v-if="error" role="alert">{{ error }}</p>
        <div class="row actions">
          <button @click="dialog?.close()">{{ zh ? '取消' : 'Cancel' }}</button>
          <button class="primary" :disabled="!data.trim() || !selected || !model" @click="stage">
            {{
              busy
                ? '…'
                : selected === 'new'
                  ? zh
                    ? '创建并填入对话'
                    : 'Create and draft'
                  : zh
                    ? '填入对话'
                    : 'Prepare draft'
            }}
          </button>
        </div>
      </fieldset>
    </dialog>
  </section>
</template>

<style scoped>
.sales {
  width: min(100%, 520px);
  margin: 0 auto 16px;
  text-align: left;
  color: var(--mc-text-primary);
}
button,
textarea,
select {
  font: inherit;
  color: inherit;
  background: var(--mc-bg-elevated);
  border: 1px solid var(--mc-border);
  border-radius: 10px;
  padding: 9px 13px;
}
button {
  cursor: pointer;
}
button:hover,
button[aria-pressed='true'] {
  border-color: var(--mc-primary);
  color: var(--mc-primary);
}
button:disabled {
  opacity: 0.55;
  cursor: wait;
}
.row,
.entry {
  display: flex;
  align-items: center;
  gap: 10px;
}
.entry {
  width: 100%;
  padding: 14px;
  text-align: left;
  background: var(--mc-primary-bg);
}
.entry svg,
.entry b {
  color: var(--mc-primary);
  flex-shrink: 0;
}
.entry b {
  margin-left: auto;
  font-size: 13px;
}
small {
  display: block;
  color: var(--mc-text-secondary);
  font-size: 13px;
  line-height: 1.5;
}
dialog {
  box-sizing: border-box;
  width: min(94vw, 510px);
  background: var(--mc-bg-elevated);
  color: inherit;
  border: 1px solid var(--mc-border);
  border-radius: 18px;
  padding: 24px;
  box-shadow: 0 24px 80px #0003;
  margin: auto;
}
dialog::backdrop {
  background: #10182766;
}
h2 {
  font-size: 20px;
  margin: 0 0 18px;
}
fieldset {
  display: grid;
  gap: 13px;
  margin: 0;
  border: 0;
  padding: 0;
  min-width: 0;
  grid-template-columns: minmax(0, 1fr);
}
textarea {
  resize: vertical;
  white-space: pre;
  tab-size: 10;
  font: 14px/1.6 monospace;
}
select {
  display: block;
  width: 100%;
  margin-top: 6px;
}
aside {
  padding: 12px;
  background: var(--mc-primary-bg);
  border-radius: 10px;
  line-height: 1.6;
}
.actions {
  justify-content: flex-end;
}
.primary,
.primary:hover {
  color: white;
  background: var(--mc-primary);
}
p {
  color: var(--mc-danger, #c44332);
}
@media (max-width: 540px) {
  dialog {
    width: 100vw;
    max-width: none;
    height: 100dvh;
    max-height: none;
    border-radius: 0;
    padding: 18px;
  }
  .entry {
    padding: 10px;
  }
  .entry svg {
    display: none;
  }
}
</style>
