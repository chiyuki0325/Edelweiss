import type { Graph, Item, Link } from './protocol'

export function groupIdle(graph: Graph, expanded: Set<string>): Graph {
  const byId = new Map(graph.nodes.map((n) => [n.id, n]))
  const parent = new Map(graph.edges.map((e) => [e.to, e.from]))
  const idle = new Set(
    graph.nodes
      .filter(
        (n) =>
          n.kind === 'agent' &&
          ['VISION', 'MEMORY', 'SUBAGENT'].includes(n.label) &&
          n.state === 'IDLE' &&
          !n.compacting &&
          !n.failure,
      )
      .map((n) => n.id),
  )
  for (const node of graph.nodes) {
    if (idle.has(node.id)) continue
    let owner = parent.get(node.id)
    while (owner && idle.delete(owner)) owner = parent.get(owner)
  }
  const grouped = new Map<string, Item[]>()
  const hidden = new Set<string>()
  const edges: Link[] = []
  for (const edge of graph.edges) {
    const n = byId.get(edge.to)
    if (!n || !idle.has(n.id)) {
      edges.push(edge)
      continue
    }
    let chat = edge.from
    while (byId.get(chat)?.kind === 'agent' && parent.has(chat)) chat = parent.get(chat)!
    const members = grouped.get(chat) ?? []
    members.push(n)
    grouped.set(chat, members)
    if (expanded.has('idle:' + chat)) edges.push({ ...edge, from: 'idle:' + chat })
    else hidden.add(n.id)
  }
  const nodes = graph.nodes.filter((n) => !hidden.has(n.id))
  for (const [from, members] of grouped) {
    const id = 'idle:' + from
    nodes.push({
      id,
      key: from,
      kind: 'group',
      label: '不活跃的 Agent',
      state: null,
      taskId: null,
      instanceId: null,
      members: members.map((n) => n.id),
      expanded: expanded.has(id),
    })
    edges.push({ from, to: id, kind: 'group' })
  }
  return { nodes, edges }
}
