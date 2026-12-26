import { Fragment, useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react'
import { ChevronDownRegular, DocumentTextRegular, MailRegular, WrenchRegular } from '@fluentui/react-icons'
import { SettingsExpander } from '@pstrikez/fluent-winui-theme'
import { time, title, type Item, type RequestData, type Sender } from './protocol'
import { RunRow } from './Runs'
import { ActivityRows, TaskRow } from './Activity'
import { MessageText } from './MessageContent'
import { ContextEntry, RenderedMessage } from './Conversation'
import { feed, useFeed, usePage } from './live'
import { Block, Button, Code, Copy, Empty, Fold, Pager, Raw, Select, Spinner, Tab, TabList } from './ui'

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

//region 推理步骤

function StepOutput({ node }: { node: Item }) {
  const [text, set] = useState('')
  useEffect(() => {
    set('')
    let buffer = '',
      frame = 0
    const off = feed.listen((u) => {
      const e = u.event
      if (u.agentId !== node.key || !e) return
      if (e.type === 'stepCompleted' || e.type === 'runEnded' || e.type === 'requestFailed') {
        buffer = ''
        set('')
        return
      }
      const d = e.delta
      if (e.type === 'requestStarted') {
        buffer = '尝试 ' + ((e.attempt ?? 0) + 1) + '\n'
      } else if (d) {
        buffer +=
          d.type === 'toolCallDelta'
            ? '\n[' + d.index + '] ' + (d.name ?? '') + (d.argumentsDelta ?? '')
            : (d.text ?? '')
      } else if (e.type === 'toolCallStarted')
        buffer += '\n→ ' + e.toolName + '  ' + e.callId + '\n' + JSON.stringify(e.arguments, null, 2) + '\n'
      else if (e.type === 'toolCallEnded')
        buffer +=
          '\n← ' +
          e.toolName +
          '  ' +
          e.callId +
          '  ' +
          e.durationMs +
          ' ms\n' +
          JSON.stringify(e.content ?? e.error, null, 2) +
          '\n'
      else return
      if (!frame)
        frame = requestAnimationFrame(() => {
          frame = 0
          buffer = buffer.slice(-60000)
          set(buffer)
        })
    })
    return () => {
      off()
      cancelAnimationFrame(frame)
    }
  }, [node.key, node.instanceId])
  return text ? (
    <Block name="实时输出">
      <Code value={text.slice(-12000)} />
    </Block>
  ) : null
}

export function useHistory(node: Item) {
  const [opened, setOpened] = useState(false)
  const steps = usePage(node, 'steps')
  const runs = usePage(node, 'runs', undefined, opened)
  return { steps, runs, openRuns: () => setOpened(true) }
}

function ArchivedSteps({ node }: { node: Item }) {
  const history = useHistory(node)
  return <Steps node={node} history={history} />
}

export function Steps({ node, history }: { node: Item; history: ReturnType<typeof useHistory> }) {
  const [view, setView] = useState<'steps' | 'runs'>('steps')
  const [pages, set] = useState<number[]>([])
  const older = usePage(node, view, pages.at(-1), pages.length > 0)
  const result = pages.length ? older : history[view]
  return (
    <>
      <TabList
        size="small"
        selectedValue={view}
        onTabSelect={(_, d) => {
          if (d.value === view) return
          set([])
          if (d.value === 'runs') history.openRuns()
          setView(d.value === 'runs' ? 'runs' : 'steps')
        }}
      >
        <Tab value="steps">按时间</Tab>
        <Tab value="runs">按运行</Tab>
      </TabList>
      {!pages.length && <StepOutput node={node} />}
      <Load result={result}>
        {(page) => (
          <>
            <div className="block">
              {'steps' in page ? (
                <ActivityRows page={page} view="history" />
              ) : page.runs.length ? (
                page.runs.map((run) => <RunRow key={run.runId} run={run} />)
              ) : (
                <Empty>暂无运行记录</Empty>
              )}
            </div>
            <Pager
              page={pages.length + 1}
              previous={pages.length ? () => set(pages.slice(0, -1)) : undefined}
              next={page.nextBefore ? () => set([...pages, page.nextBefore!]) : undefined}
            />
          </>
        )}
      </Load>
    </>
  )
}

//endregion

//region 上下文

function ContextPreview({ label, text, children }: { label: string; text: string; children?: ReactNode }) {
  const [expanded, setExpanded] = useState(false)
  return (
    <div className="context-prompt">
      <div className="row">
        <button className="prompt-toggle" aria-expanded={expanded} onClick={() => setExpanded(!expanded)}>
          <strong>{label}</strong>
          <ChevronDownRegular />
        </button>
        <Copy text={text} />
      </div>
      <div className={expanded ? 'prompt-text' : 'prompt-text preview'}>{children ?? text}</div>
    </div>
  )
}

function ContextHeader({ snapshot }: { snapshot: RequestData['structured'] }) {
  const [selected, setSelected] = useState<string>()
  const meta = snapshot.leading.find((entry) => entry.kind === 'meta')?.data as
    { chatId: string; chatName?: string | null } | undefined
  const chat = useFeed(() => feed.graph.nodes.find((n) => n.kind === 'chat' && n.key === meta?.chatId))
  const name = meta?.chatName?.trim() || (chat && title(chat))
  const users = snapshot.leading.filter((entry) => entry.kind === 'profile').map((entry) => entry.data as Sender)
  const user = users.find((u) => u.id === selected)
  return (
    <section className="context-header">
      {snapshot.system && <ContextPreview label="系统提示词" text={snapshot.system} />}
      {meta && (
        <div>
          会话：{name && name !== meta.chatId && <>{name} </>}
          <span className="context-id">{meta.chatId}</span>
        </div>
      )}
      {users.length > 0 && (
        <div className="context-users">
          用户：
          {users.map((u, index) => (
            <Fragment key={u.id}>
              {index > 0 && '、'}
              <button
                aria-expanded={selected === u.id}
                onClick={() => setSelected(selected === u.id ? undefined : u.id)}
              >
                {u.displayName || u.username || u.id}
              </button>
            </Fragment>
          ))}
        </div>
      )}
      {user && (
        <div className="profile-info">
          <strong>{user.displayName}</strong>
          {user.username && <span>@{user.username}</span>}
          <span className="context-id">{user.id}</span>
          {user.role && (
            <span>{user.role === 'owner' ? '群主' : user.role === 'admin' ? '管理员' : user.role}</span>
          )}
          {user.tag && <span>{user.tag}</span>}
          {user.isBot && <span>机器人</span>}
        </div>
      )}
    </section>
  )
}

function Windowed<T>({ items, render }: { items: T[]; render: (v: T, index: number) => ReactNode }) {
  const [limit, setLimit] = useState(50)
  const start = Math.max(0, items.length - limit)
  return (
    <>
      {start > 0 && (
        <button className="link more" onClick={() => setLimit(limit + 100)}>
          加载更早的记录（剩余 {start}）
        </button>
      )}
      {items.slice(start).map((e, i) => render(e, start + i))}
    </>
  )
}

const chatLayout = () => localStorage.getItem('inspector.chatLayout') ?? 'auto'

export function Context({ node }: { node: Item }) {
  const [layout, setLayout] = useState(chatLayout)
  useEffect(() => setLayout(chatLayout()), [])
  const [mode, setMode] = useState('structured')
  const result = usePage(node, 'context')
  const options = useRef<HTMLDivElement>(null)
  const positioned = useRef<string>(null)
  const loaded = result.data != null
  useLayoutEffect(() => {
    if (!loaded || positioned.current === mode) return
    const panel = options.current?.closest<HTMLElement>('.panel-body')
    if (!panel) return
    panel.scrollTop = panel.scrollHeight
    positioned.current = mode
  }, [loaded, mode])

  return (
    <Load result={result}>
      {(request) => {
        if (!request) return <Empty>此实例尚未发起推理请求</Empty>
        const { structured: s, rendered: r } = request
        return (
          <>
            <div ref={options} className="row context-options">
              <TabList size="small" selectedValue={mode} onTabSelect={(_, d) => setMode(String(d.value))}>
                <Tab value="structured">框架维护的上下文</Tab>
                <Tab value="rendered">模型收到的上下文</Tab>
              </TabList>
              <Select
                size="small"
                aria-label="消息布局"
                value={layout}
                onChange={(e) => {
                  localStorage.setItem('inspector.chatLayout', e.target.value)
                  setLayout(e.target.value)
                }}
              >
                <option value="auto">自动布局</option>
                <option value="left">全部靠左</option>
                <option value="split">左右分列</option>
              </Select>
            </div>
            {mode === 'structured' ? (
              <>
                <ContextHeader snapshot={s} />
                {s.checkpoint && (
                  <ContextPreview label="压缩纪要" text={s.checkpoint.summary}>
                    <MessageText text={s.checkpoint.summary} />
                  </ContextPreview>
                )}
                <div className="conversation" data-layout={layout} key="structured">
                  <Windowed items={s.entries} render={(e) => <ContextEntry node={node} key={e.seq} entry={e} />} />
                </div>
                {s.trailingData && <ContextPreview label="尾部数据" text={s.trailingData} />}
                {s.trailingPrompt && <ContextPreview label="尾部提示词" text={s.trailingPrompt} />}
              </>
            ) : (
              <>
                <div className="settings-list">
                  <SettingsExpander header="System" icon={<DocumentTextRegular />}>
                    <Code value={r.system} />
                  </SettingsExpander>
                  <SettingsExpander header={'Tools (' + r.tools.length + ')'} icon={<WrenchRegular />}>
                    <Code value={r.tools} />
                  </SettingsExpander>
                </div>
                <div className="conversation" data-layout={layout} key="rendered">
                  <Windowed
                    items={r.messages}
                    render={(_, i) => <RenderedMessage key={i} messages={r.messages} index={i} />}
                  />
                </div>
              </>
            )}
            <Raw
              label={mode === 'structured' ? '完整快照 JSON' : '完整 LlmCall JSON'}
              value={mode === 'structured' ? s : r}
            />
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
  const [archive, set] = useState<string>()
  if (archive)
    return (
      <>
        <Button onClick={() => set(undefined)}>返回信箱</Button>
        <h3>{archive}</h3>
        <ArchivedSteps key={archive} node={{ ...node, key: archive }} />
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
                    <button className="link" onClick={() => set(id)}>
                      活动轨迹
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
