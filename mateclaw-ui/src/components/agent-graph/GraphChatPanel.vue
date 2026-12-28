<template>
  <section class="workflow-chat">
    <header>
      <button v-if="mobile" :title="t('chat.conversations')" @click="emit('toggle')"><el-icon><ChatDotRound /></el-icon></button>
      <el-icon><Share /></el-icon>
      <b>{{ state?.info?.name || t('agentGraph.title') }}</b>
      <small v-if="state?.info">v{{ state.info.revision }}</small>
      <button class="add" :title="tr('pick')" @click="chat.picker = true"><el-icon><Plus /></el-icon>{{ tr('create') }}</button>
    </header>
    <div v-if="!state" class="empty">
      <el-icon><Share /></el-icon>
      <h2>{{ tr('welcome') }}</h2>
      <p>{{ tr('intro') }}</p>
      <el-button type="primary" @click="chat.picker = true">{{ tr('pick') }}</el-button>
    </div>
    <template v-else>
      <div ref="scroll" class="thread" @scroll="remember">
        <main>
          <button v-if="state.total > state.turns.length" :disabled="state.loading || state.sending"
            class="earlier" @click="older">{{ tr('earlier') }}</button>
          <p v-if="!state.turns.length && !state.pending && !state.error" class="hint">
            {{ tr(state.loading ? 'loading' : 'first') }}
          </p>
          <GraphRunProgress v-for="turn in state.turns" :key="turn.runId" :turn="turn" :progress="state.progress" />
          <p v-if="state.pending" class="pending">{{ state.pending }}</p>
        </main>
      </div>
      <footer>
        <div v-if="state.error" role="alert" class="line">
          {{ tr(state.error) }} <button @click="chat.current?.refresh()">{{ tr('refresh') }}</button>
        </div>
        <div v-if="state.info?.runId" class="line">
          <span>{{ t('graphRun.status.' + state.info.status) }}</span>
          <button :disabled="state.stopping" @click="chat.current?.stop()">{{ t('graphRun.stop') }}</button>
        </div>
        <p v-if="state.info && (!state.info.available || state.info.archived)" class="hint">
          {{ tr(state.info.archived ? 'archivedHint' : 'unavailable') }}
        </p>
        <template v-else-if="state.info">
          <template v-if="state.info.status === 'WAITING_APPROVAL'">
            <GraphApprovalCard v-if="chat.admin" :disabled="state.sending || state.stopping" @decide="submit" />
            <p v-else class="hint">{{ tr('waitingAdmin') }}</p>
          </template>
          <GraphInputCard v-else v-model="state.draft" :reply="state.info.status === 'WAITING_INPUT'"
            :busy="state.sending || state.info.status === 'RUNNING'" :disabled="state.stopping || (state.sending && !state.live)" @send="submit()" />
        </template>
      </footer>
    </template>
  </section>
</template>
<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import { ChatDotRound, Share, Plus } from '@element-plus/icons-vue'
import { useI18n } from 'vue-i18n'
import GraphInputCard from './GraphInputCard.vue'
import GraphApprovalCard from './GraphApprovalCard.vue'
import GraphRunProgress from './GraphRunProgress.vue'
import type { GraphChat } from '@/composables/agent-graph/useGraphChat'

const props = defineProps<{chat:GraphChat; mobile:boolean}>()
const emit = defineEmits<{toggle:[]}>()
const { t } = useI18n()
const tr = (key:string) => t('graphChat.' + key)
const state = computed(() => props.chat.current?.state)
const scroll = ref<HTMLElement>()
function remember() {
  const el = scroll.value
  if (!props.chat.active || !el || !state.value) return
  state.value.scroll = el.scrollHeight - el.scrollTop - el.clientHeight < 48 ? undefined : el.scrollTop
}
async function restore() {
  await nextTick()
  const el = scroll.value
  if (el && props.chat.active) el.scrollTop = state.value?.scroll ?? el.scrollHeight
}
watch([state, () => props.chat.active, () => state.value?.turns.at(-1)?.sequence,
  () => state.value?.turns.at(-1)?.status], restore, { immediate:true })
async function older() {
  const el = scroll.value!
  const session = props.chat.current!
  const offset = el.scrollHeight - el.scrollTop
  await session.refresh(true)
  await nextTick()
  if (session === props.chat.current) el.scrollTop = el.scrollHeight - offset
}
function submit(decision?:'yes'|'no') {
  if (state.value) state.value.scroll = undefined
  void props.chat.current?.submit(decision)
}
</script>
<style scoped>
.workflow-chat { min-width:0; flex:1; display:flex; flex-direction:column; background:linear-gradient(180deg,var(--mc-chat-header-bg),var(--mc-chat-bg)); color:var(--mc-text-primary); }
header,.line,button { display:flex; align-items:center; gap:8px; font-size:14px; }
header { min-height:66px; padding:12px 18px; border-bottom:1px solid var(--mc-border-light); }
header b { overflow:hidden; text-overflow:ellipsis; white-space:nowrap; }
header>.el-icon,.empty>.el-icon { color:var(--mc-accent); }
small { padding:2px 7px; background:var(--mc-bg-muted); border-radius:5px; color:var(--mc-text-secondary); }
button { color:var(--mc-accent); cursor:pointer; flex:none; padding:6px; }
button:disabled { cursor:default; opacity:.45; }
.add { margin-left:auto; font-size:13px; }
.thread { overflow:auto; min-height:0; flex:1; overflow-anchor:none; }
main,footer { width:min(820px,100%); padding:10px 20px; margin:auto; }
footer { padding-bottom:18px; margin:0 auto; }
.pending { text-align:right; overflow-wrap:anywhere; }
.empty { flex:1; display:flex; flex-direction:column; align-items:center; justify-content:center; gap:14px; padding:20px; text-align:center; }
.empty h2 { font-size:21px; font-weight:650; }
.empty>.el-icon { font-size:36px; }
.empty p,.hint,.line,.earlier { color:var(--mc-text-secondary); font-size:13px; text-align:center; }
.earlier { margin:auto; }
.line { justify-content:center; padding:4px; }
.line button { font-size:13px; }
[role=alert] { color:var(--el-color-danger); }
@media(max-width:768px) { header,main,footer { padding:10px 12px; } }
</style>
