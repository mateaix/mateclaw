import { computed, ref, watch } from 'vue'
import { readGraph, type Definition, type Issue } from './model'

export function useDraft(key: string | null) {
  const graph = ref<Definition>({ version: 1, name: '', nodes: [], edges: [], variables: [] })
  const serialized = computed(() => JSON.stringify(graph.value))
  const baseline = ref(serialized.value)
  const dirty = computed(() => baseline.value !== serialized.value)
  const savedIssues = ref<Issue[]>()
  const diagnostics = computed(() => dirty.value ? undefined : savedIssues.value)
  const past = ref<string[]>([])
  const future = ref<string[]>([])
  const cacheFailed = ref(false)
  let current = serialized.value

  function record(stack: string[], entry: string) {
    stack.push(entry)
    if (stack.length > 50) stack.shift()
  }
  function cache() {
    if (!key) return
    try {
      localStorage.removeItem(key)
      if (dirty.value) {
        // Apply the portable field and credential checks before writing browser storage.
        const value = JSON.stringify(readGraph(graph.value))
        if (new Blob([value]).size > 1048576) throw new Error('Draft too large')
        localStorage.setItem(key, value)
      }
      cacheFailed.value = false
    } catch {
      cacheFailed.value = true
    }
  }
  watch(serialized, next => {
    if (next === current) return
    record(past.value, current)
    future.value = []
    current = next
    cache()
  })
  function reset(source: Definition) {
    graph.value = source
    savedIssues.value = undefined
    current = baseline.value = serialized.value
    past.value = []
    future.value = []
  }
  function recoverable() {
    if (!key) return
    try {
      const raw = localStorage.getItem(key)
      if (raw && raw !== baseline.value) return readGraph(JSON.parse(raw))
    } catch {
      cacheFailed.value = true
    }
  }
  function move(from: string[], to: string[]) {
    const previous = from.pop()
    if (!previous) return
    record(to, current)
    current = previous
    graph.value = JSON.parse(previous)
    cache()
  }
  function saved(snapshot: string, issues?: Issue[]) {
    baseline.value = snapshot
    savedIssues.value = issues
    cache()
  }
  return {
    graph, dirty, diagnostics, cacheFailed, past, future, reset, recoverable, saved, cache,
    undo: () => move(past.value, future.value),
    redo: () => move(future.value, past.value),
  }
}
