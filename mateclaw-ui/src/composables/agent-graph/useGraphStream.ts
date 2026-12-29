import type { GraphEvent, GraphTurn } from '@/api/agentGraphChat'
import { agentGraphId } from '@/api/agentGraph'

// Keep the UTF-8 decoder and incomplete SSE lines local to one request.
export async function readGraphStream(body:ReadableStream<Uint8Array>, receive:(event:GraphEvent)=>void) {
  const reader = body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  const data:string[] = []
  try {
    while (true) {
      const { done, value } = await reader.read()
      buffer += decoder.decode(value, { stream:!done })
      const lines = buffer.split('\n')
      buffer = lines.pop()!
      for (const raw of lines) {
        const line = raw.replace(/\r$/, '')
        if (line.startsWith('data:')) data.push(line.slice(5).trimStart())
        else if (!line && data.length) {
          const event:GraphEvent = JSON.parse(data.join('\n'))
          data.length = 0
          agentGraphId(event.runId)
          if (!Number.isSafeInteger(event.sequence) || !Number.isSafeInteger(event.turn)) throw new TypeError()
          receive(event)
        }
      }
      if (done) break
    }
  } finally { reader.releaseLock() }
}

export function applyGraphEvent(turn:GraphTurn, event:GraphEvent) {
  if (turn.runId !== event.runId || turn.turn !== event.turn || event.sequence <= turn.sequence) return false
  if (event.sequence !== turn.sequence + 1) throw new Error('Incomplete workflow stream')
  turn.sequence = event.sequence
  const text = event.text ?? ''
  switch (event.type) {
    case 'message_delta': turn.answer = (turn.answer || '') + text; break
    case 'message_output': turn.intermediate.push({ type:'output', text }); break
    case 'waiting_input':
    case 'waiting_approval':
      turn.intermediate.push({ type:event.type, text })
      turn.status = event.type === 'waiting_input' ? 'WAITING_INPUT' : 'WAITING_APPROVAL'
      turn.waitId = event.waitId
      break
    case 'workflow_finished': turn.answer = text; turn.status = 'SUCCEEDED'; break
    case 'workflow_cancelled': turn.status = 'CANCELLED'; break
    case 'error': turn.status = 'FAILED'; break
  }
  return true
}

export function mergeTurns(existing:GraphTurn[], incoming:GraphTurn[]) {
  const turns = new Map(existing.map(turn => [turn.runId, turn]))
  for (const row of incoming) {
    const old = turns.get(row.runId)
    // Crash recovery can mark a turn failed before the live sequence was persisted.
    if (!old || row.sequence >= old.sequence || row.status === 'FAILED' || row.status === 'CANCELLED') {
      turns.set(row.runId, row)
    }
  }
  return [...turns.values()].sort((a,b) => a.turn - b.turn)
}
