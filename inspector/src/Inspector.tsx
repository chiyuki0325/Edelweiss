import { useLayoutEffect, useRef, useState, type ReactNode } from 'react'
import { ArrowAutofitWidthRegular, CheckmarkRegular, OrganizationRegular, TextAlignLeftRegular, CalendarClockRegular, ChevronRightRegular, DatabaseRegular, FlashRegular, ClockRegular, LayerRegular, Memory16Regular } from '@fluentui/react-icons'
import { SettingsExpander } from '@pstrikez/fluent-winui-theme'
import { ModelIcon } from './ModelIcon'
import { RunFailure, runStatus } from './Runs'
import { RequestFailure } from './ModelRequests'

import { ToolIcon, toolTitle } from './tools'
import { LiveWork } from './LiveWork'
import { feed, useFeed, usePage } from './live'
import { adapterNames, capabilityNames, kindNames, platformNames, primaryChat, num, time, title, triggerLabels, percent, type AgentInfo, type Graph, type Item } from './protocol'
import { Button, Menu, MenuItem, MenuList, MenuPopover, MenuTrigger, Block, Code, Copy, Empty, Field, Glyph, Raw, Section, Status, Tab, TabList } from './ui'
import { Context, Load, Mailbox, RunHistory, SessionHistory, Tasks } from './History'

//region Agent 概览

function Related({ node, graph, pick }: { node: Item; graph: Graph; pick: (id: string) => void }) {
  const adjacent = graph.edges.flatMap((e) => (e.to === node.id ? [e.from] : e.from === node.id ? [e.to] : []))
  const rows = graph.nodes.filter((n) => adjacent.includes(n.id))
  return rows.length ? (
    <Block name="关联节点" action={<small>{rows.length}</small>}>
      {rows.map((n) => (
        <button key={n.id} className="navrow" onClick={() => pick(n.id)}>
          <Glyph node={n} />
          <span className="ellipsis">
            {title(n)}
            {n.label === 'SUBAGENT' && <small> {n.key}</small>}
          </span>
          <ChevronRightRegular />
        </button>
      ))}
    </Block>
  ) : null
}

function Overview({
  node,
  info,
  related,
}: {
  node: Item
  info: AgentInfo
  related: ReactNode
}) {
  const latest = info.cacheUsage.latest
  const input = latest?.inputTokens ?? 0
  const threshold = info.maxContextTokens
  return (
    <>
      {info.lastRun && (info.lastRun.error || info.lastRun.endReason === 'MAX_STEPS') ? (
        <RunFailure key={info.lastRun.runId} run={info.lastRun} />
      ) : (
        info.failure && <RequestFailure key={info.failure.id} row={info.failure} />
      )}
      <div className="overview-col">
        <Section name="运行信息">
          <div className="settings-list">
            <div className="block">
              <Field icon={<ModelIcon name={info.modelName ?? info.model} />} label="模型">
                {info.modelName ?? info.model}
              </Field>
              <Field icon={<CalendarClockRegular />} label="最近活跃">
                <span title={new Date(info.lastActiveAt).toLocaleString()}>{time(info.lastActiveAt)}</span>
              </Field>
              <Field icon={<DatabaseRegular />} label="历史记录">
                {info.persistent ? '持久化' : '仅内存'}
              </Field>
              <Field icon={<LayerRegular />} label="运行池">
                {info.pool}
              </Field>
            </div>
            {node.label === 'CHAT' && threshold != null && (
              <div className="block">
                <div className="context-usage">
                  <Field icon={<Memory16Regular />} label="上下文占用">
                    {input > 0 ? percent(input, threshold) : '暂无数据'}
                  </Field>
                  {input > 0 && (
                    <progress
                      className="usage-bar"
                      aria-label="最近一次请求输入占自动压缩阈值的比例"
                      value={input}
                      max={threshold}
                    />
                  )}
                  <small title="最近一次请求的输入量 / 自动压缩阈值">
                    {input > 0 ? num(input) : '—'} / {num(threshold)} tokens
                  </small>
                </div>
              </div>
            )}
          </div>
        </Section>
        <Block name="缓存命中率">
          <Field label="最近一次请求">
            <b>{latest ? percent(latest.cacheReadTokens, latest.inputTokens) : '暂无数据'}</b>
          </Field>
          <Field label="当前实例累计">
            <b>{percent(info.cacheUsage.cacheReadTokens, info.cacheUsage.measuredInputTokens)}</b>
          </Field>
        </Block>
        <Block name="处理进度">
          {info.lastRun && <Field label="最近运行">{runStatus(info.lastRun)}</Field>}
          <Field label="后台任务">{info.activeTasks.length}</Field>
          {info.compacting && <Field label="上下文">压缩中</Field>}
        </Block>
        {related}
        <Raw value={info} />
      </div>
      <RunHistory node={node} compact />
      <Section name="可用工具" action={<small>{info.tools.length} 个</small>}>
        <div className="settings-list">
          {!info.tools.length && <Empty>未配置工具</Empty>}
          {info.tools.map((t) => {
            const label = toolTitle(t.name)
            return (
              <SettingsExpander
                key={t.name}
                icon={<ToolIcon name={t.name} />}
                header={label}
                description={label === t.name ? undefined : t.name}
              >
                <p>{t.description}</p>
                <Code value={t.parameters} />
              </SettingsExpander>
            )
          })}
        </div>
      </Section>
    </>
  )
}

//endregion

//region 节点详情

const labels: Record<string, string> = {
  overview: '概览',
  history: '会话',
  tasks: '后台任务',
  mailbox: '信箱',
  context: '模型输入',
}
function AgentPanel({
  node,
  tab,
  pick,
  related,
}: {
  node: Item
  tab: string
  pick: (id: string) => void
  related: ReactNode
}) {
  const info = usePage(node, 'info', undefined, tab === 'overview')
  if (tab === 'context') return <Context node={node} />
  if (tab === 'history') return <SessionHistory key={node.key} node={node} />
  if (tab === 'tasks') return <Tasks node={node} />
  if (tab === 'mailbox') return <Mailbox node={node} pick={pick} />
  return (
    <Load result={info}>
      {(data) => <Overview node={node} info={data} related={related} />}
    </Load>
  )
}
function ChatPanel({ node }: { node: Item }) {
  const result = usePage(node, 'chat')
  const adapter = usePage(node, 'adapter')
  return (
    <Load result={result}>
      {(info) => (
        <>
          <Block name="会话信息">
            <Field label="会话标题">{node.label !== node.key ? node.label : info.title}</Field>
            <Field label="平台">{platformNames[info.platform] ?? info.platform}</Field>
            <Field label="聊天 Agent">{info.agentId}</Field>
          </Block>
          <Load result={adapter}>
            {(platform) => (
              <Block name="适配器">
                <Field label="类型">
                  <span title={platform.adapter}>{adapterNames[platform.adapter] ?? platform.adapter}</span>
                </Field>
                <Field label="平台能力">
                  {platform.capabilities.length
                    ? platform.capabilities.map((name, index) => (
                        <span className="capability" key={name} title={name}>
                          {capabilityNames[name] ?? name}
                          {index < platform.capabilities.length - 1 && '、'}
                        </span>
                      ))
                    : '无'}
                </Field>
              </Block>
            )}
          </Load>
          {info.scheduler && (
            <Section name="调度器">
              <div className="settings-list">
                <div className="block">
                  <Field label="本轮运行">{info.scheduler.runInFlight ? '运行中' : '空闲'}</Field>
                  <Field label="防抖">{info.scheduler.debounceWaiting ? '等待中' : '未等待'}</Field>
                  <Field label="阻断原因">{info.scheduler.holds.join(', ') || '无'}</Field>
                </div>
                <SettingsExpander
                  header="本轮触发原因"
                  icon={<FlashRegular />}
                  description={triggerLabels(info.scheduler.runTriggers).join('、') || '无'}
                >
                  <Code value={info.scheduler.runTriggers} />
                </SettingsExpander>
                <SettingsExpander
                  header="当前步骤原因"
                  icon={<FlashRegular />}
                  description={triggerLabels(info.scheduler.stepTriggers).join('、') || '无'}
                >
                  <Code value={info.scheduler.stepTriggers} />
                </SettingsExpander>
                {Object.entries(info.scheduler.sources).map(([name, source]) => (
                  <SettingsExpander
                    key={name}
                    header={'唤醒源 · ' + name}
                    icon={<ClockRegular />}
                    description={[{ idle: '空闲', waiting: '等待中', ready: '已就绪' }[source.state],
                      ...triggerLabels(source.reasons ?? [])].join(' · ')}
                  >
                    <Code value={source} />
                  </SettingsExpander>
                ))}
                <SettingsExpander
                  header="待处理触发"
                  icon={<ClockRegular />}
                  description={triggerLabels(info.scheduler.pending).join('、') || '无'}
                >
                  <Code value={info.scheduler.pending} />
                </SettingsExpander>
              </div>
            </Section>
          )}
          <Raw value={node.label === node.key ? info : { ...info, title: node.label }} />
        </>
      )}
    </Load>
  )
}

function PlatformPanel({ node }: { node: Item }) {
  const result = usePage(node, 'client')
  return (
    <Load result={result}>
      {(info) => (
        <>
          <Block name={kindNames[node.kind] + '信息'}>
            <Field label="平台">{platformNames[info.platform] ?? info.platform}</Field>
            <>
              <Field label="运行状态">{node.state !== 'STOPPED' ? '运行中' : '已停止'}</Field>
              <Field label="连接状态">
                <Status value={node.state} />
              </Field>
              <Field label="已绑定会话">{info.chatIds.length}</Field>
            </>
          </Block>
          <Raw value={info} />
        </>
      )}
    </Load>
  )
}

//endregion

//region 详情页

interface Props {
  node: Item
  chart: Graph
  pick: (id: string) => void
}
export function Inspector({ node, chart, pick }: Props) {
  const [tab, go] = useState('overview')
  const [layout, setLayout] = useState(() => localStorage.getItem('inspector.chatLayout') ?? 'auto')
  const body = useRef<HTMLDivElement>(null)
  useLayoutEffect(() => body.current?.scrollTo(0, 0), [tab])
  const heading = title(primaryChat(node, chart) ?? node)
  const tabs = node.kind === 'agent' ? ['overview', 'history', 'tasks', 'mailbox', 'context'] : ['overview']
  const status = useFeed(() => feed.status)
  return (
    <section className="inspector" data-layout={layout} aria-label={heading + ' 详情'}>
      <div className="panel-head">
        <Glyph node={node} />
        <div className="clip">
          <div className="panel-title">
            <h2 className="ellipsis" title={heading}>
              {heading}
            </h2>
            <Status value={node.state} />
          </div>
          <div className="identifier">
            <small className="ellipsis" title={node.key}>
              {node.key}
            </small>
            <Copy text={node.key} />
          </div>
        </div>
      </div>
      {tabs.length > 1 && (
        <div className="panel-tabs">
          <TabList selectedValue={tab} onTabSelect={(_, d) => go(String(d.value))}>
            {tabs.map((t) => (
              <Tab value={t} key={t}>
                {labels[t]}
              </Tab>
            ))}
          </TabList>
          {tab === 'history' && (
            <Menu>
              <MenuTrigger disableButtonEnhancement>
                <Button icon={<OrganizationRegular />} appearance="subtle" aria-label="消息布局">
                  <span className="wide">布局</span>
                </Button>
              </MenuTrigger>
              <MenuPopover>
                <MenuList>
                  {([
                    ['auto', '自动布局', OrganizationRegular],
                    ['left', '全部靠左', TextAlignLeftRegular],
                    ['split', '左右分列', ArrowAutofitWidthRegular],
                  ] as const).map(([value, label, Icon]) => (
                    <MenuItem key={value} icon={<Icon />} secondaryContent={layout === value ? <CheckmarkRegular /> : null}
                      onClick={() => {
                        localStorage.setItem('inspector.chatLayout', value)
                        setLayout(value)
                      }}>
                      {label}
                    </MenuItem>
                  ))}
                </MenuList>
              </MenuPopover>
            </Menu>
          )}
        </div>
      )}
      {node.kind === 'agent' && tab === 'history' && <LiveWork node={node} />}
      <div ref={body} className={'panel-body ' + (tab === 'overview' ? 'overview ' + node.kind : '')}>
        {status !== '已连接' && <div className="notice">实时连接已断开，正在重新连接</div>}
        {node.kind === 'agent' ? (
          <AgentPanel
            node={node}
            tab={tab}
            pick={pick}
            related={<Related node={node} graph={chart} pick={pick} />}
          />
        ) : node.kind === 'chat' ? (
          <ChatPanel node={node} />
        ) : node.kind === 'task' ? (
          <Tasks node={node} />
        ) : (
          <PlatformPanel node={node} />
        )}
        {tab === 'overview' && node.kind !== 'agent' && <Related node={node} graph={chart} pick={pick} />}
      </div>
    </section>
  )
}

//endregion
