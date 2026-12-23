import { useState, type ReactNode } from 'react'
import { SettingsExpander } from '@pstrikez/fluent-winui-theme'
import {
  WrenchRegular,
  ArrowUpRegular,
  ArrowDownRegular,
  ChatRegular,
  ChevronRightRegular,
} from '@fluentui/react-icons'
import {
  num,
  time,
  contentText,
  type Attachment,
  type Pages,
  type Content,
  type Step,
  type Task,
  type RuntimeEvent,
} from './protocol'
import { AgentErrorRow, RunRow } from './Runs'
import { RequestRow } from './ModelRequests'
import { AttachmentLabel, MessageText } from './MessageContent'
import { ToolIcon, describeCall } from './tools'
import { Code, Empty, Raw, Status, Fold, ReasoningIcon } from './ui'

type RecordEntry = Step['entries'][number]

function ToolDetail({ call, result, pending }: { call: Content; result?: RecordEntry; pending?: boolean }) {
  return (
    <SettingsExpander
      defaultOpen
      icon={<ToolIcon name={call.name} />}
      header={call.name ?? '工具调用'}
      description={call.callId}
    >
      <div className="tool-pair">
        <div>
          <strong>参数</strong>
          <Code value={call.arguments} />
        </div>
        <div>
          <strong>结果</strong>
          {result ? (
            <Contents items={result.content} />
          ) : (
            <div className="muted">{pending ? '等待工具返回' : '没有记录到结果'}</div>
          )}
        </div>
      </div>
    </SettingsExpander>
  )
}

export function Contents({
  items,
  results = [],
  pending,
}: {
  items: Content[]
  results?: RecordEntry[]
  pending?: boolean
}) {
  if (!items.length) return null
  return (
    <div className="settings-list step-contents">
      {items.map((b, i) => {
        if (b.type === 'tool_call')
          return (
            <ToolDetail
              key={b.callId ?? i}
              call={b}
              result={results.find((r) => r.callId === b.callId)}
              pending={pending}
            />
          )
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

export function ActivityRows({ page, view }: { page: Pages['steps']; view: 'history' | 'recent' }) {
  const rows = [
    ...(page.errors ?? []).map((issue) => ({ at: Date.parse(issue.at), issue })),
    ...(page.runs ?? []).map((run) => ({ at: Date.parse(run.endedAt ?? run.startedAt), run })),
    ...page.steps.map((step) => ({ at: Date.parse(step.committedAt ?? step.stepStartedAt), step })),
    ...(page.issues ?? []).map((request) => ({ at: Date.parse(request.endedAt ?? request.startedAt), request })),
  ].sort((a, b) => b.at - a.at)
  if (!rows.length) return <Empty>暂无活动记录</Empty>
  return (view === 'recent' ? rows.slice(0, 8) : rows).map((row) => {
    if ('issue' in row) {
      const { issue, at } = row
      const step = page.steps.find(
        (s) => Date.parse(s.stepStartedAt) <= at && (!s.committedAt || at <= Date.parse(s.committedAt)),
      )
      const call = step?.entries
        .filter((e) => e.type === 'assistant')
        .flatMap((e) => e.content)
        .find((c) => c.type === 'tool_call' && issue.callId && c.callId === issue.callId && c.name === issue.subject)
      return <AgentErrorRow key={'error-' + issue.id} issue={issue} call={call} />
    }
    if ('run' in row) return <RunRow key={row.run.runId} run={row.run} />
    if ('request' in row) return <RequestRow key={'request-' + row.request.id} row={row.request} />
    return <StepRow key={row.step.seq} step={row.step} view={view} />
  })
}

export function StepRow({
  step,
  view = 'context',
  visibleCalls,
}: {
  step: Step
  view?: 'context' | 'recent' | 'history'
  visibleCalls?: Content[]
}) {
  const [expanded, set] = useState(false)
  const output = step.entries
    .filter((e) => e.type === 'assistant')
    .flatMap((e) => e.content)
    .filter((c) => !visibleCalls || c.type !== 'tool_call' || visibleCalls.includes(c))
  const calls = output.filter((c) => c.type === 'tool_call')
  const results = step.entries.filter(
    (e) => e.type === 'tool_result' && (!visibleCalls || visibleCalls.some((c) => c.callId === e.callId)),
  )
  const prose = contentText(output.filter((b) => b.type === 'text' || b.type === 'refusal'))
  const tokens = (
    <span className="step-tokens">
      <span>
        <ArrowUpRegular aria-label="输入" />
        {num(step.inputTokens)}
      </span>
      <span>
        <ArrowDownRegular aria-label="输出" />
        {num(step.outputTokens)}
      </span>
    </span>
  )
  const meta = (
    <small className="step-meta">
      {tokens}
      <span className="ellipsis" title={step.modelName}>
        {step.modelName}
      </span>
      <time>
        {time(step.stepStartedAt)}
        {step.committedAt && ' – ' + time(step.committedAt)}
      </time>
    </small>
  )
  const body = (
    <>
      <Contents items={output} results={results} pending={step.status === 'PENDING'} />
      {results
        .filter((r) => !calls.some((c) => c.callId === r.callId))
        .map((r, i) => (
          <SettingsExpander key={r.callId ?? i} icon={<WrenchRegular />} header="工具结果" description={r.callId}>
            <Contents items={r.content} />
          </SettingsExpander>
        ))}
      <Raw value={step} />
    </>
  )
  const status = step.status !== 'COMPLETED' && <Status value={step.status} />
  const silent = calls.length === 1 && calls[0].name === 'stay_silent'
  if (silent || view === 'recent') {
    return (
      <details
        className={silent ? 'activity silent' : 'activity recent'}
        open={expanded}
        onToggle={(e) => set(e.currentTarget.open)}
      >
        <summary>
          <time title={new Date(step.stepStartedAt).toLocaleString()}>{time(step.stepStartedAt)}</time>
          {silent ? (
            <CallPreview call={calls[0]} />
          ) : (
            <div className="clip">
              {calls.length ? (
                calls.map((call, i) => {
                  const { name, body, notes, monospace } = describeCall(call)
                  return (
                    <div key={i} className="recent-entry" title={name}>
                      <ToolIcon name={name} />
                      <div className="clip">
                        <div className={monospace ? 'ellipsis command' : 'ellipsis'}>{body}</div>
                        {notes.length > 0 && <small className="ellipsis">{notes.join('　')}</small>}
                      </div>
                    </div>
                  )
                })
              ) : (
                <div className="recent-entry">
                  <ChatRegular />
                  <span className="ellipsis">{prose || '模型回复'}</span>
                </div>
              )}
            </div>
          )}
          {status}
          <ChevronRightRegular className="caret" />
        </summary>
        {expanded && (
          <div className="fold-body">
            {meta}
            {body}
          </div>
        )}
      </details>
    )
  }
  if (view === 'context' && calls.length <= 1) {
    const first = calls[0]
    return (
      <Fold
        title={first?.name ?? '模型回复'}
        icon={first ? <ToolIcon name={first.name} /> : <ChatRegular />}
        tag={status}
        sub={first ? describeCall(first).body : prose || time(step.stepStartedAt)}
      >
        {meta}
        {body}
      </Fold>
    )
  }
  return (
    <details className="activity" open={expanded} onToggle={(e) => set(e.currentTarget.open)}>
      <summary>
        <div className="activity-meta">
          {expanded ? (
            meta
          ) : (
            <>
              <time>{time(step.stepStartedAt)}</time>
              <small>{tokens}</small>
            </>
          )}
          <div className="spacer" />
          {status}
          <ChevronRightRegular className="caret" />
        </div>
        {calls.length ? (
          calls.map((call, i) => <CallPreview key={i} call={call} />)
        ) : (
          <div className="call-preview">
            <div className="tool-label">
              <ChatRegular />
              <b>模型回复</b>
            </div>
            <div className="preview-text">
              <MessageText text={prose || '无文本输出'} />
            </div>
          </div>
        )}
      </summary>
      {expanded && <div className="fold-body">{body}</div>}
    </details>
  )
}

export function TaskRow({ task, call, open }: { task: Task; call?: RuntimeEvent; open: boolean }) {
  const [expanded, set] = useState(open)
  const result = task.finalSummary || task.liveSummary
  const input = call && describeCall({ type: 'tool_call', name: task.toolName, arguments: call.arguments })
  const notes = [...new Set([task.originalMotivation, task.intention].filter((v): v is string => !!v))]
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
          monospace={task.toolName === 'bash' || task.toolName === 'query_history'}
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
              {task.originalMotivation && (
                <>
                  <strong>动机</strong>
                  <div className="prose">{task.originalMotivation}</div>
                </>
              )}
              {task.intention && (
                <>
                  <strong>意图</strong>
                  <div className="prose">{task.intention}</div>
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
