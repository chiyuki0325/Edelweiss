import { useEffect, useState } from 'react'
import { CubeRegular, DesktopPulseRegular, FlowchartRegular, FolderRegular } from '@fluentui/react-icons'
import { feed, useFeed } from './live'
import { subtitle, title, type Graph, type Item } from './protocol'
import type { Session } from './Session'
import { Glyph } from './ui'

//region 页签导航

const fixed = [
  { value: 'map', header: '拓扑图', icon: <FlowchartRegular /> },
  { value: 'models', header: '模型', icon: <CubeRegular /> },
  { value: 'system', header: '系统信息', icon: <DesktopPulseRegular /> },
  { value: 'files', header: '文件', icon: <FolderRegular /> },
]

function isNode(value: string) {
  return !fixed.some((tab) => tab.value === value)
}

function currentPage(admin: boolean) {
  const node = new URLSearchParams(location.search).get('node')
  if (node && isNode(node)) return node
  const view = history.state?.view
  return admin && fixed.some((tab) => tab.value === view) ? String(view) : 'map'
}

function navigate(value: string) {
  const url = new URL(location.href)
  if (isNode(value)) url.searchParams.set('node', value)
  else url.searchParams.delete('node')
  history.pushState(isNode(value) ? null : { view: value }, '', url)
}

interface Tabs {
  open: string[]
  recent: string[]
}

function visit({ open, recent }: Tabs, value: string): Tabs {
  return {
    open: isNode(value) && !open.includes(value) ? [...open, value] : open,
    recent: [value, ...recent.filter((id) => id !== value)],
  }
}

function initialTabs(storageKey: string, admin: boolean) {
  const open = JSON.parse(sessionStorage.getItem(storageKey) ?? '[]') as string[]
  return visit({ open, recent: ['map'] }, currentPage(admin))
}

export function useWorkspaceTabs(graph: Graph, { admin, chatId }: Session) {
  const storageKey = 'inspector.nodeTabs:' + (admin ? 'admin' : chatId)
  const [tabs, setTabs] = useState(() => initialTabs(storageKey, admin))
  const active = tabs.recent[0]
  useEffect(() => {
    sessionStorage.setItem(storageKey, JSON.stringify(tabs.open))
  }, [tabs.open])
  useEffect(() => {
    const restore = () => setTabs((previous) => visit(previous, currentPage(admin)))
    window.addEventListener('popstate', restore)
    return () => window.removeEventListener('popstate', restore)
  }, [])

  function select(value: string) {
    if (value === active) return
    navigate(value)
    setTabs(visit(tabs, value))
  }

  function close(value: string) {
    if (!isNode(value)) return
    const recent = tabs.recent.filter((id) => id !== value)
    if (active === value) navigate(recent[0])
    setTabs({ open: tabs.open.filter((id) => id !== value), recent })
  }

  useEffect(() => {
    if (!isNode(active)) return
    function keydown(e: KeyboardEvent) {
      if (!e.ctrlKey || e.shiftKey || e.altKey || e.defaultPrevented || e.key.toLowerCase() !== 'w') return
      e.preventDefault()
      close(active)
    }
    window.addEventListener('keydown', keydown)
    return () => window.removeEventListener('keydown', keydown)
  }, [tabs])

  const nodes = new Map(graph.nodes.map((node) => [node.id, node]))
  const items = [
    ...(admin ? fixed : fixed.slice(0, 1)),
    ...tabs.open.map((id) => {
      const node = nodes.get(id)
      const header = node ? tabTitle(node, graph) : id
      return {
        value: id,
        header,
        icon: node && <NodeIcon node={node} active={active === id} />,
        closable: true,
        closeLabel: '关闭 ' + header,
      }
    }),
  ]
  return { active, items, open: tabs.open, nodes, select, close }
}

//endregion

function tabTitle(node: Item, graph: Graph) {
  if (node.kind !== 'agent') return title(node)
  if (node.label === 'CHAT') {
    const chatId = graph.edges.find((e) => e.kind === 'primary' && e.to === node.id)?.from
    const chat = graph.nodes.find((n) => n.id === chatId)
    if (chat) return title(chat)
  }
  return subtitle(node)
}

function NodeIcon({ node, active }: { node: Item; active: boolean }) {
  const lit = useFeed(() => feed.active(node.id))
  return (
    <span className="tab-icon">
      <Glyph node={node} />
      {!active && lit && <i />}
    </span>
  )
}
