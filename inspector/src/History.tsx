import { Virtuoso, type VirtuosoHandle } from 'react-virtuoso'
import { useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react'
import {
  ArrowDownRegular, ArrowReplyRegular, ChatRegular, DocumentTextRegular, MailRegular, TextCollapseRegular, WrenchRegular,
} from '@fluentui/react-icons'
import { time, title, type Item, type Pages, type RequestData, type SessionEntry } from './protocol'
import { ToolIcon } from './tools'
import { groupSessionEntries } from './sessionGroups'
import { RunRow } from './Runs'
import { ActivityRow, itemText, TaskRow } from './Activity'
import { MessageText } from './MessageContent'
import { ChatEntry } from './Conversation'
import { feed, useFeed, usePage } from './live'
import { Block, Button, Code, Empty, Fold, Pager, Raw, ReasoningIcon, Spinner } from './ui'

export function Load<T>({
  result,
  children,
}: {
  result: { data?: T; error?: string; reload: () => void }
  children: (data: T) => ReactNode
}) {
  if (result.error)
    return (
      <Empty>
        {result.error}
        <Button onClick={result.reload}>重试</Button>
      </Empty>
    )
  if (result.data === undefined) return <Spinner size="small" label="加载中" />
  return children(result.data)
}

//region 运行记录

export function RunHistory({ node, compact = false }: { node: Item; compact?: boolean }) {
  const [pages, setPages] = useState<number[]>([])
  const [expanded, setExpanded] = useState(!compact)
  const result = usePage(node, 'runs', pages.at(-1))
  return (
    <Block
      name="运行记录"
      action={compact && (expanded || (result.data?.runs.length ?? 0) > 3) && (
        <button className="link" onClick={() => {
          setPages([])
          setExpanded(!expanded)
        }}>
          {expanded ? '收起' : '查看全部'}
        </button>
      )}
    >
      <Load result={result}>
        {(page) => (
          <>
            {page.runs.length ? (
              (expanded ? page.runs : page.runs.slice(0, 3)).map((run) => <RunRow key={run.runId} run={run} />)
            ) : <Empty>暂无运行记录</Empty>}
            {expanded && (pages.length > 0 || page.nextBefore != null) && (
              <Pager
                page={pages.length + 1}
                previous={pages.length ? () => setPages(pages.slice(0, -1)) : undefined}
                next={page.nextBefore ? () => setPages([...pages, page.nextBefore!]) : undefined}
              />
            )}
          </>
        )}
      </Load>
    </Block>
  )
}

//endregion

//region 会话历史

const entryNames: Record<string, string> = {
  message: '消息',
  function_call_output: '工具结果',
  compacted: '上下文压缩',
}

const entryIcons: Record<string, typeof ChatRegular> = {
  message: ChatRegular,
  function_call_output: ArrowReplyRegular,
  compacted: TextCollapseRegular,
}

function EntryRow({ entry, jump, open }: { entry: SessionEntry; open: boolean; jump: (id: number) => void }) {
  const { id, type, itemType, sourceModel, payload: p } = entry
  const kind = itemType ?? type
  const compacted = type === 'compacted'
  const through = Number(p.through)
  const summary = compacted && Array.isArray(p.replacement)
    ? p.replacement.map((r) => itemText(r.payload)).filter(Boolean).join('\n')
    : ''
  const name = itemText(p.sender ?? p.name ?? p.role ?? p.actor ?? p.chat_name ?? p.uid)
  const Icon = entryIcons[kind] ?? DocumentTextRegular
  const label = entryNames[kind] ?? kind
  const text = summary || itemText(p.text ?? p.content ?? p.output ?? p.arguments ?? p.summary ?? p.emoji ?? p.to)
  const at = typeof p.time === 'string' ? p.time : undefined
  const title = kind === 'message' && name ? name : label
  return (
    <Fold
      open={open}
      icon={<Icon />}
      title={
        <span className="entry-title" data-selected-entry={open || undefined}>
          <b>{title}</b>
          {compacted && <small>覆盖至 #{through}</small>}
          {name && name !== title && <small>{name}</small>}
        </span>
      }
      sub={text.slice(0, 240).replace(/\s+/g, ' ')}
      tag={
        <small className="entry-stamp">
          {at && <time title={at}>{time(at)}</time>}
          <span>#{id}</span>
        </small>
      }
    >
      <div className="row entry-meta">
        <span>{[type, itemType, sourceModel].filter(Boolean).join(' / ')}</span>
        {itemText(p.call_id) && <span>{itemText(p.call_id)}</span>}
        {compacted && <button className="link" onClick={() => jump(through)}>查看切点 #{through}</button>}
      </div>
      {text && <Code value={text} />}
      <Raw label="条目 JSON" value={entry} />
    </Fold>
  )
}

const endGap = 24

type HistoryPage = Pages['history']

function timeline(page: HistoryPage, first = page.entries[0]?.id ?? 1) {
  return { ...page, first, groups: groupSessionEntries(page.entries) }
}

function Timeline({ node, head, focus, jump }: {
  node: Item
  head: HistoryPage
  focus?: number
  jump: (id?: number) => void
}) {
  const [list, setList] = useState(() => timeline(head))
  const [atBottom, setAtBottom] = useState(true)
  const [unread, setUnread] = useState(false)
  const [error, setError] = useState('')
  const loading = useRef<AbortController | null>(null)
  const view = useRef<VirtuosoHandle>(null)
  const root = useRef<HTMLDivElement>(null)
  const scroller = useRef<HTMLElement | null>(null)
  const gap = head.entries.length > 0 && !head.entries.some((entry) => entry.id === list.entries[0]?.id)

  useEffect(() => () => loading.current?.abort(), [])
  useLayoutEffect(() => {
    if (head.entries[0]?.id === list.entries[0]?.id) return
    const overlap = head.entries.findIndex((entry) => entry.id === list.entries[0]?.id)
    if (overlap < 0) {
      if (atBottom) setList(timeline(head))
      return
    }
    if (!atBottom) setUnread(true)
    setList(timeline({ entries: [...head.entries.slice(0, overlap), ...list.entries], nextBefore: list.nextBefore }, list.first))
  }, [head, list, atBottom])

  useEffect(() => {
    const container = root.current
    if (!container) return
    function reveal(event: Event) {
      const detail = event.target
      if (!(detail instanceof HTMLDetailsElement) || !detail.open) return
      requestAnimationFrame(() => {
        const panel = scroller.current
        if (!panel || !detail.isConnected || !detail.open) return
        const area = panel.getBoundingClientRect()
        const row = detail.getBoundingClientRect()
        // 只滚动被遮住的部分，详情超过一屏时保留气泡开头。
        const gap = detail.closest('[data-session-end]') ? endGap : 6
        const delta = Math.min(row.bottom - area.bottom + gap, row.top - area.top - 6)
        if (delta > 0) panel.scrollBy({ top: delta, behavior: 'smooth' })
      })
    }
    container.addEventListener('toggle', reveal, true)
    return () => container.removeEventListener('toggle', reveal, true)
  }, [])

  async function older() {
    const before = list.nextBefore
    if (!before || loading.current) return
    const controller = new AbortController()
    loading.current = controller
    setError('')
    try {
      const path = 'api/agents/' + encodeURIComponent(node.key) + '/history?before=' + before + '&limit=50'
      const response = await fetch(path, { signal: controller.signal })
      if (!response.ok) throw Error('读取失败 HTTP ' + response.status)
      const page: HistoryPage = await response.json()
      setList((current) => {
        if (current.nextBefore !== before) return current
        const next = timeline({ ...page, entries: [...current.entries, ...page.entries] })
        // 跨批次配对后，新增的可见行数可能小于新增的条目数。
        next.first = current.first - (next.groups.length - current.groups.length)
        return next
      })
    } catch (err) {
      if (!controller.signal.aborted) setError(String(err))
    } finally {
      loading.current = null
    }
  }

  const author = title(node)
  return (
    <div className="session-scroll conversation" ref={root}>
      <Virtuoso
        ref={view}
        scrollerRef={(element) => { scroller.current = element instanceof HTMLElement ? element : null }}
        data={list.groups}
        firstItemIndex={list.first}
        initialTopMostItemIndex={{ index: 'LAST', align: 'end' }}
        increaseViewportBy={{ top: 400, bottom: 200 }}
        startReached={older}
        atBottomThreshold={24}
        atBottomStateChange={(bottom) => {
          setAtBottom(bottom)
          if (bottom) setUnread(false)
        }}
        followOutput={(bottom) => bottom && !root.current?.querySelector('.session-entries > details[open]')}
        computeItemKey={(_, group) => 'items' in group ? group.items[0].id : group.id}
        itemContent={(_, group) => {
          const last = group === list.groups.at(-1)
          const selected = 'items' in group ? group.items.some((item) => item.id === focus) : group.id === focus
          return (
            <div className="session-entries" data-session-end={last || undefined} style={last ? { paddingBottom: endGap } : undefined}>
              {'items' in group ? (
                <ActivityRow group={group} author={author} focus={selected ? focus : undefined} />
              ) : group.type === 'chat_item' ? (
                <ChatEntry entry={group} selected={selected} />
              ) : (
                <EntryRow entry={group} jump={jump} open={selected} />
              )}
            </div>
          )
        }}
      />
      {error && <Button className="session-retry" onClick={older}>{error}，重试</Button>}
      {(focus || !atBottom) && (
        <Button
          className="session-latest"
          icon={<ArrowDownRegular />}
          aria-label="回到最新"
          title="回到最新"
          onClick={() => {
            if (focus || gap) jump()
            else view.current?.scrollToIndex({ index: 'LAST', align: 'end' })
          }}
        >{unread || gap ? '有新消息' : undefined}</Button>
      )}
    </div>
  )
}

export function SessionHistory({ node }: { node: Item }) {
  const [focus, jump] = useState<number>()
  const result = usePage(node, 'history', focus == null ? undefined : focus + 1)
  return (
    <Load result={result}>
      {(head) => head.entries.length ? (
        <Timeline key={focus ?? 'latest'} node={node} head={head} focus={focus} jump={jump} />
      ) : focus ? <Button onClick={() => jump(undefined)}>回到最新</Button> : <Empty>暂无会话记录</Empty>}
    </Load>
  )
}

//endregion

//region 上下文

function InputItem({ item, index }: { item: RequestData['rendered']['input'][number]; index: number }) {
  const tag = <small>input[{index}]</small>
  if (item.type === 'message') {
    const text = itemText(item.content)
    return (
      <Fold icon={<ChatRegular />} title={item.role} tag={tag} sub={text.slice(0, 180)}>
        {text && <Code value={text} />}
        <Raw label="条目 JSON" value={item} />
      </Fold>
    )
  }
  const icon = item.type === 'function_call' ? <ToolIcon name={item.name} />
    : item.type === 'reasoning' ? <ReasoningIcon /> : <ArrowReplyRegular />
  return (
    <Fold icon={icon} title={item.type === 'function_call' ? item.name : item.type} tag={tag}>
      <Code value={item} />
    </Fold>
  )
}

export function Context({ node }: { node: Item }) {
  const result = usePage(node, 'context')
  const [limit, setLimit] = useState(50)
  return (
    <Load result={result}>
      {(request) => {
        if (!request) return <Empty>此实例尚未发起推理请求</Empty>
        const { rendered: r } = request
        const start = Math.max(0, r.input.length - limit)
        return (
          <>
            <div className="block">
              <Fold title="系统提示词" icon={<DocumentTextRegular />}>
                <Code value={r.system} />
              </Fold>
              <Fold title="工具定义" icon={<WrenchRegular />} tag={<small>{r.tools.length}</small>}>
                <Code value={r.tools} />
              </Fold>
            </div>
            <Raw label="完整请求 JSON" value={r} />
            <strong>输入条目 ({r.input.length})</strong>
            <div className="block">
              {start > 0 && (
                <button className="link more" onClick={() => setLimit(limit + 100)}>加载前面的条目（剩余 {start}）</button>
              )}
              {r.input.slice(start).map((item, i) => <InputItem key={start + i} item={item} index={start + i} />)}
            </div>
          </>
        )
      }}
    </Load>
  )
}

//endregion

//region 后台任务与信箱

export function Tasks({ node }: { node: Item }) {
  const result = usePage(node, 'tasks')
  const [page, setPage] = useState(1)
  const size = 25
  return (
    <Load result={result}>
      {({ active, completed }) => {
        const rows = [...active.slice().reverse(), ...completed.slice().reverse()].filter(
          (t) => node.taskId == null || t.id === node.taskId,
        )
        if (!rows.length) return <Empty>暂无后台任务</Empty>
        return (
          <>
            <div className="block">
              {rows.slice((page - 1) * size, page * size).map((task) => (
                <TaskRow key={task.id} task={task} open={node.taskId != null} call={feed.taskCall(task.id)} />
              ))}
            </div>
            {node.taskId == null && (
              <Pager
                page={page}
                previous={page > 1 ? () => setPage(page - 1) : undefined}
                next={page * size < rows.length ? () => setPage(page + 1) : undefined}
              />
            )}
          </>
        )
      }}
    </Load>
  )
}

export function Mailbox({ node, pick }: { node: Item; pick: (id: string) => void }) {
  const graph = useFeed(() => feed.graph)
  const result = usePage(node, 'mailbox')
  const [archive, set] = useState<{ id: string; history: boolean }>()
  if (archive)
    return (
      <>
        <Button onClick={() => set(undefined)}>返回信箱</Button>
        <h3>{archive.id}{archive.history && <small> 会话历史</small>}</h3>
        {archive.history ? (
          <SessionHistory key={archive.id} node={{ ...node, key: archive.id, label: 'SUBAGENT' }} />
        ) : (
          <RunHistory key={archive.id} node={{ ...node, key: archive.id }} />
        )}
      </>
    )
  return (
    <Load result={result}>
      {({ children, messages }) => (
        <>
          {!!children.length && (
            <Block name="子代理">
              {children.map((id) => (
                <div className="field" key={id}>
                  <span>{id}</span>
                  <div>
                    <button className="link" onClick={() => set({ id, history: true })}>
                      会话历史
                    </button>{' '}
                    <button className="link" onClick={() => set({ id, history: false })}>
                      运行记录
                    </button>
                    {graph.nodes.some((n) => n.id === 'agent:' + id) && (
                      <button className="link" onClick={() => pick('agent:' + id)}>
                        查看详情
                      </button>
                    )}
                  </div>
                </div>
              ))}
            </Block>
          )}
          <Block name="收件箱" action={<small>{messages.length} 封</small>}>
            {!messages.length && <Empty>暂无来信</Empty>}
            {messages
              .slice()
              .reverse()
              .map((m) => (
                <Fold
                  title={m.from}
                  icon={<MailRegular />}
                  sub={m.content}
                  key={m.id}
                  tag={<small>{time(m.at)}</small>}
                >
                  <MessageText text={m.content} />
                  <Raw value={m} />
                </Fold>
              ))}
          </Block>
        </>
      )}
    </Load>
  )
}

//endregion
