import { useEffect, useLayoutEffect, useRef, useState } from 'react'
import { BotRegular, ChevronDownRegular, ChevronUpRegular } from '@fluentui/react-icons'
import { TaskRow } from './Activity'
import { Load } from './History'
import { feed, useFeed, usePage } from './live'
import { busy, stateName, triggerLabels, type Item } from './protocol'
import { describeCall, ToolIcon } from './tools'
import { Button, Code, Fold } from './ui'

function CurrentRequest({ node }: { node: Item }) {
  const result = usePage(node, 'context')
  return <Load result={result}>{(request) => <Code value={request?.rendered} />}</Load>
}

function Output({ node }: { node: Item }) {
  const [text, setText] = useState(feed.stepText)
  const body = useRef<HTMLPreElement>(null)
  const follow = useRef(true)
  useEffect(() => {
    let frame = 0
    const off = feed.listen((u) => {
      if (u.instanceId !== node.instanceId || !u.event || frame) return
      frame = requestAnimationFrame(() => {
        frame = 0
        setText(feed.stepText)
      })
    })
    return () => {
      off()
      cancelAnimationFrame(frame)
    }
  }, [node.instanceId])
  useLayoutEffect(() => {
    if (body.current && follow.current) body.current.scrollTop = body.current.scrollHeight
  }, [text])
  return text ? (
    <pre className="live-text" ref={body} onScroll={({ currentTarget: el }) => {
      follow.current = el.scrollHeight - el.scrollTop - el.clientHeight < 16
    }}>{text}</pre>
  ) : null
}

export function LiveWork({ node }: { node: Item }) {
  const result = usePage(node, 'info')
  const [expanded, setExpanded] = useState(true)
  const preview = useFeed(() => node.instanceId ? feed.previews[node.instanceId] : undefined)
  const connected = useFeed(() => feed.ready === node.id)
  if (!connected) return null
  const info = result.data
  const state = info?.state ?? node.state ?? ''
  const active = busy(state)
  const tasks = info?.activeTasks ?? []
  const compacting = info?.compacting ?? node.compacting
  if (!active && !tasks.length && !compacting) return null
  const calls = feed.runningCalls()
  const reasons = active && info?.lastRun && !info.lastRun.endReason ? triggerLabels(info.lastRun.triggers) : []
  const title = [
    active && stateName(state),
    compacting && '压缩中',
    tasks.length > 0 && tasks.length + ' 个后台任务',
  ].filter(Boolean).join('、')
  return (
    <section className="live-work" aria-label="正在进行">
      <div className="row live-heading">
        <strong>{title}</strong>
        <small className="clip ellipsis">{reasons.join('、')}</small>
        <Button size="small" appearance="subtle" aria-expanded={expanded}
          icon={expanded ? <ChevronUpRegular /> : <ChevronDownRegular />}
          onClick={() => setExpanded(!expanded)}>{expanded ? '收起' : '展开'}</Button>
      </div>
      {expanded && (
        <div className="live-body">
          {active && info?.lastRequestSeq != null && (
            <Fold
              icon={<BotRegular />}
              title={info.modelName || info.model}
              tag={<small>第 {info.lastRequestSeq} 步{info.attempt ? '（第 ' + (info.attempt + 1) + ' 次尝试）' : ''}</small>}
            >
              <CurrentRequest node={node} />
            </Fold>
          )}
          {active && state === 'REASONING' && <Output node={node} />}
          {active && !calls.length && preview && (preview.toolName || !feed.stepText) && (
            <div className="live-preview">
              {preview.toolName && <b>{preview.toolName}{preview.count > 1 && ' 等 ' + preview.count + ' 个工具'} </b>}
              {preview.text}
            </div>
          )}
          {active && calls.map((call) => {
            const detail = describeCall({ type: 'tool_call', name: call.toolName, arguments: call.arguments })
            return (
              <Fold key={call.callId} title={detail.name} sub={detail.body} icon={<ToolIcon name={detail.name} />}>
                <Code value={call.arguments} />
              </Fold>
            )
          })}
          {tasks.map((task) => (
            <TaskRow key={task.id} task={task} open={false} call={feed.taskCall(task.id)} />
          ))}
        </div>
      )}
    </section>
  )
}
