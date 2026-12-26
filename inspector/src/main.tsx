import '@pstrikez/fluent-winui-theme/base.css'
import '@xyflow/react/dist/style.css'
import './styles.css'
import '@pstrikez/fluent-winui-theme/winui.css'
import { Activity, useEffect, useRef, useState } from 'react'
import { createRoot } from 'react-dom/client'
import { ReactFlowProvider } from '@xyflow/react'
import { TabView, useWinuiTheme, WinuiStringsProvider, type ThemeMode } from '@pstrikez/fluent-winui-theme'
import {
  BrightnessHighRegular,
  CheckmarkRegular,
  DarkThemeRegular,
  DismissRegular,
  FilterRegular,
  WeatherMoonRegular,
  OrganizationRegular,
  SearchRegular,
  ArrowAutofitWidthRegular,
  ArrowAutofitHeightRegular,
} from '@fluentui/react-icons'
import {
  Button,
  Empty,
  FluentProvider,
  Glyph,
  Input,
  Menu,
  MenuItem,
  MenuList,
  MenuPopover,
  MenuTrigger,
  Spinner,
  Status,
} from './ui'
import { kindNames, title, type Item, type Kind } from './protocol'
import { feed, useFeed } from './live'
import { Explorer } from './Explorer'
import { System } from './System'
import { Models } from './Models'
import { groupIdle } from './groups'
import { Topology } from './Topology'
import { Inspector } from './Inspector'
import { SessionGate, SignOut, type Session } from './Session'
import { useWorkspaceTabs } from './WorkspaceTabs'

const themes = { system: '跟随系统', light: '浅色', dark: '深色' }
//region 节点搜索

function Search({ nodes, choose }: { nodes: Item[]; choose: (key: string) => void }) {
  const [open, setOpen] = useState(false)
  const [query, set] = useState('')
  const [index, highlight] = useState(0)
  const input = useRef<HTMLInputElement>(null)
  const rows = nodes.filter((n) =>
    [n.label, n.key, title(n), kindNames[n.kind]].join(' ').toLowerCase().includes(query.trim().toLowerCase()),
  )
  function select(n: Item) {
    choose(n.id)
    set('')
    input.current?.blur()
    setOpen(false)
  }
  return (
    <div
      className="search"
      onBlur={(e) => {
        if (!e.currentTarget.contains(e.relatedTarget)) setOpen(false)
      }}
    >
      <Input
        ref={input}
        aria-label="搜索节点"
        placeholder="搜索节点或 ID"
        contentAfter={
          <>
            {query && (
              <button
                onClick={() => {
                  set('')
                  input.current?.focus()
                }}
                aria-label="清除搜索"
              >
                <DismissRegular />
              </button>
            )}
            <SearchRegular />
          </>
        }
        value={query}
        onFocus={() => {
          setOpen(true)
          highlight(0)
        }}
        onChange={(_, d) => {
          set(d.value)
          highlight(0)
          setOpen(true)
        }}
        onKeyDown={(e) => {
          if (e.nativeEvent.isComposing) return
          if (e.key === 'Escape') input.current?.blur()
          if (e.key === 'Enter' && rows[index]) select(rows[index])
          if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
            e.preventDefault()
            const next = (index + rows.length + (e.key === 'ArrowDown' ? 1 : -1)) % Math.max(rows.length, 1)
            highlight(next)
            document.getElementById('result-' + next)?.scrollIntoView({ block: 'nearest' })
          }
        }}
      />
      {open && (
        <div className="results floating">
          {!rows.length && <Empty>没有匹配的节点</Empty>}
          {rows.map((n, i) => (
            <button
              className={'navrow' + (index === i ? ' current' : '')}
              key={n.id}
              id={'result-' + i}
              onMouseDown={(e) => e.preventDefault()}
              onClick={() => select(n)}
            >
              <Glyph node={n} />
              <span className="clip">
                <strong className="ellipsis">{title(n)}</strong>
                <small className="ellipsis">{n.key}</small>
              </span>
              <Status value={n.state} />
            </button>
          ))}
        </div>
      )}
    </div>
  )
}

//endregion

//region 应用入口

function App() {
  const [mode, setMode] = useState<ThemeMode>(() => (localStorage.getItem('theme') as ThemeMode) || 'system')
  const { theme, resolved } = useWinuiTheme(mode)
  return (
    <WinuiStringsProvider locale="zh-Hans">
      <FluentProvider theme={{ ...theme, fontFamilyBase: 'var(--ui-font)', fontFamilyNumeric: 'var(--ui-font)' }}>
        <div className={'app ' + resolved}>
          <SessionGate>
            {(session) => <Workspace session={session} mode={mode} setMode={setMode} resolved={resolved} />}
          </SessionGate>
        </div>
      </FluentProvider>
    </WinuiStringsProvider>
  )
}

function Workspace({
  session,
  mode,
  setMode,
  resolved,
}: {
  session: Session
  mode: ThemeMode
  setMode: (value: ThemeMode) => void
  resolved: string
}) {
  const graph = useFeed(() => feed.graph)
  const status = useFeed(() => feed.status)
  const { active, open, items, nodes, select, close } = useWorkspaceTabs(graph, session)
  const node = nodes.get(active)
  const toolbar = useRef<HTMLDivElement>(null)
  useEffect(() => {
    const strip = toolbar.current?.querySelector('[role="tablist"]')?.parentElement
    if (!strip) return
    const reveal = () =>
      strip
        .querySelector('[data-selected]')
        ?.scrollIntoView({ block: 'nearest', inline: 'nearest', behavior: 'instant' })
    const observer = new ResizeObserver(reveal)
    observer.observe(strip)
    const frame = requestAnimationFrame(reveal)
    return () => {
      observer.disconnect()
      cancelAnimationFrame(frame)
    }
  }, [active])
  const [expanded, setExpanded] = useState(new Set<string>())
  const [horizontal, orient] = useState(() => window.innerWidth >= 1150)
  const [filter, filterBy] = useState<Kind>()
  useEffect(() => feed.connect(), [])
  useEffect(() => {
    feed.select(node)
  }, [node?.id, node?.instanceId])
  const grouped = groupIdle(graph, expanded)
  const selectCard = (key: string) => {
    if (grouped.nodes.find((n) => n.id === key)?.kind !== 'group') return select(key)
    const next = new Set(expanded)
    if (!next.delete(key)) next.add(key)
    setExpanded(next)
  }
  const visible = filter
    ? grouped.nodes.filter((n) => n.kind === filter || (filter === 'agent' && n.kind === 'group'))
    : grouped.nodes
  const counts = (k: Kind) => graph.nodes.filter((n) => n.kind === k).length
  const filtered = {
    nodes: visible,
    edges: filter
      ? grouped.edges.filter((e) => visible.some((n) => n.id === e.from) && visible.some((n) => n.id === e.to))
      : grouped.edges,
  }
  const lists: Kind[] = ['client', 'chat', 'agent', 'task']
  return (
    <>
      <header>
        <div className="brand">
          <img src="./edelweiss.svg" alt="" />
          <strong>Edelweiss</strong>
          <span>Inspector</span>
        </div>
        <Search nodes={graph.nodes} choose={select} />
        <div className="header-right">
          {status !== '已连接' && (
            <>
              <span className="status idle" role="status">
                {status}
              </span>
              <span className="rule" />
            </>
          )}
          <Menu>
            <MenuTrigger disableButtonEnhancement>
              <Button
                icon={resolved === 'light' ? <BrightnessHighRegular /> : <WeatherMoonRegular />}
                aria-label="外观"
                appearance="subtle"
              />
            </MenuTrigger>
            <MenuPopover>
              <MenuList>
                {(Object.keys(themes) as ThemeMode[]).map((t) => (
                  <MenuItem
                    key={t}
                    icon={
                      t === 'system' ? (
                        <DarkThemeRegular />
                      ) : t === 'light' ? (
                        <BrightnessHighRegular />
                      ) : (
                        <WeatherMoonRegular />
                      )
                    }
                    secondaryContent={mode === t ? <CheckmarkRegular /> : null}
                    onClick={() => {
                      setMode(t)
                      localStorage.setItem('theme', t)
                    }}
                  >
                    {themes[t]}
                  </MenuItem>
                ))}
              </MenuList>
            </MenuPopover>
          </Menu>
          <SignOut />
        </div>
      </header>
      <main>
        <div className="workspace">
          <div className="toolbar" ref={toolbar}>
            <TabView
              ariaLabel="主视图"
              className="workspace-tabs"
              items={items}
              selectedValue={active}
              onSelect={select}
              onClose={close}
            />
            {active === 'map' && (
              <div className="map-actions">
                <Menu>
                  <MenuTrigger disableButtonEnhancement>
                    <Button appearance="subtle" icon={<FilterRegular />} aria-label="筛选节点">
                      <span className="wide">{filter ? kindNames[filter] : '筛选'}</span>
                    </Button>
                  </MenuTrigger>
                  <MenuPopover>
                    <MenuList>
                      <MenuItem icon={!filter ? <CheckmarkRegular /> : null} onClick={() => filterBy(undefined)}>
                        全部节点
                      </MenuItem>
                      {lists.map((k) => (
                        <MenuItem
                          key={k}
                          icon={filter === k ? <CheckmarkRegular /> : null}
                          secondaryContent={counts(k)}
                          onClick={() => filterBy(k)}
                        >
                          {kindNames[k]}
                        </MenuItem>
                      ))}
                    </MenuList>
                  </MenuPopover>
                </Menu>
                <Menu>
                  <MenuTrigger disableButtonEnhancement>
                    <Button icon={<OrganizationRegular />} appearance="subtle" aria-label="布局">
                      <span className="wide">布局</span>
                    </Button>
                  </MenuTrigger>
                  <MenuPopover>
                    <MenuList>
                      <MenuItem
                        icon={<ArrowAutofitHeightRegular />}
                        secondaryContent={!horizontal ? <CheckmarkRegular /> : null}
                        onClick={() => orient(false)}
                      >
                        纵向排列
                      </MenuItem>
                      <MenuItem
                        icon={<ArrowAutofitWidthRegular />}
                        secondaryContent={horizontal ? <CheckmarkRegular /> : null}
                        onClick={() => orient(true)}
                      >
                        横向排列
                      </MenuItem>
                    </MenuList>
                  </MenuPopover>
                </Menu>
              </div>
            )}
          </div>
          <div className="workspace-content">
            <div className="canvas" inert={active !== 'map'}>
              {!visible.length ? (
                status === '已连接' ? (
                  <Empty>{filter ? '当前筛选下没有节点' : '暂无运行节点'}</Empty>
                ) : (
                  <Spinner label={status} />
                )
              ) : (
                <ReactFlowProvider key={filter ?? 'all'}>
                  <Topology graph={filtered} pick={selectCard} horizontal={horizontal} />
                </ReactFlowProvider>
              )}
            </div>
            {session.admin && (
              <Activity mode={active === 'models' ? 'visible' : 'hidden'}>
                <Models graph={graph} />
              </Activity>
            )}
            {session.admin && (
              <Activity mode={active === 'system' ? 'visible' : 'hidden'}>
                <System graph={graph} />
              </Activity>
            )}
            {session.admin && (
              <Activity mode={active === 'files' ? 'visible' : 'hidden'}>
                <Explorer />
              </Activity>
            )}
            {open.map((id) => {
              const item = nodes.get(id)
              return (
                <Activity key={id} mode={active === id ? 'visible' : 'hidden'}>
                  {item ? (
                    <Inspector key={item.instanceId} node={item} chart={graph} pick={select} />
                  ) : (
                    <div className="missing-node">
                      {status !== '已连接' || !graph.nodes.length ? (
                        <Spinner label={status === '已连接' ? '加载中' : status} />
                      ) : (
                        <Empty>
                          该节点已离开运行拓扑<small>{id}</small>
                        </Empty>
                      )}
                    </div>
                  )}
                </Activity>
              )
            })}
          </div>
        </div>
      </main>
    </>
  )
}
createRoot(document.getElementById('root')!).render(<App />)

//endregion
