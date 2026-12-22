import { useEffect, useState } from 'react'
import { ArrowSyncRegular } from '@fluentui/react-icons'
import { SettingsExpander } from '@pstrikez/fluent-winui-theme'
import { feed, useFeed } from './live'
import { Action, Empty, Field, Section, Spinner, Select } from './ui'
import { num, percent, title, type Graph } from './protocol'

import { total, type Counts, type Report } from './usage'
import { ModelRequests } from './ModelRequests'
import { ModelIcon } from './ModelIcon'
import { UsageChart } from './UsageChart'

//region 用量与图表

const protocols: Record<string, string> = {
  CHAT_COMPLETIONS: 'Chat Completions',
  RESPONSES: 'Responses',
  ANTHROPIC_MESSAGES: 'Anthropic Messages',
}

function rate(t: Counts) {
  return t.calls ? percent(t.cacheReadTokens, t.cacheMeasuredInputTokens) : '—'
}

//endregion

//region 模型页

export function Models({ graph }: { graph: Graph }) {
  const [hours, range] = useState(24)
  const [chat, choose] = useState('')
  const [data, show] = useState<Report>()
  const [error, fail] = useState('')
  const [refresh, reload] = useState(0)
  const connected = useFeed(() => feed.status === '已连接')
  useEffect(() => {
    let timer = 0
    const controller = new AbortController()
    fetch('/api/models?hours=' + hours, { signal: controller.signal })
      .then(async (res) => {
        if (!res.ok) throw Error('读取模型用量失败 HTTP ' + res.status)
        const report = await res.json()
        if (controller.signal.aborted) return
        show(report)
        fail('')
      })
      .catch((e) => {
        if (!controller.signal.aborted) fail(e.message)
      })
    const off = feed.listen((u) => {
      if (
        timer ||
        ![
          'requestStarted',
          'requestCompleted',
          'requestFailed',
          'requestRetried',
          'compactionStarted',
          'compactionCompleted',
          'compactionFailed',
        ].includes(u.event?.type ?? '')
      )
        return
      timer = window.setTimeout(() => {
        timer = 0
        reload((n) => n + 1)
      }, 500)
    })
    return () => {
      off()
      controller.abort()
      clearTimeout(timer)
    }
  }, [hours, connected, refresh])

  const chats = new Map(graph.nodes.filter((n) => n.kind === 'chat').map((n) => [n.key, title(n)]))
  const ids = new Set([...chats.keys(), ...(data?.buckets ?? []).map((b) => b.chatId)])
  const rows = data?.buckets.filter((b) => !chat || b.chatId === chat) ?? []
  const keys = new Set([...Object.keys(data?.models ?? {}), ...rows.map((b) => b.modelKey)])
  const sum = total(rows)
  const models = [...keys]
    .map((key) => {
      const usage = rows.filter((b) => b.modelKey === key)
      return { key, usage, info: data?.models[key], stats: total(usage) }
    })
    .sort((a, b) => b.stats.calls - a.stats.calls)
  return (
    <div className="models">
      <div className="models-content">
        <div className="model-toolbar">
          <h2>模型用量</h2>
          <div className="spacer" />
          <Select aria-label="会话" value={chat} onChange={(e) => choose(e.target.value)}>
            <option value="">全部会话</option>
            {[...ids].map((id) => (
              <option key={id} value={id}>
                {chats.get(id) ?? id}
              </option>
            ))}
          </Select>
          <Select
            aria-label="统计范围"
            value={hours}
            onChange={(e) => {
              show(undefined)
              range(Number(e.target.value))
            }}
          >
            <option value="24">近 24 小时</option>
            <option value="168">近 7 天</option>
            <option value="720">近 30 天</option>
          </Select>
          <Action label="刷新" icon={<ArrowSyncRegular />} onClick={() => reload((v) => v + 1)} />
        </div>
        {error && <div className="notice">{error}</div>}
        {data ? (
          <>
            <div className="totals block">
              <div>
                <small>请求次数</small>
                <strong>{num(sum.calls)}</strong>
              </div>
              <div>
                <small>输入 tokens</small>
                <strong>{num(sum.inputTokens)}</strong>
              </div>
              <div>
                <small>输出 tokens</small>
                <strong>{num(sum.outputTokens)}</strong>
              </div>
              <div>
                <small>缓存命中率</small>
                <strong>{rate(sum)}</strong>
              </div>
            </div>
            <UsageChart data={data} rows={rows} />
            <Section name="模型明细">
              <div className="settings-list">
                {!models.length && <Empty>没有模型配置或用量记录</Empty>}
                {models.map(({ key, info, usage, stats }) => (
                  <SettingsExpander
                    key={key}
                    icon={<ModelIcon name={info?.name ?? key} />}
                    header={
                      <span className="model-heading">
                        <span className="ellipsis">{info?.name ?? key}</span>
                        <span className="model-meta">
                          {info && info.name !== key && <span className="ellipsis">{key}</span>}
                          <span>{num(stats.calls)} 次请求</span>
                          {stats.failures > 0 && (
                            <span className="failure-summary">{num(stats.failures)} 次失败</span>
                          )}
                          {stats.calls > 0 && (
                            <span className="model-tokens">
                              输入 {num(stats.inputTokens)}　输出 {num(stats.outputTokens)}
                            </span>
                          )}
                        </span>
                      </span>
                    }
                    action={
                      stats.calls ? (
                        <span className="model-cache">
                          缓存命中率 <span>{rate(stats)}</span>
                        </span>
                      ) : undefined
                    }
                  >
                    <div className="model-details">
                      {info && (
                        <>
                          <Field label="协议">{protocols[info.format] ?? info.format}</Field>
                          <Field label="上下文窗口">{num(info.contextWindowTokens)} tokens</Field>
                        </>
                      )}
                      <Field label="失败 / 重试">
                        {num(stats.failures)} / {num(stats.retries)}
                      </Field>
                      <Field label="输入 tokens">{num(stats.inputTokens)}</Field>
                      <Field label="输出 tokens">{num(stats.outputTokens)}</Field>
                      <Field label="缓存命中 / 已上报输入">
                        {num(stats.cacheReadTokens)} / {num(stats.cacheMeasuredInputTokens)}
                      </Field>
                      <Field label="已上报缓存的请求">
                        {num(stats.cacheMeasuredCalls)} / {num(stats.calls)}
                      </Field>
                      {!chat && usage.length > 0 && (
                        <>
                          <h4>按会话统计</h4>
                          {[...new Set(usage.map((b) => b.chatId))].map((id) => {
                            const t = total(usage.filter((b) => b.chatId === id))
                            return (
                              <Field key={id} label={chats.get(id) ?? id}>
                                {num(t.calls)} 次请求　缓存命中率 {rate(t)}
                              </Field>
                            )
                          })}
                        </>
                      )}
                    </div>
                  </SettingsExpander>
                ))}
              </div>
            </Section>
            <small>含当前小时。缓存命中率只统计提供方上报了缓存读取量的请求，按输入 token 加权。</small>
            <ModelRequests key={chat} chat={chat} hours={hours} refresh={refresh} />
          </>
        ) : (
          !error && <Spinner label="读取用量" />
        )}
      </div>
    </div>
  )
}

//endregion
