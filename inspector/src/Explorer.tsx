import { Fragment, useEffect, useRef, useState, type KeyboardEvent } from 'react'
import {
  ArrowClockwiseRegular,
  ArrowLeftRegular,
  ArrowRightRegular,
  ArrowUpRegular,
  ChevronDownRegular,
  ChevronRightRegular,
  ChevronUpRegular,
  DismissRegular,
  FolderOpenRegular,
  GridRegular,
  HomeRegular,
  ListRegular,
  PanelRightRegular,
  SearchRegular,
} from '@fluentui/react-icons'
import { Action, Button, Empty, Spinner } from './ui'
import { bytes, sandboxName, useRead, type Sandbox } from './sandboxes'
import { FileIcon, FilePreview, fileType, modified, type Entry } from './FilePreview'

interface Place {
  id?: string
  path: string
  query: string
}
interface Listing {
  entries: Entry[]
  truncated: boolean
  skipped: number
}
const home: Place = { path: '/', query: '' }
const collator = new Intl.Collator('zh-CN', { numeric: true, sensitivity: 'base' })
const columns = { name: '名称', modified: '修改日期', type: '类型', size: '大小' }
type Sort = keyof typeof columns

function compare(a: Entry, b: Entry, sort: Sort) {
  switch (sort) {
    case 'size':
      return (a.size ?? 0) - (b.size ?? 0)
    case 'modified':
      return (a.modified ?? 0) - (b.modified ?? 0)
    case 'type':
      return collator.compare(fileType(a), fileType(b))
    default:
      return collator.compare(a.name, b.name)
  }
}

function parent(path: string) {
  return path.slice(0, path.lastIndexOf('/')) || '/'
}

export function Explorer() {
  const [history, setHistory] = useState([home])
  const [index, setIndex] = useState(0)
  const current = history[index]
  const { id, path, query } = current
  const [selected, select] = useState<string>()
  const [search, setSearch] = useState('')
  const [address, edit] = useState<string>()
  const [sort, order] = useState<Sort>('name')
  const [reverse, flip] = useState(false)
  const [grid, setGrid] = useState(false)
  const [preview, showPreview] = useState(true)
  const [message, notify] = useState('')
  const [version, bump] = useState(0)
  const pane = useRef<HTMLDivElement>(null)
  const crumbs = useRef<HTMLDivElement>(null)
  useEffect(() => {
    if (crumbs.current) crumbs.current.scrollLeft = crumbs.current.scrollWidth
  }, [current, address])
  const searchInput = useRef<HTMLInputElement>(null)
  const catalog = useRead<Sandbox[]>('api/sandboxes')
  const boxes = catalog.data ?? []
  const box = boxes.find((b) => b.id === id)
  const listing = useRead<Listing>(
    id ? 'api/sandboxes/' + id + '/files?' + new URLSearchParams({ path, q: query }) : undefined,
  )
  const folder = box ? sandboxName(box) : '沙箱'
  const name = path === '/' ? folder : path.split('/').at(-1)
  const root: Entry[] = boxes.map((s) => ({ name: sandboxName(s), path: s.id, kind: 'sandbox', sandbox: s }))
  const rows = id
    ? listing.data?.entries
    : catalog.data &&
      root.filter((item) =>
        [item.name, item.sandbox?.hostname].join(' ').toLowerCase().includes(query.toLowerCase()),
      )
  const files = rows
    ?.slice()
    .sort(
      (a, b) =>
        Number(b.kind === 'directory') - Number(a.kind === 'directory') || (reverse ? -1 : 1) * compare(a, b, sort),
    )
  const item = files?.find((e) => e.path === selected)
  const error = message || (id ? listing.error : catalog.error)
  const parts = path.split('/').filter(Boolean)

  //region 导航

  function move(next: Place, at?: number) {
    if (at == null) {
      if (next.id !== id || next.path !== path || next.query !== query) {
        setHistory([...history.slice(0, index + 1), next])
        setIndex(index + 1)
      }
    } else setIndex(at)
    select(undefined)
    setSearch(next.query)
    edit(undefined)
    notify('')
    pane.current?.scrollTo(0, 0)
  }
  function jump(delta: number) {
    if (history[index + delta]) move(history[index + delta], index + delta)
  }
  function up() {
    if (query) move({ ...current, query: '' })
    else if (path === '/') move(home)
    else move({ id, path: parent(path), query: '' })
  }
  function refresh() {
    notify('')
    if (id) listing.reload()
    else catalog.reload()
    bump((x) => x + 1)
  }
  function open(entry: Entry) {
    if (entry.sandbox) move({ ...home, id: entry.sandbox.id })
    else if (entry.kind === 'directory') move({ ...home, id, path: entry.path })
    else if (entry.kind === 'file' && id) {
      const link = document.createElement('a')
      link.href = 'api/sandboxes/' + id + '/download?' + new URLSearchParams({ path: entry.path })
      link.download = entry.name
      link.click()
    }
  }
  function startEdit() {
    edit(box ? sandboxName(box) + ':' + path : '沙箱')
  }
  function openAddress(raw: string) {
    const value = raw.trim()
    if (!value || value === '沙箱') return move(home)
    const target = boxes.find((b) => value === sandboxName(b) || value.startsWith(sandboxName(b) + ':'))
    const next = target ?? box ?? (boxes.length === 1 ? boxes[0] : undefined)
    if (!next) {
      notify('请先选择沙箱')
      return
    }
    const location = target ? value.slice(sandboxName(target).length + 1) : value
    const segments = location.startsWith('/') || target ? [] : [...parts]
    for (const part of location.split('/')) {
      if (part === '..') segments.pop()
      else if (part && part !== '.') segments.push(part)
    }
    move({ ...home, id: next.id, path: '/' + segments.join('/') })
  }
  useEffect(() => {
    const handle = (event: globalThis.KeyboardEvent) => {
      if (event.ctrlKey && event.key.toLowerCase() === 'f') {
        event.preventDefault()
        searchInput.current?.focus()
        searchInput.current?.select()
      }
      if (event.altKey && event.key === 'ArrowUp') {
        event.preventDefault()
        up()
      }
      if (event.altKey && event.key === 'ArrowLeft') {
        event.preventDefault()
        jump(-1)
      }
      if (event.altKey && event.key === 'ArrowRight') {
        event.preventDefault()
        jump(1)
      }
      if (event.key === 'Escape') {
        select(undefined)
        edit(undefined)
        notify('')
      }
    }
    window.addEventListener('keydown', handle)
    return () => window.removeEventListener('keydown', handle)
  })
  function handleKey(e: KeyboardEvent<HTMLDivElement>) {
    if (!files?.length || e.altKey) return
    const i = files.findIndex((entry) => entry.path === selected)
    if (e.key === 'Backspace') {
      e.preventDefault()
      up()
      return
    }
    if (!e.key.startsWith('Arrow')) return
    const tiles = pane.current?.querySelector('.file-grid')
    const stride = tiles ? getComputedStyle(tiles).gridTemplateColumns.split(' ').length : 1
    const delta = e.key === 'ArrowDown' ? stride : e.key === 'ArrowUp' ? -stride : e.key === 'ArrowRight' ? 1 : -1
    e.preventDefault()
    const next = i < 0 ? 0 : Math.max(0, Math.min(files.length - 1, i + delta))
    select(files[next].path)
    pane.current?.querySelectorAll<HTMLButtonElement>('.file-item')[next]?.focus()
  }

  //endregion

  return (
    <div className="explorer">
      <div className="explorer-nav">
        <div className="nav-buttons">
          <Action label="后退" icon={<ArrowLeftRegular />} disabled={!index} onClick={() => jump(-1)} />
          <Action
            label="前进"
            icon={<ArrowRightRegular />}
            disabled={index === history.length - 1}
            onClick={() => jump(1)}
          />
          <Action label="向上" icon={<ArrowUpRegular />} disabled={!id && !query} onClick={up} />
          <Action label="刷新" icon={<ArrowClockwiseRegular />} onClick={refresh} />
        </div>
        <div className="file-address">
          {address != null ? (
            <input
              aria-label="地址栏"
              autoFocus
              onFocus={(e) => e.target.select()}
              value={address}
              onChange={(e) => edit(e.target.value)}
              onBlur={() => edit(undefined)}
              onKeyDown={(e) => {
                if (e.key === 'Enter' && !e.nativeEvent.isComposing) openAddress(address)
              }}
            />
          ) : (
            <div ref={crumbs} className="crumbs" onClick={startEdit}>
              <button
                aria-label="沙箱主页"
                onClick={(e) => {
                  e.stopPropagation()
                  move(home)
                }}
              >
                <HomeRegular />
                沙箱
              </button>
              {box && (
                <>
                  <ChevronRightRegular />
                  <button
                    onClick={(e) => {
                      e.stopPropagation()
                      move({ ...home, id })
                    }}
                  >
                    {folder}
                  </button>
                </>
              )}
              {parts.map((part, i) => (
                <Fragment key={i}>
                  <ChevronRightRegular />
                  <button
                    onClick={(e) => {
                      e.stopPropagation()
                      move({ id, path: '/' + parts.slice(0, i + 1).join('/'), query: '' })
                    }}
                  >
                    {part}
                  </button>
                </Fragment>
              ))}
              {query && (
                <>
                  <ChevronRightRegular />
                  <span>搜索结果</span>
                </>
              )}
              <button className="edit-address" aria-label="编辑地址" onClick={startEdit} />
            </div>
          )}
        </div>
        <form
          className="file-search"
          onSubmit={(e) => {
            e.preventDefault()
            move({ ...current, query: search.trim() })
          }}
        >
          <input
            ref={searchInput}
            value={search}
            onChange={(e) => setSearch(e.target.value)}
            aria-label="搜索文件"
            placeholder={'在“' + name + '”中搜索'}
          />
          {(search || query) && (
            <button type="button" aria-label="清除搜索" onClick={() => move({ ...current, query: '' })}>
              <DismissRegular />
            </button>
          )}
          <button type="submit" aria-label="搜索">
            <SearchRegular />
          </button>
        </form>
      </div>
      <div className="explorer-tools">
        <Button appearance="subtle" icon={grid ? <ListRegular /> : <GridRegular />} onClick={() => setGrid(!grid)}>
          {grid ? '详细信息' : '大图标'}
        </Button>
        <div className="spacer" />
        <Button
          appearance="subtle"
          icon={<PanelRightRegular />}
          aria-pressed={preview}
          onClick={() => showPreview(!preview)}
        >
          预览
        </Button>
      </div>
      <div className="explorer-content">
        <nav className="file-sidebar" aria-label="文件夹">
          <button className={!id ? 'current' : ''} onClick={() => move(home)}>
            <HomeRegular />
            沙箱
          </button>
          {root.map((entry) => (
            <Fragment key={entry.path}>
              <button className={id === entry.path ? 'current' : ''} onClick={() => open(entry)}>
                <FileIcon entry={entry} />
                <span className="ellipsis">{entry.name}</span>
              </button>
              {entry.sandbox?.scratchpads.map((target) => (
                <button
                  key={target}
                  className="shortcut"
                  title={target}
                  onClick={() => move({ id: entry.path, path: target, query: '' })}
                >
                  <FolderOpenRegular />
                  <span className="ellipsis">{target.split('/').at(-1) || target}</span>
                </button>
              ))}
            </Fragment>
          ))}
        </nav>
        <div
          className="file-main"
          ref={pane}
          onKeyDown={handleKey}
          onClick={(e) => {
            if (e.target === e.currentTarget) select(undefined)
          }}
        >
          {!grid && (
            <div className="file-columns">
              {(Object.keys(columns) as Sort[]).map((k) => (
                <button
                  key={k}
                  onClick={() => {
                    order(k)
                    flip(k === sort ? !reverse : false)
                  }}
                >
                  {columns[k]}
                  {k === sort && (reverse ? <ChevronDownRegular /> : <ChevronUpRegular />)}
                </button>
              ))}
            </div>
          )}
          {error ? (
            <Empty>
              {error}
              <Button onClick={refresh}>重试</Button>
            </Empty>
          ) : !files ? (
            <Spinner size="small" label="正在读取" />
          ) : !files.length ? (
            <Empty>{query ? '没有匹配的项目' : id ? '此文件夹为空' : '尚未配置沙箱'}</Empty>
          ) : (
            <div className={grid ? 'file-grid' : 'file-list'}>
              {files.map((entry, i) => (
                <button
                  key={entry.path}
                  className="file-item"
                  aria-pressed={selected === entry.path}
                  title={entry.path}
                  tabIndex={selected === entry.path || (!item && i === 0) ? 0 : -1}
                  onClick={(e) => {
                    select(entry.path)
                    const folder = entry.kind === 'directory' || entry.kind === 'sandbox'
                    if (e.detail === 0 || (folder && window.matchMedia('(pointer: coarse)').matches)) open(entry)
                  }}
                  onDoubleClick={() => open(entry)}
                >
                  <span className="file-name">
                    <FileIcon entry={entry} />
                    <span className="clip">
                      <span className="ellipsis">{entry.name}</span>
                      {query && id && <small className="ellipsis">{parent(entry.path)}</small>}
                      {entry.sandbox?.hostname && <small className="ellipsis">{entry.sandbox.hostname}</small>}
                    </span>
                  </span>
                  {!grid && (
                    <>
                      <span>{modified(entry)}</span>
                      <span>{fileType(entry)}</span>
                      <span>{entry.kind === 'file' && bytes(entry.size ?? 0)}</span>
                    </>
                  )}
                </button>
              ))}
            </div>
          )}
        </div>
        {preview && <FilePreview key={version} box={box} entry={item} />}
      </div>
      <div className="explorer-status" role="status">
        {files && <span>{files.length} 个项目</span>}
        {item && <span className="ellipsis">已选中 1 个项目　{item.kind === 'file' && bytes(item.size ?? 0)}</span>}
        {listing.data?.truncated && <span>仅显示部分结果，请缩小搜索范围</span>}
        {!!listing.data?.skipped && <span>跳过 {listing.data.skipped} 项</span>}
      </div>
    </div>
  )
}
