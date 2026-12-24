import { useState, type ReactNode } from 'react'
import { ArrowFlowUpRightRegular, WarningRegular } from '@fluentui/react-icons'
import { describeCall } from './tools'
import { RequestRow } from './ModelRequests'
import { time, triggerLabels, type AgentError, type Content, type RunRecord, type RunDetails } from './protocol'
import { Button, Code, Field, Fold, MessageBar, MessageBarBody, MessageBarTitle, Raw } from './ui'

const reasons = {
  COMPLETED: '已完成',
  FAILED: '运行失败',
  MAX_STEPS: '达到步数上限',
  STOPPED: '已停止',
  INTERRUPTED: '已中断',
}

export const runStatus = (run: RunRecord) => (run.endReason ? reasons[run.endReason] : '运行中')

function trigger(run: RunRecord) {
  return triggerLabels(run.triggers).join('、') || '直接启动'
}

function ErrorDetails({ error }: { error: AgentError['error'] }) {
  return (
    <div className="request-details">
      <strong>{error.type}</strong>
      {error.message && <Code value={error.message} />}
      {error.responseBody && <Code value={error.responseBody} />}
      {error.stackTrace && <Code value={error.stackTrace} />}
    </div>
  )
}

export function RunFailure({ run }: { run: RunRecord }) {
  const [open, setOpen] = useState(false)
  return (
    <div className="request-failure">
      <MessageBar intent={run.endReason === 'FAILED' ? 'error' : 'warning'}>
        <MessageBarBody>
          <MessageBarTitle>{runStatus(run)}</MessageBarTitle>
          {time(run.startedAt)}　{run.error?.message.split(/\r?\n/, 1)[0].slice(0, 160) || trigger(run)}
          {run.error && (
            <Button appearance="transparent" size="small" aria-expanded={open} onClick={() => setOpen(!open)}>
              {open ? '收起' : '查看详情'}
            </Button>
          )}
        </MessageBarBody>
      </MessageBar>
      {open && run.error && <ErrorDetails error={run.error} />}
    </div>
  )
}

const sources = {
  hook: 'Hook 异常',
  tool: '工具执行失败',
  validation: '工具参数校验失败',
  compaction: '上下文压缩失败',
}
export function AgentErrorRow({ issue, call, children }: { issue: AgentError; call?: Content; children?: ReactNode }) {
  const preview = call && describeCall(call).body
  const subject =
    issue.source === 'compaction' ? (issue.subject === 'commit' ? '写入检查点' : '校验摘要') : issue.subject
  return (
    <Fold
      title={
        <>
          <span className="failure-summary">
            {sources[issue.source]}　{subject}
          </span>
          {preview && preview !== subject && <span className="failure-preview">{preview}</span>}
        </>
      }
      sub={issue.error.message || issue.error.type}
      tag={<small title={new Date(issue.at).toLocaleString()}>{time(issue.at)}</small>}
      icon={<WarningRegular className="failure-icon" />}
    >
      {issue.source === 'hook' && <Field label="Hook">{issue.subject}</Field>}
      {children ?? (
        <>
          {issue.callId && <Field label="调用 ID">{issue.callId}</Field>}
          <ErrorDetails error={issue.error} />
        </>
      )}
      {children && (issue.error.stackTrace || issue.error.responseBody) && <ErrorDetails error={issue.error} />}
    </Fold>
  )
}

export function RunRow({ run }: { run: RunRecord | RunDetails }) {
  const failed = run.endReason === 'FAILED'
  const details = 'requests' in run ? run : undefined
  const count = details && details.errors.length + details.requests.filter((r) => r.status === 'FAILED').length
  const description = [
    runStatus(run),
    details && details.requests.length + ' 次请求',
    count ? count + ' 个异常' : null,
    run.error?.message,
  ]
    .filter(Boolean)
    .join('　')
  return (
    <Fold
      icon={failed || count ? <WarningRegular className="failure-icon" /> : <ArrowFlowUpRightRegular />}
      title={<span className={failed ? 'failure-summary' : undefined}>{trigger(run)}</span>}
      sub={description}
      tag={<small title={new Date(run.startedAt).toLocaleString()}>{time(run.startedAt)}</small>}
    >
      <Field label="开始时间">{new Date(run.startedAt).toLocaleString()}</Field>
      {run.endedAt && <Field label="结束时间">{new Date(run.endedAt).toLocaleString()}</Field>}
      {run.error && <ErrorDetails error={run.error} />}
      {details && <RunEvents run={details} />}
      <Raw value={run} />
    </Fold>
  )
}

function RunEvents({ run }: { run: RunDetails }) {
  const events = [
    ...run.requests.map((request) => ({ at: Date.parse(request.startedAt), request })),
    ...run.errors.map((issue) => ({ at: Date.parse(issue.at), issue })),
  ]
  return events
    .sort((a, b) => a.at - b.at)
    .map((event) =>
      'request' in event ? (
        <RequestRow key={'request-' + event.request.id} row={event.request} />
      ) : (
        <AgentErrorRow key={'error-' + event.issue.id} issue={event.issue} />
      ),
    )
}
