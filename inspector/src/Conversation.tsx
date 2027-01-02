import { useState, type ReactNode } from 'react'
import { AttachmentLabel, MessageText } from './MessageContent'
import { Code } from './ui'
import { time, type SessionEntry } from './protocol'

export function Bubble({ name, outgoing, model, at, id, messageId, focus, children, details }: {
  name: string
  outgoing?: boolean
  model?: string | null
  at?: string
  id: number
  messageId?: string
  focus?: number
  children: ReactNode
  details: ReactNode
}) {
  const [open, setOpen] = useState(focus != null)
  return (
    <details
      className={'message-row' + (outgoing ? ' outgoing' : '')}
      open={open}
      onToggle={(e) => setOpen(e.currentTarget.open)}
    >
      <summary>
        <div className="bubble">
          <div className="bubble-meta">
            <span className="bubble-sender">
              <strong>{name}</strong>
              {model && <small>{model}</small>}
            </span>
            <small>
              {at && <time title={at}>{time(at)}</time>}
              <span title="会话条目 ID" data-selected-entry={focus === id || undefined}>#{id}</span>
            </small>
          </div>
          <div className="bubble-text">{children}</div>
        </div>
      </summary>
      {open && <div className="bubble-details">
        {messageId && <small>消息 ID {messageId}</small>}
        {details}
      </div>}
    </details>
  )
}

function text(value: unknown) {
  return typeof value === 'string' ? value : ''
}

function body(p: Record<string, unknown>): ReactNode {
  if (typeof p.text === 'string') return <MessageText text={p.text} />
  if (!Array.isArray(p.content)) return null
  return p.content.map((part, i) => {
    if (typeof part === 'string') return <MessageText key={i} text={part} inline />
    switch (part.type) {
      case 'link_preview':
        return <blockquote key={i}><b>{part.title ?? part.site}</b>{part.text && '\n' + part.text}</blockquote>
      case 'forwarded_messages':
        return <div key={i}>{body(part)}</div>
      case 'forwarded_message':
        return <blockquote key={i}><b>{part.sender}</b>{body(part)}</blockquote>
      case 'custom_emoji':
        return <span key={i} title={part.pack}>{part.text || '[表情]'}</span>
      default:
        return <AttachmentLabel key={i} file={{ type: part.media_type ?? part.type, fileName: part.name, altText: part.text }} />
    }
  })
}

function notice(kind: string, p: Record<string, unknown>) {
  const who = text(p.sender ?? p.actor)
  const member = text(p.member)
  switch (kind) {
    case 'meta': return text(p.chat_name ?? p.chat_id)
    case 'message': return '消息 #' + p.id + ' 不可用'
    case 'message_deleted': return '消息 #' + p.id + ' 已撤回'
    case 'reaction_added': return [who, '对 #' + p.message_id + ' 回应了', p.emoji, p.count && '×' + p.count].filter(Boolean).join(' ')
    case 'user_profile': return [p.name ?? p.uid, p.username && '@' + p.username, p.tag, p.role].filter(Boolean).join('　')
    case 'user_updated': return [p.to_name ?? p.from_name ?? p.uid, '更新了资料', p.to_tag, p.to_role].filter(Boolean).join(' ')
    case 'chat_renamed': return who + ' 将群名改为 ' + p.to
    case 'members_joined': return p.members + ' 加入了群聊'
    case 'member_left': return member + ' 离开了群聊'
    case 'member_muted': return member + ' 被禁言'
    case 'member_unmuted': return member + ' 被解除禁言'
    case 'chat_muted': return '开启全员禁言'
    case 'chat_unmuted': return '解除全员禁言'
    case 'member_role_changed': return member + ' 的角色变更为 ' + p.role
    case 'chat_photo_changed': return who + ' 更新了群头像'
    case 'chat_photo_deleted': return who + ' 移除了群头像'
    case 'message_pinned': return who + ' 置顶了消息 #' + p.message_id
    default: return kind
  }
}

export function ChatEntry({ entry, selected }: { entry: SessionEntry; selected: boolean }) {
  const { id, payload: p } = entry
  const kind = entry.itemType ?? entry.type
  const [open, setOpen] = useState(selected)
  const at = text(p.time)
  if ((kind === 'message' || kind === 'message_edited') && !p.deleted) {
    const reply = p.reply_to as { id: string; sender?: string; text?: string } | undefined
    return (
      <Bubble name={text(p.sender) || '消息'} outgoing={p.myself === true} at={at} id={id}
        focus={selected ? id : undefined} messageId={text(p.id)} details={<Code value={entry} />}>
        {!!p.forwarded_from && <small className="forward">转发自 {text(p.forwarded_from)}</small>}
        {reply && <blockquote>
          {reply.sender && <strong>{reply.sender}{'\n'}</strong>}
          {reply.text || '回复 #' + reply.id}
        </blockquote>}
        {body(p)}
        {kind === 'message_edited' && <small>已编辑</small>}
      </Bubble>
    )
  }
  return (
    <details className="chat-notice" open={open} onToggle={(e) => setOpen(e.currentTarget.open)}>
      <summary title={at} data-selected-entry={selected || undefined}>
        {notice(kind, p)} <small>#{id}</small>
      </summary>
      {open && <Code value={entry} />}
    </details>
  )
}
