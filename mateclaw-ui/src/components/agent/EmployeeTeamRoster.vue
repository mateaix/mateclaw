<script setup lang="ts">
import { computed, onMounted, onBeforeUnmount, ref } from 'vue'
import { Connection } from '@element-plus/icons-vue'
import { useI18n } from 'vue-i18n'
import { teamApi, teamRunApi, type TeamRunEntry, type TeamVO, type TeamRun } from '@/api'
import { useTeamRunHistory } from '@/composables/useTeamRunHistory'
import TeamRunStatus from '@/components/team-run/TeamRunStatus.vue'
import TeamRunProgress from '@/components/team-run/TeamRunProgress.vue'
import TeamRunDeliverySummary from '@/components/team-run/TeamRunDeliverySummary.vue'
import TeamTemplatePicker from './TeamTemplatePicker.vue'
import { getActivePinia } from 'pinia'
import { useWorkspaceStore } from '@/stores/useWorkspaceStore'
import TeamMemberActivity from '@/components/team-run/TeamMemberActivity.vue'
import TeamRunEntryActions from '@/components/team-run/TeamRunEntryActions.vue'
import TeamRunEntryLink from '@/components/team-run/TeamRunEntryLink.vue'
import TeamRunsPanel from '@/components/team-run/TeamRunsPanel.vue'

const props = defineProps<{
  agents: { id: string | number; name?: string; enabled?: boolean | null }[]
  canCreate?: boolean
  search: string
}>()
const { t } = useI18n()
const teams = ref<TeamVO[]>([])
const loading = ref(true)
const failed = ref(false)
const history = useTeamRunHistory()
const expanded = ref('')
const names = computed(() => new Map(props.agents.map(agent => [String(agent.id), agent.name])))
const available = computed(() => new Set(props.agents.filter(agent => agent.enabled).map(agent => String(agent.id))))
const matches = computed(() => {
  const term = props.search.trim().toLocaleLowerCase()
  return teams.value.filter(({ team }) => [team.name, team.description].some(text => text?.toLocaleLowerCase().includes(term)))
})

const workspace = getActivePinia() ? useWorkspaceStore() : undefined
const canAct = computed(() => workspace?.isAtLeast('admin') === true)
const entries = ref<TeamRunEntry[]>([])
const entryError = ref(false)
const entriesByTeam = computed(() => {
  const grouped = new Map<string, TeamRunEntry[]>()
  for (const entry of entries.value) {
    if (!entry.leadConversationId) continue
    if (!grouped.has(entry.teamId)) grouped.set(entry.teamId, [])
    grouped.get(entry.teamId)!.push(entry)
  }
  const priority = (entry: TeamRunEntry) => entry.attention.length ? 0 : entry.retrying.length ? 1 : 2
  for (const group of grouped.values()) group.sort((a, b) => priority(a) - priority(b))
  return grouped
})
let recoveryUpdates: BroadcastChannel | undefined
let entryRequest = 0
let refreshingEntries = false
let refreshTimer: ReturnType<typeof setInterval> | undefined
function refreshEntries() { return readEntries(false) }
async function readEntries(afterAction: boolean) {
  if (!afterAction && (refreshingEntries || document.hidden)) return
  const request = ++entryRequest
  refreshingEntries = true
  try {
    const { data } = await teamRunApi.roster()
    if (request !== entryRequest) return
    entries.value = data
    entryError.value = false
  } catch {
    if (request === entryRequest) entryError.value = true
  } finally {
    if (request === entryRequest) refreshingEntries = false
  }
}

function refreshProgress(teamId: string, runId: string) {
  void readEntries(true)
  if (expanded.value === teamId) void history.refreshRun(runId, teamId, undefined, { silent: true })
}
function refreshAfterAction(entry: TeamRunEntry, applied: boolean) {
  refreshProgress(entry.teamId, entry.id)
  if (applied) recoveryUpdates?.postMessage({ teamId: entry.teamId, runId: entry.id })
}

async function load() {
  loading.value = true
  failed.value = false
  try {
    teams.value = (await teamApi.list()).data
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}

function toggleHistory(id: string) {
  if (expanded.value === id) {
    expanded.value = ''
    history.close()
  } else {
    expanded.value = id
    history.select(null)
    void history.open(id)
  }
}

function openRun(run: TeamRun) {
  history.select(run.id)
  void history.ensureSelectedRunDetail(run.id, null)
}

onMounted(() => {
  void load()
  void refreshEntries()
  if (typeof BroadcastChannel !== 'undefined' && workspace?.currentWorkspaceId) {
    recoveryUpdates = new BroadcastChannel(`team-recovery-${workspace.currentWorkspaceId}`)
    recoveryUpdates.onmessage = ({ data }) => {
      if (typeof data?.runId === 'string' && teams.value.some(({ team }) => team.id === data.teamId)) {
        refreshProgress(data.teamId, data.runId)
      }
    }
  }
  refreshTimer = setInterval(refreshEntries, 15000)
  document.addEventListener('visibilitychange', refreshEntries)
})
onBeforeUnmount(() => {
  recoveryUpdates?.close()
  clearInterval(refreshTimer)
  document.removeEventListener('visibilitychange', refreshEntries)
})
</script>

<template>
  <TeamTemplatePicker v-if="canCreate" @created="load" />
  <p v-if="loading" role="status">{{ t('teamRuns.loading') }}</p>
  <p v-else-if="failed" role="alert">
    {{ t('teams.rosterError') }}
    <button class="btn-secondary" @click="load">{{ t('teamRuns.retryLoad') }}</button>
  </p>
  <p v-else-if="!matches.length" role="status">{{ t('teams.noMatches') }}</p>
  <div v-else class="teams-grid">
    <button v-if="entryError" class="history-link" @click="refreshEntries">{{ t('teamRuns.recovery.reloadProgress') }}</button>
    <article v-for="{ team, memberCount, leadName } in matches" :key="team.id" class="team-entry mc-surface-card" :class="{ expanded: expanded === team.id }">
      <header class="team-header">
        <span class="team-symbol" aria-hidden="true"><Connection /></span>
        <div class="team-identity">
          <h3>{{ team.name }}</h3>
          <p class="team-meta"><span>{{ t('teams.memberCount', { count: memberCount }) }}</span>
            <span v-if="leadName">{{ t('teams.teamLead', { name: leadName }) }}</span></p>
        </div>
        <div class="actions">
          <RouterLink v-if="team.status === 'active' && available.has(team.leadAgentId)" class="btn-primary"
            :to="{ path: '/chat', query: { teamId: team.id, agentId: team.leadAgentId, action: 'newChat' } }">
            {{ t('teams.startTask') }}
          </RouterLink>
          <span v-else>{{ t(team.status === 'active' ? 'teams.chatUnavailable' : 'teams.paused') }}</span>
          <button class="history-link" :aria-expanded="expanded === team.id" @click="toggleHistory(team.id)">
            {{ t('teams.taskHistory') }}
          </button>
        </div>
      </header>
      <p v-if="team.description" class="team-description">{{ team.description }}</p>
      <div v-if="expanded !== team.id && entriesByTeam.get(team.id)?.length" class="entry-progress">
        <div v-for="entry in entriesByTeam.get(team.id)?.slice(0, 3)" :key="entry.id" class="entry-item">
          <TeamRunEntryLink :names="names" :entry="entry" :can-act="canAct && team.status === 'active'" show-title @refresh="refreshAfterAction(entry, $event)" />
        </div>
        <details v-if="(entriesByTeam.get(team.id)?.length || 0) > 3">
          <summary>{{ t('teamRuns.loadMore') }}</summary>
          <div v-for="entry in entriesByTeam.get(team.id)?.slice(3)" :key="entry.id" class="entry-item">
            <TeamRunEntryLink :names="names" :entry="entry" :can-act="canAct && team.status === 'active'" show-title @refresh="refreshAfterAction(entry, $event)" />
          </div>
        </details>
      </div>
      <TeamRunsPanel v-if="expanded === team.id && !history.selectedRun.value" :runs="history.runs.value" :error="history.error.value" :selected-run-id="history.selectedRunId.value"
        :loading="history.loading.value" :has-more="!!history.nextCursor.value" :loading-more="history.loadingMore.value"
        @refresh="history.refresh" @load-more="history.loadMore" @select-run="openRun">
        <template #entry="{ run }">
          <TeamRunEntryLink :names="names" v-if="run.entry?.leadConversationId" :entry="run.entry" :can-act="canAct && team.status === 'active'" @refresh="refreshAfterAction(run.entry, $event)" />
        </template>
      </TeamRunsPanel>
      <template v-if="expanded === team.id && history.selectedRun.value">
        <button class="history-link back-link" @click="history.select(null)">← {{ t('teams.taskHistory') }}</button>
        <p v-if="history.detailLoading.value" role="status">{{ t('teamRuns.loading') }}</p>
        <button v-else-if="history.detailError.value" class="history-link" @click="openRun(history.selectedRun.value)">
          {{ t('teamRuns.retryLoad') }}
        </button>
        <section v-else class="run-result" aria-live="polite">
          <h4>{{ history.selectedRun.value.title }}</h4>
          <RouterLink v-if="history.selectedRun.value.leadConversationId" class="history-link"
            :to="{ path: '/chat', query: { conversationId: history.selectedRun.value.leadConversationId, teamId: team.id, agentId: history.selectedRun.value.leadAgentId, historyRunId: history.selectedRun.value.id } }">
            {{ t('teamRuns.recovery.openChat') }}
          </RouterLink>
          <TeamRunStatus :status="history.selectedRun.value.status" />
          <TeamRunProgress :progress="history.selectedRun.value.progress" />
          <TeamMemberActivity :team-id="history.selectedRun.value.teamId" :rows="history.selectedRun.value.entry?.memberActivity" :names="names" :can-act="canAct && team.status === 'active'" />
          <TeamRunEntryActions v-if="canAct && team.status === 'active' && history.selectedRun.value.entry"
            :entry="history.selectedRun.value.entry" @refresh="refreshAfterAction(history.selectedRun.value.entry, $event)" />
          <TeamRunDeliverySummary :run="history.selectedRun.value" />
          <details v-if="history.selectedRun.value.contributions?.length">
            <summary>{{ t('teamRuns.contributions') }}</summary>
            <div v-for="item in history.selectedRun.value.contributions" :key="item.taskId">
              <strong>{{ names.get(item.agentId) || item.subject }}</strong>
              <p>{{ item.resultSummary || item.subject }}</p>
            </div>
          </details>
        </section>
      </template>
    </article>
  </div>
</template>

<style scoped>
.teams-grid { display: grid; gap: 12px; }
.team-entry { min-width: 0; padding: clamp(14px, 2.2vw, 26px); display: grid; gap: 12px; }
.team-header { display: flex; align-items: center; flex-wrap: wrap; gap: 12px; }
.team-symbol { width: 42px; height: 42px; display: grid; place-items: center; border-radius: 12px; background: var(--mc-bg-sunken); color: var(--mc-text-secondary); }
.team-symbol svg { width: 22px; }
.team-identity { flex: 1 1 140px; min-width: 0; }
.team-entry h3, .team-entry p { margin: 0; overflow-wrap: anywhere; }
.team-entry h3 { font-size: 17px; font-weight: 650; line-height: 1.4; }
.team-meta, .team-description { font-size: 13px; color: var(--mc-text-secondary); }
.team-meta { display: flex; flex-wrap: wrap; column-gap: 8px; }
.team-meta span + span::before { content: '·'; margin-right: 8px; }
.team-description { line-height: 1.6; }
.actions { display: flex; align-items: center; gap: 5px; flex-wrap: wrap; font-size: 13px; }
.actions a, .actions .history-link { padding: 7px 12px; border-radius: 8px; font-weight: 550; }
.actions a { background: var(--mc-text-primary); color: var(--mc-bg-elevated); text-decoration: none; }
.actions a:hover { opacity: .85; }
.actions .history-link:hover, .actions .history-link[aria-expanded=true] { background: var(--mc-bg-sunken); text-decoration: none; }
.entry-progress, .team-entry > .runs-panel { border-top: 1px solid var(--mc-border-light); padding-top: 10px; }
.entry-item + .entry-item { margin-top: 10px; border-top: 1px solid var(--mc-border-light); padding-top: 8px; }
.entry-item { display: grid; gap: 4px; }
.run-result { display: grid; gap: 8px; max-width: 80ch; min-width: 0; }
.run-result h4 { margin: 0; }
.run-result details { font-size: 13px; }
.run-result summary, .entry-progress summary { padding: 8px 0; font-size: 13px; cursor: pointer; }
.run-result details div { margin-block: 8px; }
.history-link { background: none; border: 0; color: var(--mc-text-secondary); cursor: pointer; padding: 6px 0; font: inherit; }
.back-link { justify-self: start; }
.history-link:hover { text-decoration: underline; }
</style>
