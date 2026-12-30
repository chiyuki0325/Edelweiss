import { useState, type ReactNode } from 'react'
import { WrenchRegular } from '@fluentui/react-icons'
import { AttachmentLabel, MessageLink, MessageText } from './MessageContent'
import { Contents } from './Activity'
import { isJson, JsonText } from './JsonText'
import { Code, Fold, Raw } from './ui'
import { contentText, time, type Attachment, type Content, type RequestData } from './protocol'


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


//endregion

//region 结构化上下文

export function RenderedMessage({ item }: { item: RequestData['rendered']['input'][number] }) {
  if (item.type === 'function_call_output' || item.type === 'function_call') {
    const call = item.type === 'function_call'
    return (
      <div className="context-tool">
        <Fold title={call ? item.name : '工具结果'} sub={item.call_id} icon={<WrenchRegular />}>
          {call ? <JsonText text={item.arguments} /> :
            typeof item.output === 'string' ? <Code value={item.output} /> : <Contents items={item.output} />}
          <Raw value={item} />
        </Fold>
      </div>
    )
  }
  if (item.type === 'reasoning')
    return (
      <Fold title="推理内容">
        <Contents items={item.content ?? item.summary ?? []} />
        <Raw value={item} />
      </Fold>
    )
  if (item.type !== 'message') return <Raw value={item} />
  const parts = item.content.map((part) => {
    if (part.type === 'input_text' || part.type === 'output_text') return { ...part, type: 'text' }
    if (part.type === 'input_image') return { ...part, type: 'image' }
    return part
  })
  return (
    <Bubble name={item.role} outgoing={item.role === 'assistant'}
      details={<><Contents items={parts} /><Raw value={item} /></>}>
      <TextBlocks items={parts} raw />
    </Bubble>
  )
}
