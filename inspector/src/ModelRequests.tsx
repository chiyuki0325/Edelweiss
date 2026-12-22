import { useEffect, useState } from 'react'
import { ArrowClockwiseRegular, WarningRegular } from '@fluentui/react-icons'
import { ModelIcon } from './ModelIcon'
import { num, time, type RequestRecord } from './protocol'
import {
  Block,
  Button,
  Code,
  Empty,
  Field,
  Fold,
  MessageBar,
  MessageBarBody,
  MessageBarTitle,
  Pager,
  Raw,
  Select,
  Spinner,
} from './ui'

const statuses = {
  COMPLETED: '已完成',
  FAILED: '请求失败',
  RETRIED: '已重试',
  CANCELLED: '已取消',
  INTERRUPTED: '已中断',
  PENDING: '请求中',
}

function summary(row: RequestRecord) {
  const prefix = row.purpose === 'COMPACTION' ? '压缩' : '模型'
  if (row.status === 'RETRIED') return row.inputTokens == null ? '流式响应中止后重试' : '收到响应后重试'
  if (row.status === 'INTERRUPTED') return prefix + '请求在服务重启前未完成'
  const reason = row.error?.message.split(/\r?\n/, 1)[0].slice(0, 160) || row.error?.type
  return prefix + '请求失败' + (reason ? '　' + reason : '')
}

function duration(row: RequestRecord) {
  if (!row.endedAt || row.status === 'INTERRUPTED') return
  return Math.max(0, Date.parse(row.endedAt) - Date.parse(row.startedAt)) + ' ms'
}

function info(row: RequestRecord) {
  return [row.modelName, '第 ' + (row.attempt + 1) + ' 次尝试', duration(row)].filter(Boolean).join('　')
}

function RecordDetails({ row }: { row: RequestRecord }) {
  return (
    <div className="request-details">
      <Field label="请求时间">{new Date(row.startedAt).toLocaleString()}</Field>
      {duration(row) && <Field label="耗时">{duration(row)}</Field>}
      {row.agentId && <Field label="Agent">{row.agentId}</Field>}
      <Field label="模型">{row.modelName}</Field>
      <Field label="模型配置">{row.modelKey}</Field>
      {row.finishReason && <Field label="结束原因">{row.finishReason}</Field>}
      {row.inputTokens != null && (
        <Field label="输入 / 输出">
          {num(row.inputTokens)} / {num(row.outputTokens ?? 0)}
        </Field>
      )}
      {row.cacheReadTokens != null && <Field label="缓存读取">{num(row.cacheReadTokens)}</Field>}
      {row.cacheCreationTokens != null && <Field label="缓存写入">{num(row.cacheCreationTokens)}</Field>}
      {row.error && (
        <>
          <strong>{row.error.type}</strong>
          {row.error.message && <Code value={row.error.message} />}
          {row.error.responseBody && <Code value={row.error.responseBody} />}
          {row.error.stackTrace && <Code value={row.error.stackTrace} />}
        </>
      )}
      <Raw value={row} />
    </div>
  )
}

export function RequestFailure({ row }: { row: RequestRecord }) {
  const [open, setOpen] = useState(false)
  return (
    <div className="request-failure">
      <MessageBar intent="error">
        <MessageBarBody>
          <MessageBarTitle>{summary(row)}</MessageBarTitle>
          {time(row.startedAt)}　{info(row)}
          <Button appearance="transparent" size="small" aria-expanded={open} onClick={() => setOpen(!open)}>
            {open ? '收起' : '查看详情'}
          </Button>
        </MessageBarBody>
      </MessageBar>
      {open && <RecordDetails row={row} />}
    </div>
  )
}

export function RequestRow({ row }: { row: RequestRecord }) {
  const failed = row.status === 'FAILED' || row.status === 'INTERRUPTED'
  const retry = row.status === 'RETRIED'
  return (
    <Fold
      icon={
        failed ? (
          <WarningRegular className="failure-icon" />
        ) : retry ? (
          <ArrowClockwiseRegular />
        ) : (
          <ModelIcon name={row.modelName} />
        )
      }
      title={
        <span className={failed ? 'failure-summary' : undefined}>
          {failed || retry ? summary(row) : row.modelName}
        </span>
      }
      sub={
        failed || retry
          ? info(row)
          : [row.purpose === 'COMPACTION' ? '上下文压缩' : row.modelKey, statuses[row.status], row.agentId]
              .filter(Boolean)
              .join('　')
      }
      tag={<small title={new Date(row.startedAt).toLocaleString()}>{time(row.startedAt)}</small>}
    >
      <RecordDetails row={row} />
    </Fold>
  )
}

export function ModelRequests({ chat, hours, refresh }: { chat: string; hours: number; refresh: number }) {
  const [filter, setFilter] = useState('all')
  const [pages, setPages] = useState<number[]>([])
  const [data, setData] = useState<{ requests: RequestRecord[]; nextBefore: number | null }>()
  const [error, setError] = useState('')
  const before = pages.at(-1)
  useEffect(() => {
    const controller = new AbortController()
    const params = new URLSearchParams({ hours: String(hours) })
    if (chat) params.set('chatId', chat)
    if (before) params.set('before', String(before))
    if (filter === 'issues') params.set('issues', 'true')
    fetch('/api/requests?' + params, { signal: controller.signal })
      .then(async (response) => {
        if (!response.ok) throw Error('读取请求记录失败 HTTP ' + response.status)
        const body = await response.json()
        if (controller.signal.aborted) return
        setData(body)
        setError('')
      })
      .catch((e) => {
        if (!controller.signal.aborted) setError(e.message)
      })
    return () => controller.abort()
  }, [chat, hours, filter, before, refresh])
  function go(next: number[]) {
    setError('')
    setData(undefined)
    setPages(next)
  }
  return (
    <Block
      name="请求记录"
      action={
        <Select
          size="small"
          aria-label="筛选请求"
          value={filter}
          onChange={(e) => {
            setFilter(e.target.value)
            go([])
          }}
        >
          <option value="all">全部请求</option>
          <option value="issues">失败、中断和重试</option>
        </Select>
      }
    >
      {error ? (
        <Empty>{error}</Empty>
      ) : !data ? (
        <Spinner size="small" label="读取请求记录" />
      ) : data.requests.length ? (
        data.requests.map((row) => <RequestRow key={row.id} row={row} />)
      ) : (
        <Empty>所选时间内没有匹配的请求</Empty>
      )}
      {(before || data?.nextBefore) && (
        <Pager
          page={pages.length + 1}
          previous={before ? () => go(pages.slice(0, -1)) : undefined}
          next={data?.nextBefore ? () => go([...pages, data.nextBefore!]) : undefined}
        />
      )}
    </Block>
  )
}
