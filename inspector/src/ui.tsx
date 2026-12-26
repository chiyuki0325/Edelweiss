import { useMemo, useState, type ReactNode, type ReactElement } from 'react'
import { copyToClipboard, fluentComponents } from '@pstrikez/fluent-winui-theme'
import {
  BotColor,
  BotSparkleColor,
  ChatMultipleColor,
  CheckmarkRegular,
  ChevronRightRegular,
  CopyRegular,
  ImageColor,
  NotebookColor,
  PuzzlePieceColor,
  ClockColor,
  PeopleColor,
  ClipboardTaskColor,
  MailInboxRegular,
} from '@fluentui/react-icons'
import { isJson, JsonText } from './JsonText'
import { busy, stateName, type Item } from './protocol'

export const {
  Button,
  TabList,
  Tab,
  Select,
  Input,
  Tooltip,
  Spinner,
  Menu,
  MenuTrigger,
  MessageBar,
  MessageBarBody,
  MessageBarTitle,
  MenuList,
  MenuItem,
  MenuPopover,
  FluentProvider,
} = fluentComponents

//region 操作与图标

export function Action({
  label,
  icon,
  onClick,
  active,
  disabled,
}: {
  label: string
  icon: ReactElement
  onClick: () => void
  active?: boolean
  disabled?: boolean
}) {
  return (
    <Tooltip content={label} relationship="label">
      <Button
        appearance="subtle"
        aria-label={label}
        aria-pressed={active}
        disabled={disabled}
        icon={icon}
        onClick={onClick}
      />
    </Tooltip>
  )
}

export function Copy({ text }: { text: string }) {
  const [status, set] = useState('')
  return (
    <Action
      label={status || '复制'}
      icon={status === '已复制' ? <CheckmarkRegular /> : <CopyRegular />}
      onClick={async () => {
        set((await copyToClipboard(text)) ? '已复制' : '复制失败')
        setTimeout(() => set(''), 1500)
      }}
    />
  )
}

export const tone = (n: Item) =>
  n.kind !== 'agent' ? n.kind : n.label === 'VISION' ? 'vision' : n.label === 'SUBAGENT' ? 'child' : 'agent'

const platformIcons: Record<string, string> = {
  telegram: './platforms/telegram.svg',
  onebot: './platforms/onebot.png',
  qqbot: './platforms/qq.png',
}

export function Glyph({ node }: { node: Item }) {
  const platformIcon = platformIcons[node.key]
  const icons = {
    client: platformIcon ? <img src={platformIcon} alt="" draggable={false} /> : <PeopleColor />,
    group: <ClockColor />,
    adapter: <PuzzlePieceColor />,
    chat: <ChatMultipleColor />,
    agent: node.label === 'MEMORY' ? <NotebookColor /> : <BotColor />,
    child: <BotSparkleColor />,
    vision: <ImageColor />,
    task: <ClipboardTaskColor />,
  }
  return <span className={'glyph ' + tone(node)}>{icons[tone(node)]}</span>
}

export function ReasoningIcon() {
  return (
    <svg width="1em" height="1em" viewBox="0 0 16 16" aria-hidden="true" className="reasoning-icon">
      <use href="./reasoning.svg#reasoning" />
    </svg>
  )
}

export function Status({ value }: { value?: string | null }) {
  if (!value) return null
  const color = busy(value)
    ? 'busy'
    : ['CONNECTED', 'ONLINE', 'COMPLETED'].includes(value)
      ? 'good'
      : ['FAILED', 'DISCONNECTED', 'ABORTED'].includes(value)
        ? 'bad'
        : 'idle'
  return (
    <span className={'status ' + color} title={value}>
      {value === 'REASONING' && <ReasoningIcon />}
      {stateName(value)}
    </span>
  )
}

//endregion

//region 信息展示

export function Pager({ page, previous, next }: { page: number; previous?: () => void; next?: () => void }) {
  return (
    <nav className="pager" aria-label="分页">
      <Button disabled={!previous} onClick={previous}>
        上一页
      </Button>
      <span aria-live="polite">第 {page} 页</span>
      <Button disabled={!next} onClick={next}>
        下一页
      </Button>
    </nav>
  )
}

export function Empty({ children }: { children: ReactNode }) {
  return (
    <div className="empty">
      <MailInboxRegular />
      {children}
    </div>
  )
}

interface SectionProps {
  name: string
  children: ReactNode
  action?: ReactNode
}

export function Section({ name, children, action }: SectionProps) {
  return (
    <section>
      <div className="section-title">
        <strong>{name}</strong>
        {action}
      </div>
      {children}
    </section>
  )
}

export function Block({ children, ...props }: SectionProps) {
  return (
    <Section {...props}>
      <div className="block">{children}</div>
    </Section>
  )
}

export function Field({ label, children, icon }: { label: string; children: ReactNode; icon?: ReactNode }) {
  return (
    <div className="field">
      {icon}
      <span>{label}</span>
      <div>{children ?? '—'}</div>
    </div>
  )
}

export function Fold({
  title,
  sub,
  icon,
  tag,
  children,
  open = false,
}: {
  title: ReactNode
  sub?: ReactNode
  icon?: ReactNode
  tag?: ReactNode
  children: ReactNode
  open?: boolean
}) {
  const [expanded, set] = useState(open)
  return (
    <details className="fold" open={expanded} onToggle={(e) => set(e.currentTarget.open)}>
      <summary>
        {icon}
        <div className="clip">
          <div className="ellipsis">{title}</div>
          {sub && <small className="ellipsis">{sub}</small>}
        </div>
        {tag}
        <ChevronRightRegular className="caret" />
      </summary>
      {expanded && <div className="fold-body">{children}</div>}
    </details>
  )
}

function Code({ value }: { value: unknown }) {
  const text = useMemo(
    () => (typeof value === 'string' ? value : (JSON.stringify(value, null, 2) ?? 'null')),
    [value],
  )
  const highlight = useMemo(() => typeof value !== 'string' || isJson(text), [value, text])
  const [full, set] = useState(false)
  const visible = full ? text : text.slice(0, 12000)
  return (
    <div className="code">
      <Copy text={text} />
      <pre>{highlight ? <JsonText text={visible} /> : visible}</pre>
      {text.length > 12000 && (
        <button className="link" onClick={() => set(!full)}>
          {full ? '收起' : '显示全部'}
        </button>
      )}
    </div>
  )
}

export function Raw({ value, label = '原始数据' }: { value: unknown; label?: string }) {
  const [open, set] = useState(false)
  return (
    <details className="raw" onToggle={(e) => set(e.currentTarget.open)}>
      <summary>{label}</summary>
      {open && <Code value={value} />}
    </details>
  )
}
export { Code }

//endregion
