import { useEffect, useMemo, useState } from 'react'
import {
  ReactFlow,
  Handle,
  Position,
  Background,
  BackgroundVariant,
  MiniMap,
  useReactFlow,
  useUpdateNodeInternals,
  useViewport,
  useStore,
  type Node,
  type NodeProps,
  type Edge,
} from '@xyflow/react'
import {
  AddRegular,
  ChatRegular,
  ChevronDownRegular,
  ChevronRightRegular,
  SubtractRegular,
  ZoomFitRegular,
  WarningFilled,
  MapRegular,
} from '@fluentui/react-icons'
import { subtitle, title, triggerLabels, type ActivityPreview, type Graph, type Item } from './protocol'
import { Action, Glyph, Spinner, Status, tone } from './ui'
import { feed, useFeed } from './live'
import { ModelIcon } from './ModelIcon'
import { ToolIcon } from './tools'

type Card = Node<
  { item: Item; horizontal: boolean; incoming: boolean; outgoing: boolean; side?: boolean; branch?: boolean },
  'card'
>
const height = 76
const colors = {
  client: '#1b9cde',
  adapter: '#d78a21',
  chat: '#059787',
  agent: '#7863d8',
  child: '#a85aad',
  vision: '#3583ca',
  task: '#718096',
  group: '#768396',
}

//region 节点与布局

function AgentActivity({ preview }: { preview: ActivityPreview }) {
  const text = preview.text.trim().replace(/\s+/g, ' ')
  if (preview.toolName) {
    return (
      <div className="card-call" title={[preview.toolName, text].filter(Boolean).join('\n')}>
        <ToolIcon name={preview.toolName} />
        <span className="ellipsis">{preview.toolName}</span>
        {preview.count > 1 && <small>+{preview.count - 1}</small>}
        {text && <small className="ellipsis">{text}</small>}
      </div>
    )
  }
  return (
    <small className="card-stream" title={text}>
      {preview.kind === 'text' && <ChatRegular />}
      <span>
        <bdi>{text}</bdi>
      </span>
    </small>
  )
}

function CardTime({ since, connection }: { since: number; connection: boolean }) {
  const [now, setNow] = useState(Date.now)
  const seconds = Math.max(0, Math.floor((now - since) / 1000))
  const interval = seconds < 60 ? 1000 : 60000
  useEffect(() => {
    setNow(Date.now())
    const timer = window.setInterval(() => setNow(Date.now()), interval)
    return () => window.clearInterval(timer)
  }, [since, interval])
  const elapsed =
    seconds < 60 ? seconds + ' 秒' :
    seconds < 3600 ? Math.floor(seconds / 60) + ' 分钟' :
    seconds < 86400 ? Math.floor(seconds / 3600) + ' 小时' :
    Math.floor(seconds / 86400) + ' 天'
  const label = connection ? '连接时间' : '最近收到消息'
  return (
    <time title={label + ' ' + new Date(since).toLocaleString()}>
      {connection ? elapsed : seconds < 5 ? '刚刚' : elapsed + '前'}
    </time>
  )
}

function CardSubtitle({ item }: { item: Item }) {
  if (item.kind === 'client' && item.sessionCount != null) {
    return (
      <small className="card-summary">
        <span className="ellipsis">{item.sessionCount} 个会话</span>
        {item.connectedAtMs != null && <CardTime since={item.connectedAtMs} connection />}
      </small>
    )
  }
  if (item.kind === 'chat' && item.pendingMessages != null) {
    if (item.lastMessageAtMs == null) return <small>暂无消息</small>
    return (
      <small className="card-summary">
        <span className="ellipsis">{item.pendingMessages ? item.pendingMessages + ' 条待处理' : '最近消息'}</span>
        <CardTime since={item.lastMessageAtMs} connection={false} />
      </small>
    )
  }
  if (item.label === 'CHAT' && item.modelName) return null
  return <small className="ellipsis">{subtitle(item)}</small>
}

function CardNode({ id, data, selected }: NodeProps<Card>) {
  const { item, horizontal, incoming, outgoing } = data
  const updateNode = useUpdateNodeInternals()
  useEffect(() => updateNode(id), [updateNode, id, horizontal, incoming, outgoing, data.side, data.branch])
  const preview = useFeed(() =>
    item.kind === 'agent' && item.instanceId && item.state !== 'IDLE' ? feed.previews[item.instanceId] : undefined,
  )
  const failure = item.failure === 'INTERRUPTED' ? '请求中断' : item.failure
  const active = useFeed(() => feed.active(item.id) || !!item.members?.some((id) => feed.active(id)))
  return (
    <div
      className={'card ' + tone(item) + (selected ? ' chosen' : '') + (active ? ' lit' : '')}
      title={[title(item), item.key, item.modelName, failure].filter(Boolean).join('\n')}
    >
      {incoming && <Handle type="target" position={horizontal || data.side ? Position.Left : Position.Top} />}
      {data.branch && <Handle id="side" type="source" position={Position.Right} />}
      {item.debounceWindow && (
        <Countdown key={item.debounceWindow.startMs + ':' + item.debounceWindow.endMs} {...item.debounceWindow} />
      )}
      <Glyph node={item} />
      <div className="clip">
        <div className="row">
          <strong className="ellipsis">
            {title(item)}
            {item.label === 'SUBAGENT' && (preview || failure) && <small> {item.key}</small>}
          </strong>
          {item.kind === 'group' ? (
            item.expanded ? (
              <ChevronDownRegular />
            ) : (
              <ChevronRightRegular />
            )
          ) : (
            <span className="card-state">
              {failure && <WarningFilled className="failure-icon" aria-label="最近运行异常" />}
              <Status value={failure && item.state === 'IDLE' ? 'FAILED' : item.state} />
            </span>
          )}
        </div>
        {item.modelName && (
          <small className="card-model">
            <ModelIcon name={item.modelName} />
            <span className="ellipsis">{item.modelName}</span>
            {item.compacting && (
              <span className="card-compacting">
                <Spinner size="extra-tiny" aria-hidden />
                压缩中
              </span>
            )}
          </small>
        )}
        {preview ? (
          <AgentActivity preview={preview} />
        ) : failure ? (
          <small className="ellipsis failure-summary">{failure}</small>
        ) : (
          <CardSubtitle item={item} />
        )}
      </div>
      {outgoing && <Handle id="main" type="source" position={horizontal ? Position.Right : Position.Bottom} />}
    </div>
  )
}
const nodeTypes = { card: CardNode }

function Countdown({ startMs, endMs }: { startMs: number; endMs: number }) {
  const [delay] = useState(() => Math.min(0, startMs - Date.now()))
  const duration = endMs - startMs
  if (duration <= 0) return null
  return (
    <div className="debounce-track" aria-hidden>
      <span style={{ animationDuration: duration + 'ms', animationDelay: delay + 'ms' }} />
    </div>
  )
}

function layout(graph: Graph, horizontal: boolean, compact: boolean) {
  const width = compact ? 166 : 250
  const dx = width + (horizontal ? 110 : compact ? 36 : 90)
  const children = new Map<string, string[]>()
  const side = new Map<string, string[]>()
  const parents = new Set<string>()
  const index = new Map(graph.nodes.map((n) => [n.id, n]))
  const sources = new Set(graph.edges.map((e) => e.from))
  for (const e of graph.edges) {
    if (!index.has(e.from) || !index.has(e.to)) continue
    const branches = !horizontal && e.kind === 'associated' && !sources.has(e.to) ? side : children
    const list = branches.get(e.from) ?? []
    list.push(e.to)
    branches.set(e.from, list)
    parents.add(e.to)
  }
  const result: Card[] = []
  let leaf = 0
  const visit = (id: string, depth: number): number => {
    const item = index.get(id)!
    const kids = (children.get(id) ?? []).sort(
      (a, b) => Number(index.get(a)?.label === 'VISION') - Number(index.get(b)?.label === 'VISION'),
    )
    const positions = kids.map((k) => visit(k, depth + 1))
    const center = kids.length ? (positions[0] + positions.at(-1)!) / 2 : leaf++
    const position = horizontal ? { x: depth * dx, y: center * 116 } : { x: center * dx, y: depth * 148 }
    const extra = side.get(id) ?? []
    if (extra.length) {
      const x = leaf++ * dx
      extra.forEach((key, i) => {
        const sibling = index.get(key)!
        result.push({
          id: key,
          type: 'card',
          width,
          height,
          ariaLabel: title(sibling),
          position: { x, y: position.y + (i - (extra.length - 1) / 2) * 112 },
          data: { item: sibling, horizontal: false, incoming: true, outgoing: false, side: true },
        })
      })
    }
    result.push({
      id,
      type: 'card',
      width,
      height,
      position,
      ariaLabel: title(item),
      data: { item, horizontal, incoming: parents.has(id), outgoing: kids.length > 0, branch: extra.length > 0 },
    })
    return center
  }
  for (const n of graph.nodes) if (!parents.has(n.id)) visit(n.id, 0)
  return result
}

//endregion

//region 画布

function ZoomBar({ map, toggle }: { map: boolean; toggle: () => void }) {
  const flow = useReactFlow()
  const { zoom } = useViewport()
  return (
    <div className="zoom floating">
      <Action label="缩小" icon={<SubtractRegular />} onClick={() => flow.zoomOut({ duration: 180 })} />
      <button className="percent" title="重置缩放" onClick={() => flow.zoomTo(1, { duration: 180 })}>
        {Math.round(zoom * 100)}%
      </button>
      <Action label="放大" icon={<AddRegular />} onClick={() => flow.zoomIn({ duration: 180 })} />
      <span className="rule" />
      <Action
        label="适应画布"
        icon={<ZoomFitRegular />}
        onClick={() => flow.fitView({ padding: 0.14, maxZoom: 1.15, duration: 250 })}
      />
      <Action label="缩略图" icon={<MapRegular />} active={map} onClick={toggle} />
    </div>
  )
}

export interface GraphProps {
  graph: Graph
  pick: (id: string) => void
  horizontal: boolean
}
export function Topology({ graph, pick, horizontal }: GraphProps) {
  const flow = useReactFlow<Card>()
  const size = useStore((s) => s.width + 'x' + s.height)
  const compact = useStore((s) => s.width < 580)
  const [map, setMap] = useState(false)
  const cards = useMemo(() => layout(graph, horizontal, compact), [graph, horizontal, compact])
  const nodes = cards.map((n) => ({
    ...n,
    measured: { width: n.width, height: n.height },
    className: compact ? 'nopan compact' : 'nopan',
  }))
  const byId = new Map(cards.map((n) => [n.id, n.data]))
  const edges: Edge[] = graph.edges.map(({ from, to, kind, triggers }) => {
    const labels = triggerLabels(triggers ?? [])
    return {
      id: from + '>' + to,
      source: from,
      target: to,
      sourceHandle: byId.get(to)?.side ? 'side' : 'main',
      type: 'smoothstep',
      label: labels.length > 1 ? labels[0] + ' +' + (labels.length - 1) : labels[0],
      labelStyle: { fill: 'var(--muted)', fontSize: 12 },
      labelBgStyle: { fill: 'var(--canvas)', fillOpacity: 1 },
      labelBgPadding: [6, 3],
      labelBgBorderRadius: 4,
      pathOptions: { borderRadius: 18 },
      style: {
        stroke: 'var(--connector)',
        strokeWidth: 1.65,
        strokeDasharray: kind === 'group' ? '5 5' : undefined,
      },
    }
  })
  useEffect(() => {
    const timer = window.setTimeout(() => flow.fitView({ padding: 0.13, maxZoom: 1.12, duration: 180 }), 80)
    return () => clearTimeout(timer)
  }, [horizontal, flow, size, graph.nodes.length])
  return (
    <ReactFlow<Card>
      nodes={nodes}
      edges={edges}
      nodeTypes={nodeTypes}
      fitView
      fitViewOptions={{ padding: 0.15, maxZoom: 1.1 }}
      minZoom={0.12}
      maxZoom={2}
      nodesDraggable={false}
      nodesConnectable={false}
      edgesFocusable={false}
      deleteKeyCode={null}
      onNodeClick={(_, n) => pick(n.id)}
      onKeyDownCapture={(event) => {
        const id = (event.target as HTMLElement).closest<HTMLElement>('.react-flow__node')?.dataset.id
        if (id && (event.key === 'Enter' || event.key === ' ')) {
          event.preventDefault()
          event.stopPropagation()
          pick(id)
        }
      }}
      elevateNodesOnSelect
      zoomOnDoubleClick={false}
      attributionPosition="top-right"
    >
      <Background variant={BackgroundVariant.Dots} color="var(--grid)" gap={20} size={1.25} />
      {map && <MiniMap<Card> pannable zoomable nodeColor={(n) => colors[tone(n.data.item)]} nodeBorderRadius={6} />}
      <ZoomBar map={map} toggle={() => setMap(!map)} />
    </ReactFlow>
  )
}

//endregion
