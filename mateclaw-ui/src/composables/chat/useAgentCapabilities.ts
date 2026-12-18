import { ref, watch, type Ref } from 'vue'
import type { AgentCapabilities } from '@/types'

export function useAgentCapabilities(
  selectedAgentId: Ref<string | number>,
  fetchCapabilities: (id: string | number) => Promise<AgentCapabilities | null>,
  onResolved: () => void,
) {
  const capabilities = ref<AgentCapabilities | null>(null)
  watch(selectedAgentId, async (id, _previous, onCleanup) => {
    // The agent picker starts a new conversation in the same call stack.
    capabilities.value = null
    if (!id) return
    let stale = false
    onCleanup(() => { stale = true })
    let result: AgentCapabilities | null
    try {
      result = await fetchCapabilities(id)
    } catch {
      // Keep the synchronous model selection when the lookup fails.
      return
    }
    if (stale || !result || String(result.agentId) !== String(id)) return
    capabilities.value = result
    onResolved()
  }, { immediate: true, flush: 'sync' })
  return capabilities
}
