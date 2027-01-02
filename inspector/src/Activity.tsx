import { useState, type ReactNode } from 'react'
import { SettingsExpander } from '@pstrikez/fluent-winui-theme'
import { BotRegular, ChevronRightRegular, ChatRegular, LockClosedRegular } from '@fluentui/react-icons'
import { time, type Attachment, type SessionEntry, type Content, type Task, type RuntimeEvent } from './protocol'
import { AttachmentLabel, MessageText } from './MessageContent'
import type { ActivityGroup } from './sessionGroups'
import { ToolIcon, describeCall } from './tools'
import { Code, Raw, Status, ReasoningIcon } from './ui'

export function Contents({ items }: { items: Content[] }) {
  if (!items.length) return null
  return (
    <div className="settings-list step-contents">
      {items.map((b, i) => {
        if (b.type === 'reasoning')
          return (
            <SettingsExpander
              key={i}
              icon={<ReasoningIcon />}
              header="推理内容"
              description={b.text?.trim().replace(/\s+/g, ' ') || undefined}
            >
              <Code value={b.text} />
            </SettingsExpander>
          )
        if (b.type === 'image') return <Code key={i} value={b} />
        return <Code key={i} value={b.text ?? b.refusal ?? b} />
      })}
    </div>
  )
}

function CallPreview({ call }: { call: Content }) {
  const { body, notes, name, monospace } = describeCall(call)
  if (name === 'stay_silent')
    return (
      <div className="silent-line" title={body}>
        <ToolIcon name={name} />
        <span className="ellipsis">{body}</span>
      </div>
    )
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
  name,
  body,
  notes,
  monospace,
}: {
  name: string
  body: ReactNode
  notes: string[]
  monospace: boolean
}) {
  return (
    <div className="call-preview">
      <div className="tool-label">
        <ToolIcon name={name} />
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

function callArguments(value: unknown) {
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
  return { type: 'tool_call', name: itemText(entry.payload.name), arguments: callArguments(entry.payload.arguments) }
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
          {result ? <Code value={result.payload.output} /> : <small>本页未配对</small>}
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
            ) : <CallPreview call={asCall(primary)} />}
            <small>#{primary.id}</small>
            <ChevronRightRegular className="caret" />
          </>
        ) : (
          <>
            <div className="row activity-author">
              <BotRegular />
              <b className="ellipsis" title={author}>{author}</b>
              <small className="clip ellipsis" title={primary.sourceModel ?? undefined}>{primary.sourceModel}</small>
              <small>#{primary.id}</small>
              <ChevronRightRegular className="caret" />
            </div>
            {visible.map((entry) => entry.itemType === 'function_call'
              ? <CallPreview key={entry.id} call={asCall(entry)} />
              : <div className="call-preview" key={entry.id}>
                  <div className="tool-label"><ChatRegular /><b>模型回复</b></div>
                  <div className="preview-text"><MessageText text={itemText(entry.payload.content)} /></div>
                </div>)}
          </>
        )}
      </summary>
      {expanded && (
        <div className="fold-body">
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
        </div>
      )}
    </details>
  )
}

//endregion
