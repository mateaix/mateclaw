import { effectScope, ref } from 'vue'
import { expect, it, vi } from 'vitest'
import { useAgentCapabilities } from '../chat/useAgentCapabilities'
import type { AgentCapabilities } from '@/types'

function snapshot(agentId: number, modelName: string): AgentCapabilities {
  return { agentId, modelName, providerId: 'gateway', modalities: ['TEXT'] }
}

it('clears the old agent immediately and ignores late successes and failures across rapid switches', async () => {
  const scope = effectScope()
  const id = ref<string | number>('1')
  const resolved = vi.fn()
  const requests: Array<{ resolve: (cap: AgentCapabilities) => void; reject: () => void }> = []
  const caps = scope.run(() => useAgentCapabilities(id, () =>
    new Promise<AgentCapabilities>((resolve, reject) => requests.push({ resolve, reject })), resolved))!
  try {
    requests[0]!.resolve(snapshot(1, 'original'))
    await Promise.resolve()
    expect(caps.value?.modelName).toBe('original')
    id.value = 2
    expect(caps.value).toBeNull()
    id.value = 1
    id.value = 2
    requests[3]!.resolve(snapshot(2, 'latest'))
    await Promise.resolve()
    requests[1]!.resolve(snapshot(2, 'obsolete'))
    requests[2]!.reject()
    await Promise.resolve()
    expect(caps.value?.modelName).toBe('latest')
    expect(resolved).toHaveBeenCalledTimes(2)
    id.value = ''
    expect(caps.value).toBeNull()
  } finally {
    scope.stop()
  }
})

it('does not apply a response belonging to a different agent', async () => {
  const scope = effectScope()
  const resolved = vi.fn()
  const caps = scope.run(() => useAgentCapabilities(ref(1), async () => snapshot(2, 'wrong'), resolved))!
  await Promise.resolve()
  scope.stop()
  expect(caps.value).toBeNull()
  expect(resolved).not.toHaveBeenCalled()
})
