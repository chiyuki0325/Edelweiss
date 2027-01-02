import type { SessionEntry } from './protocol'

export interface ActivityGroup {
  items: SessionEntry[]
  results: Map<number, SessionEntry>
}

function isOutput(entry: SessionEntry) {
  return entry.type === 'response_item' && (
    entry.itemType === 'reasoning' || entry.itemType === 'function_call' ||
    (entry.itemType === 'message' && entry.payload.role === 'assistant')
  )
}

// 页内按写入顺序配对，遇到观察或其他独立条目就结束这一组。
export function groupSessionEntries(entries: SessionEntry[]) {
  const groups: (SessionEntry | ActivityGroup)[] = []
  let group: ActivityGroup | undefined
  const pending = new Map<string, number>()
  for (let i = entries.length - 1; i >= 0; i--) {
    const entry = entries[i]
    const callId = entry.payload.call_id
    if (isOutput(entry)) {
      if (!group || group.results.size) {
        pending.clear()
        group = { items: [], results: new Map() }
        groups.push(group)
      }
      group.items.push(entry)
      if (entry.itemType === 'function_call' && typeof callId === 'string' && callId) {
        pending.set(callId, entry.id)
      }
      continue
    }
    if (group && entry.type === 'response_item' && entry.itemType === 'function_call_output' && typeof callId === 'string') {
      const id = pending.get(callId)
      if (id !== undefined) {
        group.results.set(id, entry)
        pending.delete(callId)
        group.items.push(entry)
        continue
      }
    }
    group = undefined
    groups.push(entry)
  }
  return groups.reverse()
}
