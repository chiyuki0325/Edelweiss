import { useState, type ReactNode } from 'react'
import { SettingsExpander } from '@pstrikez/fluent-winui-theme'
import { ChevronRightRegular, ChatRegular, LockClosedRegular } from '@fluentui/react-icons'
import { time, type Attachment, type SessionEntry, type Content, type Task, type RuntimeEvent } from './protocol'
import { Bubble } from './Conversation'
import { AttachmentLabel, MessageText } from './MessageContent'
import type { ActivityGroup } from './sessionGroups'
import { ToolIcon, describeCall } from './tools'
import { Code, Raw, Status, ReasoningIcon } from './ui'

function CallPreview({ call }: { call: Content }) {
  const { body, notes, name, monospace } = describeCall(call)
  if (name === 'send_message' || name === 'message_agent') {
    const args = call.arguments as { text?: string; attachments?: Attachment[] } | null
    const files =
      name === 'send_message' && Array.isArray(args?.attachments)
        ? args.attachments.filter((f) => f && typeof f.type === 'string')
        : []
    return (
      <Preview
        name={name}
        notes={notes}
        body={
          <>
            <MessageText text={files.length ? (typeof args?.text === 'string' ? args.text : '') : body} />
            {files.map((file, i) => (
              <AttachmentLabel key={i} file={file} />
            ))}
          </>
        }
        monospace={false}
      />
    )
  }
  return <Preview name={name} body={body} notes={notes} monospace={monospace} />
}

function Preview({
  icon,
  name,
  body,
  notes,
  monospace,
}: {
  icon?: ReactNode
  name: string
  body: ReactNode
  notes: string[]
  monospace: boolean
}) {
  return (
    <div className="call-preview">
      <div className="tool-label">
        {icon}
        <b>{name}</b>
      </div>
      <div className="clip">
        <div className={'preview-text' + (monospace ? ' command' : '')}>{body}</div>
        {notes.length > 0 && <small className="preview-note">{notes.join('　')}</small>}
      </div>
    </div>
  )
}

export function TaskRow({ task, call, open }: { task: Task; call?: RuntimeEvent; open: boolean }) {
  const [expanded, set] = useState(open)
  const result = task.finalSummary || task.liveSummary
  const input = call && describeCall({ type: 'tool_call', name: task.toolName, arguments: call.arguments })
  const notes = [...new Set([task.metadata?.original_motivation, task.metadata?.intention].filter((v): v is string => !!v))]
  const duration = task.completedAt ? Math.max(0, Date.parse(task.completedAt) - Date.parse(task.startedAt)) : null
  return (
    <details className="activity" open={expanded} onToggle={(e) => set(e.currentTarget.open)}>
      <summary>
        <div className="activity-meta">
          <b>#{task.id}</b>
          <time title={new Date(task.startedAt).toLocaleString()}>{time(task.startedAt)}</time>
          {duration != null && (
            <small>{duration < 1000 ? duration + ' ms' : (duration / 1000).toFixed(1) + ' s'}</small>
          )}
          <div className="spacer" />
          {task.status !== 'COMPLETED' && <Status value={task.status ?? 'RUNNING'} />}
          <ChevronRightRegular className="caret" />
        </div>
        <Preview
          icon={<ToolIcon name={task.toolName} />}
          name={task.toolName}
          body={input?.body || result || task.outputPath || ''}
          notes={notes}
          monospace={task.toolName === 'bash'}
        />
      </summary>
      {expanded && (
        <div className="fold-body">
          <div className="muted">
            {new Date(task.startedAt).toLocaleString()} –{' '}
            {task.completedAt ? new Date(task.completedAt).toLocaleString() : '运行中'}　{call?.callId}
          </div>
          <div className="tool-pair">
            <div>
              {call && (
                <>
                  <strong>参数</strong>
                  <Code value={call.arguments} />
                </>
              )}
              {task.metadata?.original_motivation && (
                <>
                  <strong>动机</strong>
                  <div className="prose">{task.metadata?.original_motivation}</div>
                </>
              )}
              {task.metadata?.intention && (
                <>
                  <strong>意图</strong>
                  <div className="prose">{task.metadata?.intention}</div>
                </>
              )}
              {task.outputPath && (
                <>
                  <strong>输出路径</strong>
                  <Code value={task.outputPath} />
                </>
              )}
            </div>
            <div>
              <strong>{task.completedAt ? '结果' : '运行进度'}</strong>
              <Code value={result || '暂无输出'} />
            </div>
          </div>
          <Raw value={task} />
        </div>
      )}
    </details>
  )
}

//region 会话活动

export function itemText(value: unknown): string {
  if (typeof value === 'string') return value
  if (Array.isArray(value)) return value.map(itemText).join('')
  if (!value || typeof value !== 'object') return ''
  const part = value as Record<string, unknown>
  return itemText(part.text ?? part.refusal ?? part.description ?? part.content)
}

function parseJson(value: unknown) {
  if (typeof value !== 'string') return value
  try {
    return JSON.parse(value)
  } catch {
    return value
  }
}

function reasoning(entry: SessionEntry) {
  const p = entry.payload
  const text = itemText(p.summary).trim() || itemText(p.content).trim() || itemText(p.text).trim()
  const encrypted = !text && !!p.encrypted_content
  return {
    text,
    title: encrypted ? '加密推理' : '推理内容',
    icon: encrypted ? <LockClosedRegular /> : <ReasoningIcon />,
  }
}

function EntryId({ id, focus }: { id: number; focus?: number }) {
  return <small data-selected-entry={id === focus || undefined}>#{id}</small>
}

function ReasoningDetail({ entry, focus }: { entry: SessionEntry; focus?: number }) {
  const { title, icon, text } = reasoning(entry)
  return (
    <SettingsExpander
      defaultOpen={entry.id === focus}
      icon={icon}
      header={<>{title} <EntryId id={entry.id} focus={focus} /></>}
      description={text ? text.slice(0, 200).replace(/\s+/g, ' ') : entry.payload.encrypted_content ? undefined : '空'}
    >
      {entry.sourceModel && <small>{entry.sourceModel}</small>}
      {text && <Code value={text} />}
      <Raw value={entry} label="条目 JSON" />
    </SettingsExpander>
  )
}

function asCall(entry: SessionEntry): Content {
  return { type: 'tool_call', name: itemText(entry.payload.name), arguments: parseJson(entry.payload.arguments) }
}

function ToolDetail({ entry, result, focus }: { entry: SessionEntry; result?: SessionEntry; focus?: number }) {
  const call = asCall(entry)
  return (
    <SettingsExpander
      defaultOpen
      icon={<ToolIcon name={call.name} />}
      header={<>{call.name} <EntryId id={entry.id} focus={focus} /></>}
    >
      <div className="tool-pair">
        <div>
          <strong>工具参数</strong>
          <Code value={call.arguments} />
        </div>
        <div>
          <strong>工具结果 {result && <EntryId id={result.id} focus={focus} />}</strong>
          {result ? <Code value={result.payload.output} /> : <small>暂无匹配结果</small>}
        </div>
      </div>
    </SettingsExpander>
  )
}

export function ActivityRow({ group, author, focus }: { group: ActivityGroup; author: string; focus?: number }) {
  const [expanded, set] = useState(focus != null)
  const { items, results } = group
  const visible = items.filter((item) => item.itemType === 'function_call' || item.itemType === 'message')
  const primary = visible[0] ?? items[0]
  const silent = visible.length === 1 && primary.payload.name === 'stay_silent'
  const onlyReasoning = !visible.length && reasoning(primary)
  const tool = visible.find((entry) => entry.itemType === 'function_call')
  const details = (
    <>
      <div className="settings-list step-contents">
        {items.map((entry) => {
          switch (entry.itemType) {
            case 'reasoning':
              return <ReasoningDetail key={entry.id} entry={entry} focus={focus} />
            case 'function_call':
              return <ToolDetail key={entry.id} entry={entry} result={results.get(entry.id)} focus={focus} />
            case 'message':
              return (
                <div key={entry.id}>
                  <EntryId id={entry.id} focus={focus} />
                  <MessageText text={itemText(entry.payload.content)} />
                </div>
              )
          }
        })}
      </div>
      <Raw label="原始条目" value={items} />
    </>
  )
  if (visible.length === 1 && tool?.payload.name === 'send_message') {
    const output = results.get(tool.id)?.payload.output
    const sent = parseJson(Array.isArray(output) ? itemText(output[0]) : output)
    if (sent?.ok === true) {
      const args = asCall(tool).arguments as { text?: string; attachments?: Attachment[]; reply_to?: string }
      return (
        <Bubble name={author} outgoing id={tool.id} model={tool.sourceModel} messageId={sent.message_id}
          focus={focus} details={details}>
          {args.reply_to && <blockquote>回复 #{args.reply_to}</blockquote>}
          <MessageText text={args.text} />
          {args.attachments?.map((file, i) => <AttachmentLabel key={i} file={file} />)}
        </Bubble>
      )
    }
  }
  return (
    <details className={'activity' + (silent || onlyReasoning ? ' silent' : '')}
      open={expanded} onToggle={(e) => set(e.currentTarget.open)}>
      <summary>
        {silent || onlyReasoning ? (
          <>
            {onlyReasoning ? (
              <div className="silent-line">
                {onlyReasoning.icon}
                <span className="ellipsis">{onlyReasoning.title} {onlyReasoning.text}</span>
              </div>
            ) : (
              <div className="silent-line">
                <ToolIcon name="stay_silent" />
                <span className="ellipsis">{describeCall(asCall(primary)).body}</span>
              </div>
            )}
            <small>#{primary.id}</small>
            <ChevronRightRegular className="caret" />
          </>
        ) : (
          <>
            {tool ? <ToolIcon name={itemText(tool.payload.name)} /> : <ChatRegular />}
            <div className="clip">
              {!tool && <b>{author}</b>}
              {visible.map((entry) => entry.itemType === 'function_call'
                ? <CallPreview key={entry.id} call={asCall(entry)} />
                : <div className="preview-text" key={entry.id}>
                    <MessageText text={itemText(entry.payload.content)} />
                  </div>)}
            </div>
            <small>#{primary.id}</small>
            <ChevronRightRegular className="caret" />
          </>
        )}
      </summary>
      {expanded && (
        <div className="fold-body">
          {primary.sourceModel && <small>{primary.sourceModel}</small>}
          {details}
        </div>
      )}
    </details>
  )
}

//endregion
