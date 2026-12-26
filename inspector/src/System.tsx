import { ArrowSyncRegular, CloudColor, CodeBlockColor, DatabaseColor, LaptopColor } from '@fluentui/react-icons'
import { title, type Graph } from './protocol'
import { Action, Empty, Field, Section, Spinner } from './ui'
import { bytes, sandboxName, type Sandbox } from './sandboxes'
import { feed, useReport } from './live'

interface SystemInfo {
  hostname: string
  os: string
  kernel: string
  arch: string
  cpu: string
  cores: number
  uptime: number | null
  memoryTotal: number
  memoryAvailable: number
  swapTotal: number
  swapFree: number
}
type Probe = SystemInfo | { error: string }
interface Report {
  host: Probe
  jvm: { version: string; heapUsed: number; heapMax: number; uptime: number }
  sandboxes: (Sandbox & { system: Probe })[]
}

function uptime(seconds: number | null) {
  if (seconds == null) return '未知'
  const days = Math.floor(seconds / 86400)
  const hours = Math.floor(seconds / 3600) % 24
  return (days ? days + ' 天 ' : '') + (hours ? hours + ' 小时 ' : '') + (Math.floor(seconds / 60) % 60) + ' 分钟'
}

function Memory({ label, used, total }: { label: string; used: number; total: number }) {
  if (total <= 0) return null
  const percent = Math.min(100, Math.max(0, Math.round((used * 100) / total)))
  return (
    <div className="memory">
      <div className="row">
        <span>{label}</span>
        <span>
          {bytes(used)} / {bytes(total)}　{percent}%
        </span>
      </div>
      <progress className="usage-bar" aria-label={label} max="100" value={percent} />
    </div>
  )
}

function Machine({ info, sandbox, chats }: { info: Probe; sandbox?: Sandbox; chats?: string[] }) {
  const label = sandbox ? sandboxName(sandbox) : '宿主机'
  const Icon =
    !sandbox || sandbox.type === 'local' ? LaptopColor : sandbox.type === 'ssh' ? CloudColor : DatabaseColor
  return (
    <section className="machine">
      <div className="machine-summary">
        <Icon aria-hidden />
        <div className="machine-name">
          <strong>
            {label}
            {'hostname' in info && <span>　{info.hostname}</span>}
          </strong>
          <small>{'error' in info ? '无法读取系统信息' : info.os + '　' + info.arch}</small>
        </div>
        {'error' in info ? (
          <span className="failure-summary">{info.error}</span>
        ) : (
          <Memory label="内存" total={info.memoryTotal} used={info.memoryTotal - info.memoryAvailable} />
        )}
      </div>
      {(!('error' in info) || chats) && (
        <div className="machine-info">
          {'error' in info ? null : (
            <>
              <Field label="处理器">
                {info.cpu}　{info.cores} 个逻辑处理器
              </Field>
              <Field label="内核版本">{info.kernel}</Field>
              <Field label="运行时间">{uptime(info.uptime)}</Field>
              <Field label="可用内存">{bytes(info.memoryAvailable)}</Field>
              {info.swapTotal > 0 && (
                <Field label="交换空间">
                  {bytes(info.swapTotal - info.swapFree)} / {bytes(info.swapTotal)}
                </Field>
              )}
            </>
          )}
          {chats && <Field label="关联会话">{chats.join('、')}</Field>}
        </div>
      )}
    </section>
  )
}

export function System({ graph }: { graph: Graph }) {
  const { data, error, at } = useReport<Report>('system')
  const chats = new Map(graph.nodes.filter((n) => n.kind === 'chat').map((node) => [node.key, title(node)]))
  return (
    <div className="system-page">
      <div className="system-content">
        <div className="row">
          <h2>系统信息</h2>
          <div className="spacer" />
          {at && <small>{new Date(at).toLocaleTimeString('zh-CN', { hour12: false })} 更新</small>}
          <Action icon={<ArrowSyncRegular />} label="刷新" onClick={() => feed.refreshSystem()} />
        </div>
        {error ? (
          <Empty>{error}</Empty>
        ) : !data ? (
          <Spinner label="正在读取系统信息" />
        ) : (
          <>
            <Section name="主服务">
              <Machine info={data.host} />
              <div className="machine machine-summary">
                <CodeBlockColor aria-hidden />
                <div className="machine-name">
                  <strong>Java 虚拟机</strong>
                  <small>
                    {data.jvm.version}　已运行 {uptime(data.jvm.uptime)}
                  </small>
                </div>
                <Memory label="堆内存" total={data.jvm.heapMax} used={data.jvm.heapUsed} />
              </div>
            </Section>
            <Section name="沙箱">
              {!data.sandboxes.length && <Empty>尚未配置工作区</Empty>}
              {data.sandboxes.map((s) => (
                <Machine key={s.id} sandbox={s} info={s.system} chats={s.chats.map((id) => chats.get(id) ?? id)} />
              ))}
            </Section>
          </>
        )}
      </div>
    </div>
  )
}
