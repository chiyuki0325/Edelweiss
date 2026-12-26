import { useEffect, useRef, useState, useSyncExternalStore } from 'react'
import { mergeAdapters } from './protocol'
import type { ActivityPreview, Frame, Graph, Item, Page, Pages, Task, Update, RuntimeEvent } from './protocol'

type Target = { agentId: string } | { chatId: string }
function target(node?: Item): Target | undefined {
  if (node?.kind === 'chat') return { chatId: node.key }
  if (node?.kind === 'agent' || node?.kind === 'task') return { agentId: node.key }
}

//region 连接与订阅

class Feed {
  graph: Graph = { nodes: [], edges: [] }
  status = '连接中'
  ready?: string
  private calls = new Map<string, RuntimeEvent>()
  private taskCalls = new Map<number, RuntimeEvent>()
  previews: Record<string, ActivityPreview> = {}
  private activity = new Map<string, number>()
  private socket?: WebSocket
  private focus?: Item
  private observers = new Set<() => void>()
  private events = new Set<(update: Update) => void>()
  private nextToken = 0
  private reports = new Map<number, { subscribe: () => void; receive: (data: unknown) => void }>()

  report(report: ReportName, params: ReportOptions, receive: (data: unknown) => void) {
    const token = ++this.nextToken
    const send = (type: string) => {
      if (this.socket?.readyState === WebSocket.OPEN)
        this.socket.send(JSON.stringify({ type, report, token, ...params }))
    }
    const subscribe = () => send('subscribe')
    this.reports.set(token, { subscribe, receive })
    subscribe()
    return () => {
      this.reports.delete(token)
      send('unsubscribe')
    }
  }
  refreshSystem() {
    if (this.socket?.readyState === WebSocket.OPEN)
      this.socket.send(JSON.stringify({ type: 'refresh', report: 'system' }))
  }

  private change() {
    this.observers.forEach((f) => f())
  }
  watch = (fn: () => void) => {
    this.observers.add(fn)
    return () => {
      this.observers.delete(fn)
    }
  }
  listen(fn: (u: Update) => void) {
    this.events.add(fn)
    return () => {
      this.events.delete(fn)
    }
  }
  private send(type: string, node?: Item) {
    const key = target(node)
    if (key && this.socket?.readyState === WebSocket.OPEN) this.socket.send(JSON.stringify({ type, ...key }))
  }
  select(node?: Item) {
    this.send('unsubscribe', this.focus)
    this.calls.clear()
    this.taskCalls.clear()
    this.focus = node
    this.ready = undefined
    this.send('subscribe', node)
    this.change()
  }
  connect() {
    let stopped = false
    let timer = 0
    const open = () => {
      const ws = new WebSocket(new URL('api/events', location.href).href.replace(/^http/, 'ws'))
      this.socket = ws
      ws.onopen = () => {
        this.status = '已连接'
        this.reports.forEach((r) => r.subscribe())
        this.send('subscribe', this.focus)
        this.change()
      }
      ws.onmessage = (e) => {
        if (ws === this.socket) this.receive(JSON.parse(e.data))
      }
      ws.onclose = () => {
        if (stopped) return
        this.ready = undefined
        this.previews = {}
        window.dispatchEvent(new Event('inspector-disconnected'))
        this.status = '重新连接中'
        this.change()
        timer = window.setTimeout(open, 2000)
      }
    }
    open()
    return () => {
      stopped = true
      clearTimeout(timer)
      this.socket?.close()
    }
  }
  taskCall(id: number) {
    return this.taskCalls.get(id)
  }
  private trackCall(u: Update) {
    const e = u.event
    if (!e?.callId || !u.instanceId || u.instanceId !== this.focus?.instanceId) return
    const key = e.seq + ':' + e.callId
    if (e.type === 'toolCallStarted' && e.arguments != null) this.calls.set(key, e)
    if (e.type === 'toolCallEnded') this.calls.delete(key)
    if (e.type === 'taskStarted' && e.taskId != null) {
      const call = this.calls.get(key)
      if (call) this.taskCalls.set(e.taskId, call)
    }
  }
  active(id: string) {
    return this.activity.has(id)
  }
  private light(id: string) {
    const timer = this.activity.get(id)
    if (timer) clearTimeout(timer)
    this.activity.set(
      id,
      window.setTimeout(() => {
        this.activity.delete(id)
        this.change()
      }, 750),
    )
    if (!timer) this.change()
  }
  private receive(u: Frame) {
    if (u.type === 'report') {
      if (u.token != null) this.reports.get(u.token)?.receive(u.data)
      return
    }
    if (u.activities) {
      this.previews = u.activities
      this.change()
      return
    }
    if (u.topology) {
      const graph = mergeAdapters(u.topology)
      if (this.graph.nodes.length) {
        const previous = new Map(this.graph.nodes.map((n) => [n.id, n]))
        for (const node of graph.nodes) {
          const old = previous.get(node.id)
          if (!old || old.instanceId !== node.instanceId || old.state !== node.state || old.label !== node.label)
            this.light(node.id)
        }
      }
      this.graph = graph
      this.change()
      return
    }
    if (u.type === 'subscribed') {
      const key = target(this.focus)
      if (key && ('agentId' in key ? key.agentId === u.agentId : key.chatId === u.chatId)) {
        this.ready = this.focus?.id
        this.change()
      }
      return
    }
    if (u.type === 'unsubscribed') return
    if (u.type === 'error') {
      this.status = u.message ?? '订阅失败'
      this.change()
      return
    }
    this.trackCall(u)
    if (u.agentId) {
      this.light('agent:' + u.agentId)
      if (u.event?.taskId) this.light('task:' + u.agentId + ':' + u.event.taskId)
    } else if (u.chatId) this.light('chat:' + u.chatId)
    this.events.forEach((f) => f(u))
  }
}

export const feed = new Feed()
export function useFeed<T>(get: () => T) {
  return useSyncExternalStore(feed.watch, get)
}

//endregion

//region 报表订阅

type ReportName = 'system' | 'models' | 'requests'
interface ReportOptions {
  hours?: number
  chatId?: string
  before?: number
  issues?: boolean
  refresh?: number
}

export function useReport<T, Update = T>(
  report: ReportName,
  options: ReportOptions = {},
  merge?: (previous: T | undefined, value: Update) => T,
): Result<T> & { at?: number } {
  const { hours, chatId, before, issues, refresh } = options
  const key = JSON.stringify([report, hours, chatId, before, issues])
  const [result, setResult] = useState<Result<T> & { key: string; at: number }>()
  useEffect(() => {
    let stop: (() => void) | undefined
    const sync = () => {
      stop?.()
      stop = undefined
      if (document.hidden) return
      stop = feed.report(report, { hours, chatId, before, issues }, (value) => {
        const data = value as Update & { error?: string }
        const at = Date.now()
        setResult((previous) =>
          data.error
            ? { key, at, error: data.error }
            : { key, at, data: merge ? merge(previous?.data, data) : (value as T) },
        )
      })
    }
    sync()
    document.addEventListener('visibilitychange', sync)
    return () => {
      document.removeEventListener('visibilitychange', sync)
      stop?.()
    }
  }, [report, key, hours, chatId, before, issues, refresh, merge])
  return result?.key === key ? result : {}
}

//endregion

//region 节点增量

const tasks = (list: Task[], task: Task, start: boolean) => [
  ...list.filter((t) => t.id !== task.id),
  ...(start ? [task] : []),
]

function mergeRows<T extends { id: number }>(rows: T[], incoming: T[]) {
  const merged = new Map(rows.map((row) => [row.id, row]))
  for (const row of incoming) merged.set(row.id, row)
  return [...merged.values()].sort((a, b) => b.id - a.id)
}

type Changes = { [K in Page]?: (data: Pages[K], u: Update) => Pages[K] }
const changes: Changes = {
  context: (data, u) => u.event?.request ?? data,
  info(data, u) {
    const e = u.event
    const next = { ...data }
    if (u.state) next.state = u.state
    if (u.records?.run && (!data.lastRun || u.records.run.id >= data.lastRun.id)) next.lastRun = u.records.run
    if (u.records && 'failure' in u.records) next.failure = u.records.failure ?? null
    if (e?.request) {
      next.attempt = e.request.attempt
      next.lastRequestSeq = e.request.structured.seq
      next.readUpToSeq = e.request.structured.readUpToSeq
    }
    if (e?.cacheUsage) next.cacheUsage = e.cacheUsage
    if (e?.type === 'requestCompleted' || e?.type === 'compactionCompleted') next.failure = null
    if (e?.step) {
      next.lastCompletedStepId = e.step.id
      next.hasUnfinishedToolLoop = e.step.entries.some((entry) => entry.type === 'tool_result' && entry.stillWorking)
    }
    if (e?.task) next.activeTasks = tasks(data.activeTasks, e.task, e.type === 'taskStarted')
    if (e?.type === 'compactionStarted') next.compacting = true
    if (
      e?.type === 'compactionCompleted' ||
      e?.type === 'compactionCancelled' ||
      (e?.type === 'compactionFailed' && !e.willRetry)
    )
      next.compacting = false
    if (e?.type === 'runStarted' || e?.type === 'runEnded') next.lastActiveAt = u.at
    if (e?.handledUpToSeq != null) next.handledUpToSeq = e.handledUpToSeq
    return next
  },
  chat(data, u) {
    return {
      ...data,
      scheduler: u.event?.scheduler ?? data.scheduler,
      title: u.event?.mutation?.title ?? data.title,
    }
  },
  steps(data, u) {
    const records = u.records
    const step = u.event?.step ?? records?.abortedStep
    if (!step && !records) return data
    const run = records?.run
    const abnormal = run?.endReason && run.endReason !== 'COMPLETED' && run.failedRequestId == null
    const issues = records?.requests?.filter((r) => ['FAILED', 'RETRIED', 'INTERRUPTED'].includes(r.status)) ?? []
    if (records?.discardPending && run?.endedAt) {
      const start = Date.parse(run.startedAt)
      const end = Date.parse(run.endedAt)
      const steps = data.steps.filter((s) => {
        const at = Date.parse(s.stepStartedAt)
        return s.status !== 'PENDING' || at < start || at > end
      })
      data = { ...data, steps }
    }
    if (!step && !abnormal && !issues.length && !records?.errors?.length) return data
    const rows = step
      ? [step, ...data.steps.filter((s) => s.seq !== step.seq)].sort((a, b) => b.seq - a.seq)
      : data.steps
    const nextBefore = rows.length > 25 ? rows[24].seq : data.nextBefore
    const boundary = nextBefore == null ? undefined : rows.find((s) => s.seq === nextBefore)
    const from = boundary ? Date.parse(boundary.stepStartedAt) : -Infinity
    return {
      steps: rows.slice(0, 25),
      nextBefore,
      issues: mergeRows(data.issues, issues).filter((r) => Date.parse(r.startedAt) >= from).slice(0, 25),
      errors: mergeRows(data.errors, records?.errors ?? []).filter((e) => Date.parse(e.at) >= from).slice(0, 25),
      runs: mergeRows(data.runs, abnormal ? [run] : []).filter((r) => Date.parse(r.endedAt ?? r.startedAt) >= from).slice(0, 25),
    }
  },
  runs(data, u) {
    const records = u.records
    if (!records) return data
    const run = records.run
    let rows = data.runs
    if (run) {
      const previous = rows.find((r) => r.id === run.id)
      const current = { requests: [], errors: [], ...previous, ...run }
      rows = mergeRows(rows, [current])
    }
    rows = rows.map((row) => {
      const requests = records.requests?.filter((r) => r.runId === row.runId) ?? []
      const errors = records.errors?.filter((e) => e.runId === row.runId) ?? []
      if (!requests.length && !errors.length) return row
      return {
        ...row,
        requests: mergeRows(row.requests, requests).reverse(),
        errors: mergeRows(row.errors, errors),
      }
    })
    return { runs: rows.slice(0, 25), nextBefore: rows.length > 25 ? rows[24].id : data.nextBefore }
  },
  tasks(data, u) {
    const task = u.event?.task
    if (!task) return data
    const start = u.event?.type === 'taskStarted'
    return {
      active: tasks(data.active, task, start),
      completed: start ? data.completed : tasks(data.completed, task, true),
    }
  },
  mailbox(data, u) {
    const message = u.event?.message
    if (message && !data.messages.some((m) => m.id === message.id))
      return { ...data, messages: [...data.messages, message] }
    if (u.type === 'created' && u.agentId && !data.children.includes(u.agentId))
      return { ...data, children: [...data.children, u.agentId] }
    return data
  },
}

function relevant(n: Item, u: Update) {
  if (n.kind === 'chat') return !u.agentId && u.chatId === n.key
  return n.key === u.agentId && (!n.instanceId || n.instanceId === u.instanceId)
}

//endregion

//region 初始状态与实时更新

interface Result<T> {
  data?: T
  error?: string
}
export type PageResult<K extends Page> = Result<Pages[K]> & { reload: () => void }

export function usePage<K extends Page>(node: Item, page: K, before?: number, enabled = true) {
  const [result, setResult] = useState<Result<Pages[K]>>({})
  const [retry, setRetry] = useState(0)
  const previousPath = useRef<string>(undefined)
  const ready = useFeed(() => (target(node) ? feed.ready === node.id : feed.status === '已连接'))
  const { id, key, instanceId } = node
  useEffect(() => {
    if (!ready || !enabled) return
    const controller = new AbortController()
    const resource = page === 'client' || page === 'adapter' || page === 'chat' ? page + 's' : 'agents'
    const subpath = ['client', 'adapter', 'chat', 'info'].includes(page) ? '' : '/' + page
    const path = 'api/' + resource + '/' + encodeURIComponent(key) + subpath + (before ? '?before=' + before : '')
    const apply = changes[page]
    const pending: Update[] = []
    let loaded = false
    const off = feed.listen((u) => {
      if (before || u.event?.type === 'requestDelta') return
      if (!(page === 'mailbox' && u.parentId === key) && !relevant(node, u)) return
      if (u.records?.unavailable && (page === 'info' || page === 'steps' || page === 'runs')) {
        setRetry((i) => i + 1)
        return
      }
      if (!apply) return
      if (!loaded) pending.push(u)
      else
        setResult((prev) => {
          if (prev.data === undefined) return prev
          const data = apply(prev.data, u)
          return data === prev.data ? prev : { data }
        })
    })
    if (previousPath.current !== path) setResult({})
    previousPath.current = path
    fetch(path, { signal: controller.signal })
      .then(async (res) => {
        if (!res.ok) throw Error(res.status === 404 ? '此节点已离开运行拓扑' : '读取失败 HTTP ' + res.status)
        let data: Pages[K] = await res.json()
        if (controller.signal.aborted) return
        if (apply) for (const u of pending) data = apply(data, u)
        pending.length = 0
        loaded = true
        setResult({ data })
      })
      .catch((err) => {
        loaded = true
        if (!controller.signal.aborted) setResult({ error: err.message })
      })
    return () => {
      off()
      controller.abort()
    }
  }, [ready, id, key, instanceId, page, before, retry, enabled])
  return { ...result, reload: () => setRetry((i) => i + 1) }
}

//endregion
