import type { Graph, Item, Link } from './protocol'

export function groupIdle(graph: Graph, expanded: Set<string>): Graph {
  const byId = new Map(graph.nodes.map((n) => [n.id, n]))
  const owners = new Set(graph.edges.map((e) => e.from))
  const grouped = new Map<string, Item[]>()
  const hidden = new Set<string>()
  const edges: Link[] = []
  for (const edge of graph.edges) {
    const n = byId.get(edge.to)
    if (
      edge.kind !== 'associated' ||
      n?.label !== 'VISION' ||
      n.state !== 'IDLE' ||
      n.compacting ||
      n.failure ||
      owners.has(n.id)
    ) {
      edges.push(edge)
      continue
    }
    const members = grouped.get(edge.from) ?? []
    members.push(n)
    grouped.set(edge.from, members)
    if (expanded.has('idle:' + edge.from)) edges.push({ ...edge, from: 'idle:' + edge.from })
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
