//region 运行拓扑

export type Kind = 'client' | 'adapter' | 'chat' | 'agent' | 'task' | 'group'
export interface Item {
  id: string
  kind: Kind
  key: string
  label: string
  state: string | null
  instanceId: string | null
  taskId: number | null
  modelName?: string | null
  compacting?: boolean | null
  connectedAtMs?: number | null
  sessionCount?: number | null
  lastMessageAtMs?: number | null
  pendingMessages?: number | null
  failure?: string | null
  debounceWindow?: { startMs: number; endMs: number } | null
  members?: string[]
  expanded?: boolean
}
export type Trigger = { seq?: number | null } & (
  | { kind: 'message'; isMentioned: boolean; isReplied: boolean; isAssociatedChannelPost: boolean }
  | { kind: 'taskCompleted'; taskId: number }
  | { kind: 'mail'; messageId: number }
  | { kind: 'runtime'; type: string }
  | { kind: 'subagentStarted'; childId: string }
  | { kind: 'other' }
)

export function triggerLabels(triggers: Trigger[]) {
  const labels = new Set<string>()
  for (const trigger of triggers) {
    switch (trigger.kind) {
      case 'message':
        if (trigger.isMentioned) labels.add('被 @')
        if (trigger.isReplied) labels.add('被回复')
        if (trigger.isAssociatedChannelPost) labels.add('关联频道帖')
        if (!trigger.isMentioned && !trigger.isReplied && !trigger.isAssociatedChannelPost) labels.add('新消息')
        break
      case 'taskCompleted':
        labels.add('任务完成')
        break
      case 'mail':
        labels.add('子代理来信')
        break
      case 'runtime':
        labels.add(trigger.type === 'task_still_running' ? '任务心跳' : '运行事件')
        break
      case 'subagentStarted':
        labels.add('子代理启动')
        break
      default:
        labels.add('其他触发')
    }
  }
  return [...labels]
}

export interface Link {
  triggers?: Trigger[]
  from: string
  to: string
  kind: string
}
export interface Graph {
  nodes: Item[]
  edges: Link[]
}

export function primaryChat(node: Item, graph: Graph) {
  if (node.kind !== 'agent' || node.label !== 'CHAT') return
  const chatId = graph.edges.find((e) => e.kind === 'primary' && e.to === node.id)?.from
  return graph.nodes.find((n) => n.id === chatId)
}

export function mergeAdapters(graph: Graph): Graph {
  const chats = new Map(graph.edges.filter((e) => e.kind === 'adapter').map((e) => [e.from, e.to]))
  return {
    nodes: graph.nodes.filter((n) => n.kind !== 'adapter'),
    edges: graph.edges.filter((e) => e.kind !== 'adapter').map((e) => ({ ...e, to: chats.get(e.to) ?? e.to })),
  }
}

//endregion

//region 节点数据

export interface Step {
  id: number
  seq: number
  status: string
  stepStartedAt: string
  committedAt: string | null
  inputTokens: number
  outputTokens: number
  modelName: string
  entries: { type: string; content: Content[]; callId?: string; stillWorking?: boolean }[]
}
export interface Content {
  index?: number
  type: string
  name?: string
  text?: string
  language?: string
  refusal?: string
  callId?: string
  arguments?: unknown
  children?: Content[]
  target?: string
  url?: string
  title?: string
  description?: string
  altText?: string
  messages?: { senderName: string; content: Content[] }[]
}
export interface Task {
  id: number
  toolName: string
  startedAt: string
  status?: string
  liveSummary?: string
  finalSummary?: string
  metadata?: { original_motivation?: string; intention?: string }
  completedAt?: string | null
  outputPath?: string | null
}
export interface Mail {
  id: number
  seq: number
  from: string
  to: string
  type: string
  content: string
  at: string
}
export interface Sender {
  username?: string | null
  isBot: boolean
  displayName: string
  id: string
  tag?: string | null
  role?: string | null
}
export interface Attachment {
  type: string
  fileName?: string
  file_name?: string
  path?: string
  fallbackEmoji?: string
  altText?: string
}
interface ChatText {
  content: Content[]
  sender?: Sender
}
type ServiceAction =
  | { type: 'members_joined'; members: Sender[] }
  | { type: 'member_left'; member: Sender }
  | { type: 'mute_changed'; member?: Sender | null; muted: boolean; durationSeconds?: number | null }
  | { type: 'member_role_changed'; member: Sender; role: string }
  | { type: 'chat_renamed'; newTitle: string }
  | { type: 'chat_photo_changed' | 'chat_photo_deleted' }
  | { type: 'message_pinned'; messageId: string }

export interface ChatRecord {
  seq: number
  type: string
  receivedAt: string
  occurredAt: string
  deletedAt?: string | null
  user?: Sender
  previousUser?: Sender
  currentUser?: Sender
  message?: ChatText & {
    messageId: string
    isMyself: boolean
    attachments: (Attachment | null)[]
    replyToMessageId?: string
    replyQuoteText?: string
    forwardInfo?: { sender?: Sender; senderName?: string }
  }
  replyTarget?: ChatText
  messageId?: string
  sender?: Sender
  content?: Content[]
  attachments?: (Attachment | null)[]
  service?: { actor?: Sender; action: ServiceAction }
  pinnedMessage?: ChatText
  reaction?: { sender?: Sender; messageId: string; emoji: string; count: number }
}
export interface Usage {
  inputTokens: number
  outputTokens: number
  cacheReadTokens: number | null
}
export interface CacheUsage {
  latest: Usage | null
  cacheReadTokens: number
  measuredInputTokens: number
}
export const percent = (read: number | null | undefined, total: number | undefined) =>
  read == null || !total ? '未上报' : ((read / total) * 100).toFixed(1) + '%'
export interface RequestRecord {
  runId: string | null
  id: number
  agentId: string | null
  modelName: string
  modelKey: string
  attempt: number
  purpose: 'AGENT' | 'COMPACTION' | 'DIRECT'
  startedAt: string
  endedAt: string | null
  status: 'PENDING' | 'FAILED' | 'RETRIED' | 'COMPLETED' | 'CANCELLED' | 'INTERRUPTED'
  finishReason: string | null
  inputTokens: number | null
  outputTokens: number | null
  cacheReadTokens: number | null
  cacheCreationTokens: number | null
  error: { type: string; message: string; status?: number; responseBody?: string; stackTrace: string } | null
}

export interface AgentError {
  runId: string | null
  id: number
  at: string
  source: 'tool' | 'validation' | 'hook' | 'compaction'
  subject: string
  callId: string | null
  error: NonNullable<RequestRecord['error']>
}

export interface RunRecord {
  id: number
  runId: string
  startedAt: string
  endedAt: string | null
  triggers: Trigger[]
  endReason: 'COMPLETED' | 'FAILED' | 'INTERRUPTED' | 'STOPPED' | 'MAX_STEPS' | null
  failedRequestId: number | null
  error: RequestRecord['error']
}

export interface RunDetails extends RunRecord {
  requests: RequestRecord[]
  errors: AgentError[]
}

export interface AgentInfo {
  lastRun: RunRecord | null
  failure: RequestRecord | null
  cacheUsage: CacheUsage
  state: string
  model: string
  modelName: string
  contextWindowTokens: number
  maxContextTokens: number | null
  lastActiveAt: string
  pool: string
  chatId: string
  parentId: string | null
  evictable: boolean
  persistJournal: boolean
  compacting: boolean
  lastCompletedStepId: number | null
  lastRequestSeq: number | null
  attempt: number | null
  hasUnfinishedToolLoop: boolean
  readUpToSeq: number
  handledUpToSeq: number
  activeTasks: Task[]
  tools: { name: string; description: string; parameters: unknown }[]
}
export interface RequestData {
  attempt: number
  structured: {
    seq: number
    startedAt: string
    estimatedTokens: number
    readUpToSeq: number
    system: string
    leading: Entry[]
    checkpoint: { summary: string; cutoffSeq: number } | null
    entries: Entry[]
    trailingData: string | null
    trailingPrompt: string | null
  }
  rendered: {
    system: string
    input: (
      | { type: 'message'; role: string; content: Content[] }
      | { type: 'reasoning'; summary?: Content[]; content?: Content[] }
      | { type: 'function_call'; call_id: string; name: string; arguments: string }
      | { type: 'function_call_output'; call_id: string; output: string | Content[] }
    )[]
    tools: AgentInfo['tools']
  }
}
export interface Entry {
  seq: number
  kind: string
  data: unknown
}
export interface Scheduler {
  holds: string[]
  runInFlight: boolean
  debounceWaiting: boolean
  pending: Trigger[]
  runTriggers: Trigger[]
  active: Trigger[]
  carriedOver: Trigger[]
}
export interface ChatInfo {
  chatId: string
  title: string | null
  platform: string
  agentId: string
  scheduler: Scheduler
}
export interface Pages {
  info: AgentInfo
  chat: ChatInfo
  client: { platform: string; running: boolean; connected: boolean; chatIds: string[] }
  adapter: { platform: string; adapter: string; chatId: string; capabilities: string[] }
  steps: {
    steps: Step[]
    issues: RequestRecord[]
    errors: AgentError[]
    runs: RunRecord[]
    nextBefore: number | null
  }
  runs: { runs: RunDetails[]; nextBefore: number | null }
  context: RequestData | null
  tasks: { active: Task[]; completed: Task[] }
  mailbox: { children: string[]; messages: Mail[] }
}
export type Page = keyof Pages
//endregion

//region 运行事件

export interface RuntimeEvent {
  reasons?: Trigger[]
  type: string
  seq?: number
  attempt?: number
  model?: string
  usage?: Usage
  cacheUsage?: CacheUsage
  request?: RequestData
  delta?: { type: string; text?: string; index?: number; name?: string; argumentsDelta?: string }
  step?: Step
  taskId?: number
  task?: Task
  message?: Mail
  scheduler?: Scheduler
  mutation?: { title: string | null }
  cutoffSeq?: number
  handledUpToSeq?: number
  toolName?: string
  callId?: string
  arguments?: unknown
  content?: Content[]
  durationMs?: number
  reason?: string
  error?: string
  isError?: boolean
  willRetry?: boolean
}
export interface Update {
  type: string
  chatId?: string
  agentId?: string
  parentId?: string
  instanceId?: string
  at: string
  state?: string
  records?: {
    run?: RunRecord
    abortedStep?: Step
    discardPending?: boolean
    unavailable?: boolean
    failure?: RequestRecord | null
    requests?: RequestRecord[]
    errors?: AgentError[]
  }
  event?: RuntimeEvent
}
export interface ActivityPreview {
  kind: 'reasoning' | 'text' | 'preparing' | 'tool'
  text: string
  toolName: string | null
  count: number
}
export type Frame = Update & {
  topology?: Graph
  activities?: Record<string, ActivityPreview>
  message?: string
  token?: number
  data?: unknown
}

//endregion

//region 显示名称与格式

export const kindNames: Record<Kind, string> = {
  client: '客户端',
  adapter: '适配器',
  chat: '会话',
  agent: 'Agent',
  task: '后台任务',
  group: '不活跃的 Agent',
}
export const platformNames: Record<string, string> = {
  telegram: 'Telegram',
  onebot: 'QQ OneBot',
  qqbot: 'QQ 官方机器人',
}
export const adapterNames: Record<string, string> = {
  TelegramAdapter: 'Telegram 私聊',
  TelegramGroupAdapter: 'Telegram 群聊',
  OneBotAdapter: 'QQ 私聊（OneBot）',
  OneBotGroupAdapter: 'QQ 群聊（OneBot）',
  QQBotAdapter: 'QQ 官方机器人',
}
export const capabilityNames: Record<string, string> = {
  history: '查询历史消息',
  reaction: '发送表情回应',
  typing: '发送输入状态',
  typingPoll: '轮询对方输入状态',
  instantView: '读取网页即时预览',
  platformApi: '调用平台 API',
}
const agentNames: Record<string, string> = {
  CHAT: '聊天 Agent',
  VISION: '视觉 Agent',
  SUBAGENT: '子代理',
  GENERIC: 'Agent',
}
export const title = (n: Item) => {
  if (n.kind === 'client') return platformNames[n.key] ?? n.key
  if (n.kind === 'chat' && (!n.label || n.label === n.key)) {
    if (n.key.startsWith('telegram:')) return n.key.startsWith('telegram:-') ? 'Telegram 群聊' : 'Telegram 私聊'
    return n.key.startsWith('onebot:private:') || n.key.startsWith('qqbot:c2c:') ? 'QQ 私聊' : 'QQ 群聊'
  }
  if (n.kind === 'agent') return agentNames[n.label] ?? n.label
  if (n.kind === 'task') return n.label + ' #' + n.taskId
  return n.label
}
export function subtitle(n: Item) {
  if (n.kind === 'group') return n.members?.length + ' 个视觉 Agent'
  if (n.kind === 'client') return '平台客户端'
  if (n.kind === 'adapter') return n.label.includes('Group') || n.key.startsWith('qqbot:group:') ? '群组适配器' : '私聊适配器'
  if (n.kind === 'agent' && n.label === 'VISION') return 'media:' + n.key.split(':').at(-1)?.slice(-12)
  if (n.kind === 'task') return '后台任务'
  return n.key
}
const states: Record<string, string> = {
  CONNECTED: '已连接',
  DISCONNECTED: '已断开',
  STOPPED: '已停止',
  ONLINE: '在线',
  OFFLINE: '离线',
  REASONING: '推理中',
  ACTING: '执行中',
  AFTER_STEP: '收尾中',
  IDLE: '空闲',
  RUNNING: '运行中',
  COMPLETED: '已完成',
  FAILED: '失败',
  ABORTED: '已中止',
  KILLED: '已终止',
  INTERRUPTED: '已中断',
  PENDING: '待完成',
}
export const stateName = (s: string) => states[s] ?? s
export const busy = (s: string | null) =>
  ['ACTING', 'REASONING', 'AFTER_STEP', 'RUNNING', 'PENDING'].includes(s ?? '')
export const time = (iso?: string | null) =>
  iso ? new Date(iso).toLocaleTimeString('zh-CN', { hour12: false }) : '—'
export const num = (n?: number | null) => (n == null ? '—' : n.toLocaleString('en-US'))
export const contentText = (blocks: Content[] = []): string =>
  blocks
    .map((c) => c.text ?? c.refusal ?? c.name ?? (c.children ? contentText(c.children) : '[' + c.type + ']'))
    .join('')

//endregion
