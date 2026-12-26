import { useState, type ReactNode } from 'react'
import { DocumentTextRegular, PinRegular, WrenchRegular } from '@fluentui/react-icons'
import { AttachmentLabel, MessageLink, MessageText } from './MessageContent'
import { Contents, StepRow } from './Activity'
import { isJson, JsonText } from './JsonText'
import { ToolIcon } from './tools'
import { Code, Fold, Raw, Status } from './ui'
import {
  contentText,
  time,
  title,
  type Attachment,
  type ChatRecord,
  type Content,
  type Entry,
  type Item,
  type Mail,
  type RequestData,
  type Step,
  type Task,
} from './protocol'

type Message = RequestData['rendered']['messages'][number]

//region 气泡和服务提示

function Bubble({
  name,
  tag,
  senderRole,
  outgoing,
  mail,
  at,
  messageId,
  children,
  details,
}: {
  name: string
  tag?: string
  senderRole?: string | null
  outgoing?: boolean
  mail?: boolean
  at?: string
  messageId?: string
  children: ReactNode
  details: ReactNode
}) {
  const [open, setOpen] = useState(false)
  return (
    <details
      className={'message-row' + (outgoing ? ' outgoing' : '')}
      open={open}
      onToggle={(e) => setOpen(e.currentTarget.open)}
    >
      <summary>
        <div className={mail ? 'bubble agent-mail' : 'bubble'}>
          <div className="bubble-meta">
            <span className="bubble-sender">
              <strong>{name}</strong>
              {tag && (
                <span className="sender-tag" data-role={senderRole}>
                  {tag}
                </span>
              )}
            </span>
            {(at || messageId) && (
              <small>
                {at && <time title={new Date(at).toLocaleString()}>{time(at)}</time>}
                {messageId && <span title="消息 ID">#{messageId}</span>}
              </small>
            )}
          </div>
          <div className="bubble-text">{children}</div>
        </div>
      </summary>
      {open && <div className="bubble-details">{details}</div>}
    </details>
  )
}

function Notice({ children, data }: { children: ReactNode; data: unknown }) {
  const [open, setOpen] = useState(false)
  return (
    <details className="chat-notice" open={open} onToggle={(e) => setOpen(e.currentTarget.open)}>
      <summary>{children}</summary>
      {open && <Code value={data} />}
    </details>
  )
}

function serviceText(record: ChatRecord) {
  const actor = record.service?.actor
  const action = record.service?.action
  const who = actor?.displayName ? actor.displayName + ' ' : ''
  switch (action?.type) {
    case 'message_pinned': {
      const text = contentText(record.pinnedMessage?.content).trim().replace(/\s+/g, ' ')
      const preview = Array.from(text)
      return (
        <>
          <PinRegular />
          {who}置顶了
          {text
            ? '「' + preview.slice(0, 48).join('') + (preview.length > 48 ? '…' : '') + '」'
            : '消息 #' + action.messageId}
        </>
      )
    }
    case 'members_joined': {
      const names = action.members.map((m) => m.displayName).join('、')
      return actor && !action.members.some((m) => m.id === actor.id)
        ? who + '邀请 ' + names + ' 加入了群聊'
        : names + ' 加入了群聊'
    }
    case 'member_left':
      return actor && actor.id !== action.member.id
        ? who + '移除了 ' + action.member.displayName
        : action.member.displayName + ' 离开了群聊'
    case 'mute_changed': {
      if (!action.member) return who + (action.muted ? '开启了全员禁言' : '关闭了全员禁言')
      const duration = action.durationSeconds ? ' ' + action.durationSeconds + ' 秒' : ''
      return action.muted
        ? who + '禁言了 ' + action.member.displayName + duration
        : who + '解除了 ' + action.member.displayName + ' 的禁言'
    }
    case 'member_role_changed': {
      const role = action.role === 'admin' ? '管理员' : action.role === 'member' ? '普通成员' : action.role === 'owner' ? '群主' : action.role
      return who + '将 ' + action.member.displayName + ' 设为' + role
    }
    case 'chat_renamed':
      return who + '将群名改为「' + action.newTitle + '」'
    case 'chat_photo_changed':
      return who + '更新了群头像'
    case 'chat_photo_deleted':
      return who + '移除了群头像'
    default:
      return '群聊服务消息'
  }
}

function TextBlocks({ items, raw = false, files }: {
  items: Content[]
  raw?: boolean
  files?: (Attachment | null)[]
}) {
  if (!raw && items.every((part) => part.type === 'text')) return <MessageText text={contentText(items)} />
  return items.map((part, i) => {
    const nested = part.children?.length ? <TextBlocks items={part.children} raw /> : part.text
    switch (part.type) {
      case 'text':
        if (raw) return part.text
        return <MessageText key={i} text={part.text} inline />
      case 'command':
        return (
          <code key={i}>
            /{part.name}
            {part.target && '@' + part.target}
          </code>
        )
      case 'pre':
        return (
          <pre key={i}>
            {part.text && (/^jsonc?$/i.test(part.language ?? '') || isJson(part.text)) ? (
              <JsonText text={part.text} />
            ) : (
              part.text
            )}
          </pre>
        )
      case 'code':
        return <code key={i}>{part.text}</code>
      case 'bold':
        return <strong key={i}>{nested}</strong>
      case 'italic':
        return <em key={i}>{nested}</em>
      case 'strikethrough':
        return <del key={i}>{nested}</del>
      case 'underline':
        return <u key={i}>{nested}</u>
      case 'blockquote':
        return <blockquote key={i}>{nested}</blockquote>
      case 'link':
        return (
          <MessageLink key={i} href={part.url}>
            {nested || part.url}
          </MessageLink>
        )
      case 'mention':
        return (
          <span className="chat-link" key={i} title={part.url}>
            {nested || part.url}
          </span>
        )
      case 'link_preview':
        return (
          <blockquote key={i}>
            {part.title || part.url}
            {part.description && '\n' + part.description}
          </blockquote>
        )
      case 'forward':
        return part.messages?.map((m, j) => (
          <blockquote key={i + '-' + j}>
            <b>{m.senderName}</b>
            {'\n'}
            <TextBlocks items={m.content} />
          </blockquote>
        ))
      case 'attachment_ref': {
        const file = part.index != null && files?.[part.index]
        return file ? <AttachmentLabel key={i} file={file} /> : '[Attachment]'
      }
      case 'image':
        return <AttachmentLabel key={i} file={{ type: 'photo' }} />
      default:
        return nested ?? part.altText ?? part.refusal ?? '[' + part.type + ']'
    }
  })
}

function Attachments({ files }: { files?: Attachment[] }) {
  return files?.map((file, i) => <AttachmentLabel key={i} file={file} />)
}

//endregion

//region 结构化上下文

function userUpdateText({ previousUser: before, currentUser: after }: ChatRecord) {
  const summary = (before?.displayName || after?.displayName || after?.id || '用户') + ' 更新了资料'
  if (!before || !after) return summary

  const changes: string[] = []
  function change(label: string, from?: string | null, to?: string | null) {
    if (from !== to) changes.push(`${label} ${from || '无'} → ${to || '无'}`)
  }
  const field = (value?: string | null) => value?.trim() || undefined
  function role(value?: string | null) {
    const name = field(value)
    return name === 'owner' ? '群主' : name === 'admin' ? '管理员' : name
  }
  change('昵称', before.displayName, after.displayName)
  change('用户名', field(before.username), field(after.username))
  change('头衔', field(before.tag), field(after.tag))
  change('角色', role(field(before.role)), role(field(after.role)))
  return changes.length ? summary + '：' + changes.join('，') : summary
}

function ChatEntry({ record }: { record: ChatRecord }) {
  if (record.type === 'user_updated') return <Notice data={record}>{userUpdateText(record)}</Notice>
  const { message, replyTarget, reaction } = record
  const deleted = record.type === 'message_deleted' || record.type === 'blocked_message' || record.deletedAt
  if (deleted) return <Notice data={record}>消息已删除</Notice>
  if (record.type === 'service') return <Notice data={record}>{serviceText(record)}</Notice>
  if (reaction)
    return (
      <Notice data={record}>
        {reaction.sender?.displayName} {reaction.count < 0 ? '撤回了' : '添加了'}回应 {reaction.emoji}　#
        {reaction.messageId}
      </Notice>
    )
  if (message || record.type === 'message_edited') {
    const sender = message?.sender ?? record.sender
    const role = sender?.role === 'owner' ? '群主' : sender?.role === 'admin' ? '管理员' : undefined
    const quote = message?.replyQuoteText || contentText(replyTarget?.content)
    const forward = message?.forwardInfo
    const items = message?.content ?? record.content ?? []
    const files = message?.attachments ?? record.attachments
    const referenced = new Set(items.filter(part => part.type === 'attachment_ref').map(part => part.index))
    return (
      <Bubble
        name={sender?.displayName ?? '用户'}
        tag={sender?.tag?.trim() || role}
        senderRole={sender?.role}
        outgoing={message?.isMyself}
        messageId={message?.messageId ?? record.messageId}
        at={record.occurredAt ?? record.receivedAt}
        details={<Code value={record} />}
      >
        {forward && (
          <small className="forward">
            转发自 {forward.sender?.displayName ?? forward.senderName ?? '匿名用户'}
          </small>
        )}
        {(quote || message?.replyToMessageId) && (
          <blockquote>
            {replyTarget?.sender && (
              <strong>
                {replyTarget.sender.displayName}
                {'\n'}
              </strong>
            )}
            {quote || '回复 #' + message?.replyToMessageId}
          </blockquote>
        )}
        <TextBlocks items={items} files={files} />
        <Attachments files={files?.filter((file, i): file is Attachment => file !== null && !referenced.has(i))} />
        {record.type === 'message_edited' && <small>　已编辑</small>}
      </Bubble>
    )
  }
  return <Notice data={record}>{record.user?.displayName} 用户资料</Notice>
}

function sentMessage(result?: Content[]): { messageId?: string } | undefined {
  const text = result?.find((part) => part.type === 'text')?.text
  if (!text) return
  try {
    const data = JSON.parse(text)
    if (data?.ok === true) return { messageId: data.message_id }
  } catch {
    return
  }
}

function AgentEntry({ step, node }: { step: Step; node: Item }) {
  const output = step.entries.filter((e) => e.type === 'assistant').flatMap((e) => e.content)
  const results = step.entries.filter((e) => e.type === 'tool_result')
  const calls = output.filter((p) => p.type === 'tool_call')
  const text = output.filter((p) => p.type === 'text' || p.type === 'refusal')
  const details = (call?: Content) => (
    <>
      <Contents
        items={call ? output.filter((c) => c.type !== 'tool_call' || c === call) : output}
        results={results}
      />
      <Raw value={step} />
    </>
  )
  if (!calls.length && text.length)
    return (
      <Bubble
        outgoing
        name={node.label === 'CHAT' ? '内部独白' : title(node)}
        at={step.committedAt ?? step.stepStartedAt}
        details={details()}
      >
        <TextBlocks items={text} />
      </Bubble>
    )
  if (!calls.length)
    return (
      <div className="context-tool">
        <StepRow step={step} />
      </div>
    )

  const parts: ({ call: Content; messageId?: string } | Content[])[] = []
  for (const call of calls) {
    const isMessage = call.name === 'send_message' || call.name === 'message_agent'
    const sent = isMessage && sentMessage(results.find((r) => r.callId === call.callId)?.content)
    if (sent) {
      parts.push({ call, messageId: sent.messageId })
    } else {
      const previous = parts.at(-1)
      if (Array.isArray(previous)) previous.push(call)
      else parts.push([call])
    }
  }
  return (
    <>
      {parts.map((part) => {
        if (Array.isArray(part))
          return (
            <div className="context-tool" key={part[0].callId}>
              <StepRow step={step} visibleCalls={part} />
            </div>
          )
        const { call, messageId } = part
        const args = call.arguments as {
          text?: string
          message?: string
          reply_to?: string
          to?: string
          attachments?: Attachment[]
        }
        return (
          <Bubble
            key={call.callId}
            mail={call.name === 'message_agent'}
            outgoing
            name={call.name === 'send_message' ? call.name : args.to ? title(node) + ' → ' + args.to : title(node)}
            at={step.committedAt ?? step.stepStartedAt}
            messageId={messageId}
            details={details(call)}
          >
            {args.reply_to && <blockquote>回复 #{args.reply_to}</blockquote>}
            <MessageText text={args.text ?? args.message} />
            <Attachments files={args.attachments} />
          </Bubble>
        )
      })}
    </>
  )
}

function TaskReturn({ task }: { task: Task }) {
  const [open, setOpen] = useState(false)
  const notes = [...new Set([task.metadata?.original_motivation, task.metadata?.intention].filter(Boolean))]
  return (
    <details className="task-return" open={open} onToggle={(e) => setOpen(e.currentTarget.open)}>
      <summary>
        <div className="return-head">
          <ToolIcon name={task.toolName} />
          <strong>后台任务返回</strong>
          <span>
            {task.toolName} #{task.id}
          </span>
          {task.status !== 'COMPLETED' && <Status value={task.status} />}
          <small title={task.completedAt ?? undefined}>{time(task.completedAt)}</small>
        </div>
        <pre>{task.finalSummary || '暂无输出'}</pre>
        {!!notes.length && <small className="return-notes">{notes.join('　')}</small>}
      </summary>
      {open && (
        <div className="bubble-details">
          {task.outputPath && (
            <>
              <strong>输出路径</strong>
              <Code value={task.outputPath} />
            </>
          )}
          <strong>完整结果</strong>
          <Code value={task.finalSummary || '暂无输出'} />
          <Raw value={task} />
        </div>
      )}
    </details>
  )
}

export function ContextEntry({ entry, node }: { entry: Entry; node: Item }) {
  if (entry.kind === 'chat') return <ChatEntry record={entry.data as ChatRecord} />
  if (entry.kind === 'step') return <AgentEntry step={entry.data as Step} node={node} />
  if (entry.kind === 'task') return <TaskReturn task={entry.data as Task} />
  if (entry.kind === 'mail') {
    const mail = entry.data as Mail
    return (
      <Bubble mail name={mail.from} at={mail.at} details={<Code value={mail} />}>
        <MessageText text={mail.content} />
      </Bubble>
    )
  }
  if (entry.kind === 'vision')
    return (entry.data as Message[]).map((m, i) => (
      <Bubble key={i} name={m.type} outgoing={m.type === 'assistant'} details={<Code value={m} />}>
        <TextBlocks items={m.type === 'developer' ? [{ type: 'text', text: m.content }] : m.content} />
      </Bubble>
    ))
  const names: Record<string, string> = {
    meta: '会话信息',
    profile: '用户资料',
    runtime: '运行事件',
  }
  return (
    <Fold title={names[entry.kind] ?? entry.kind} icon={<DocumentTextRegular />}>
      <Code value={entry.data} />
    </Fold>
  )
}

//endregion

export function RenderedMessage({ messages, index }: { messages: Message[]; index: number }) {
  const m = messages[index]
  if (m.type === 'developer')
    return (
      <Bubble name={m.type} outgoing={false} details={<Raw value={m} />}>
        <TextBlocks items={[{ type: 'text', text: m.content }]} raw />
      </Bubble>
    )
  if (m.type === 'tool_result')
    return (
      <div className="context-tool">
        <Fold title="工具结果" sub={m.callId} icon={<WrenchRegular />}>
          <Contents items={m.content} />
          <Raw value={m} />
        </Fold>
      </div>
    )
  const calls = m.content.filter((c) => c.type === 'tool_call')
  const results = messages.slice(index + 1, index + 1 + calls.length).filter((r) => r.type === 'tool_result')
  const text = m.content.filter((c) => c.type !== 'tool_call' && c.type !== 'reasoning')
  return (
    <Bubble
      name={m.type}
      outgoing={m.type === 'assistant'}
      details={
        <>
          <Contents items={m.content} results={results} />
          <Raw value={m} />
        </>
      }
    >
      <TextBlocks items={text} raw />
      {calls.map((call) => (
        <div key={call.callId} className="rendered-call">
          {call.name} <JsonText text={JSON.stringify(call.arguments) ?? 'null'} />
        </div>
      ))}
      {!text.length && !calls.length && <small>推理内容</small>}
    </Bubble>
  )
}
