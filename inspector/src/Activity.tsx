import { useState, type ReactNode } from 'react'
import { SettingsExpander } from '@pstrikez/fluent-winui-theme'
import { ChevronRightRegular } from '@fluentui/react-icons'
import { time, type Content, type Task, type RuntimeEvent } from './protocol'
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
