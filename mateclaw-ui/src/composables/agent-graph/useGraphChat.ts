import { computed, inject, onActivated, onBeforeUnmount, onDeactivated, onMounted, reactive, ref, shallowReactive, shallowRef, watch, type Ref } from 'vue'
import { useRoute, useRouter, type LocationQuery } from 'vue-router'
import { agentGraphId } from '@/api/agentGraph'
import { chatApi, type GraphConversation, type Approval } from '@/api/agentGraphChat'
import { graphRole } from '@/router/agentGraph'
import { useWorkspaceStore } from '@/stores/useWorkspaceStore'
import { chatError, useGraphConversation, type GraphSession } from './useGraphConversation'

export function workflowTarget(query:LocationQuery) {
  return query.tab === 'workflow' && !query.agentId && !query.conversationId && !query.teamRunId && !query.action
}

export function useGraphChat() {
  const feature = inject<Ref<boolean|undefined>>('graphChatEnabled', ref(false))
  const store = useWorkspaceStore()
  const route = useRoute()
  const router = useRouter()
  const workspace = store.currentWorkspaceId
  const user = localStorage.getItem('userId')
  const owner = () => !!workspace && !!user && workspace === store.currentWorkspaceId
    && workspace === localStorage.getItem('mc-workspace-id') && user === localStorage.getItem('userId')
  const sameIdentity = ref(true)
  const allowed = computed(() => sameIdentity.value && !!feature.value && !!graphRole(store) && owner())
  const admin = computed(() => graphRole(store) === 'admin')
  const requested = computed(() => route.path === '/chat' && workflowTarget(route.query))
  const active = computed(() => allowed.value && requested.value)
  const agentQuery = shallowRef<LocationQuery>({})
  const onPage = ref(true)
  const opened = ref(false)
  const selected = ref('')
  const sessions = shallowReactive(new Map<string,GraphSession>())
  const current = computed(() => sessions.get(selected.value))
  const unread = computed(() => [...sessions.values()].some(s => s.state.unread))
  const agentUnread = ref(false)
  const picker = ref(false)
  const archived = ref(false)
  const rows = ref<GraphConversation[]>([])
  const search = ref('')
  const loading = ref(false)
  const editing = ref(false)
  const error = ref('')
  const more = ref(false)
  const approvals = ref<Approval[]>([])
  let page = 0
  let listTicket = 0
  let generation = 0
  let closed = false
  const valid = () => !closed && allowed.value && owner()

  function clear() {
    generation++
    listTicket++
    sessions.forEach(s => s.dispose())
    sessions.clear()
    selected.value = search.value = error.value = ''
    rows.value = []
    approvals.value = []
    agentUnread.value = false
    picker.value = opened.value = archived.value = loading.value = editing.value = false
    page = 0
  }
  function identityChanged() {
    sameIdentity.value = owner()
  }
  onMounted(() => window.addEventListener('storage', identityChanged))
  onBeforeUnmount(() => {
    closed = true
    clear()
    window.removeEventListener('storage', identityChanged)
  })
  onActivated(() => { identityChanged(); onPage.value = true })
  onDeactivated(() => { onPage.value = false })
  watch(allowed, ok => { if (!ok) clear() }, { flush:'sync' })
  watch(admin, () => { approvals.value = [] })
  watch(() => route.query, query => {
    if (route.path === '/chat' && owner() && !workflowTarget(query)) agentQuery.value = query
  }, { immediate:true, flush:'sync' })

  async function list(append = false) {
    if (!valid()) return
    const ticket = ++listTicket
    let next = append ? page + 1 : 1
    loading.value = true
    error.value = ''
    try {
      const items = append ? rows.value.slice() : []
      do {
        const { data } = await chatApi.list(archived.value, next)
        if (ticket !== listTicket || !valid()) return
        items.push(...data.items)
        page = next++
        more.value = !!data.items.length && items.length < Number(data.total)
      } while (search.value.trim() && more.value)
      rows.value = [...new Map(items.map(row => [row.id,row])).values()]
    } catch (e) {
      if (ticket === listTicket && valid()) error.value = chatError(e)
    } finally {
      if (ticket === listTicket) loading.value = false
    }
  }
  const filtered = computed(() => {
    const q = search.value.toLowerCase().trim()
    return rows.value.filter(row => (row.title + ' ' + row.name).toLowerCase().includes(q))
  })
  watch(search, q => { if (q.trim() && more.value && !loading.value) void list(true) })
  watch(archived, () => {
    rows.value = []
    if (active.value) void list()
  })

  function show(id = '') {
    if (!valid()) return
    void router.replace({ path:'/chat', query:{ tab:'workflow', workflowChatId:id || undefined } })
  }
  function open(id:string) {
    selected.value = ''
    if (!id) return
    try { agentGraphId(id) } catch { error.value = 'missing'; return }
    if (!sessions.has(id)) {
      sessions.set(id, useGraphConversation(id, workspace!, valid,
        () => onPage.value && active.value && selected.value === id,
        row => {
          const index = rows.value.findIndex(item => item.id === id)
          if (index >= 0) rows.value[index] = row
        }))
    }
    selected.value = id
    current.value!.state.unread = false
    if (!current.value!.state.sending) void current.value!.refresh()
  }

  watch([active, () => route.query.workflowChatId, onPage], ([visible, target, here]) => {
    if (!visible || !here || !valid()) {
      picker.value = false
      if (here && !visible) agentUnread.value = false
      return
    }
    const initial = !opened.value
    opened.value = true
    if (initial || !rows.value.length) void list()
    open(typeof target === 'string' ? target : '')
  }, { immediate:true })

  async function action(fn:()=>Promise<void>) {
    if (!valid() || editing.value) return
    const ticket = generation
    editing.value = true
    error.value = ''
    try { await fn() }
    catch (e) { if (valid() && generation === ticket) error.value = chatError(e) }
    finally { if (generation === ticket) editing.value = false }
  }
  function create(graph:string) {
    return action(async () => {
      const { data } = await chatApi.create(graph)
      if (!valid()) return
      picker.value = false
      if (archived.value) archived.value = false
      else void list()
      search.value = ''
      if (active.value) show(data.id)
    })
  }
  function edit(row:GraphConversation, patch?:Parameters<typeof chatApi.edit>[1]) {
    return action(async () => {
      if (patch) await chatApi.edit(row.id, patch)
      else await chatApi.remove(row.id)
      if (!valid()) return
      if (!patch || patch.archived !== undefined) {
        sessions.get(row.id)?.dispose()
        sessions.delete(row.id)
        if (selected.value === row.id) {
          selected.value = ''
          if (active.value) show()
        }
      } else if (sessions.has(row.id)) void sessions.get(row.id)!.refresh()
      await list()
    })
  }
  async function reviews() {
    if (!valid() || !admin.value) return
    const ticket = generation
    const items:Approval[] = []
    try {
      let next = 1
      while (true) {
        const { data } = await chatApi.approvals(next++)
        if (!valid() || !admin.value || ticket !== generation) return
        items.push(...data)
        if (data.length < 20) break
      }
      approvals.value = items
    } catch (e) { if (valid() && ticket === generation) error.value = chatError(e) }
  }
  function approve(item:Approval, answer:'yes'|'no') {
    return action(async () => {
      const { conversationId, runId, turn, waitId } = item
      await chatApi.approve(conversationId, { runId, turn, waitId, answer })
      if (valid()) {
        void sessions.get(conversationId)?.refresh()
        await reviews()
      }
    })
  }

  return reactive({ allowed, active, requested, feature, admin, agentQuery, agentUnread, unread, opened, selected,
    picker, archived, search, loading, editing, error, more, filtered, approvals, list, show, create, edit, reviews,
    approve, current, hasUnread:(id:string) => !!sessions.get(id)?.state.unread })
}

export type GraphChat = ReturnType<typeof useGraphChat>
