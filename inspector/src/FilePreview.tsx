import {
  CodeColor,
  DocumentColor,
  DocumentPdfRegular,
  DocumentTextColor,
  FolderZipRegular,
  HeadphonesColor,
  ImageColor,
  LinkRegular,
  TableColor,
  VideoColor,
} from '@fluentui/react-icons'
import { useRead, bytes, type Sandbox } from './sandboxes'
import { JsonText } from './JsonText'
import { Spinner } from './ui'

export interface Entry {
  kind: 'directory' | 'file' | 'link' | 'special' | 'sandbox'
  name: string
  path: string
  size?: number
  modified?: number
  mode?: string
  sandbox?: Sandbox
}

const formats = [
  [/^(jpg|jpeg|bmp|ico|webp|gif|png|svg|heic|avif)$/i, '图片', ImageColor],
  [/^(mp4|mkv|mov|avi|webm)$/i, '视频', VideoColor],
  [/^(mp3|wav|ogg|flac|m4a|opus)$/i, '音频', HeadphonesColor],
  [/^(zip|tar|gz|bz2|xz|rar|7z|zst)$/i, '压缩文件', FolderZipRegular],
  [/^(json|ts|toml|html|xml|js|tsx|jsx|kt|css|rs|c|py|java|cpp|yml|yaml|go|sh|sql)$/i, '代码', CodeColor],
  [/^(csv|tsv|xlsx?)$/i, '电子表格', TableColor],
  [/^(txt|md|log|rtf|docx?)$/i, '文档', DocumentTextColor],
  [/^pdf$/i, 'PDF 文档', DocumentPdfRegular],
] as const

export function fileType(entry: Entry) {
  if (entry.kind === 'sandbox') return '沙箱'
  if (entry.kind === 'directory') return '文件夹'
  if (entry.kind === 'link') return '符号链接'
  if (entry.kind === 'special') return '特殊文件'
  const ext = entry.name.match(/\.(\w{1,10})$/)?.[1]
  if (!ext) return '文件'
  const type = formats.find(([pattern]) => pattern.test(ext))?.[1]
  return type === 'PDF 文档' ? type : ext.toUpperCase() + ' ' + (type ?? '文件')
}

export function FileIcon({ entry }: { entry: Entry }) {
  if (entry.kind === 'sandbox' || entry.kind === 'directory')
    return <img src="./folder.svg" alt="" draggable={false} />
  const ext = entry.name.split('.').pop() ?? ''
  const Icon =
    entry.kind === 'link' ? LinkRegular : (formats.find(([pattern]) => pattern.test(ext))?.[2] ?? DocumentColor)
  return <Icon aria-hidden />
}

const dates = new Intl.DateTimeFormat('zh-CN', {
  year: 'numeric',
  month: '2-digit',
  day: '2-digit',
  hour: '2-digit',
  minute: '2-digit',
  hour12: false,
})
export const modified = (entry: Entry) => (entry.modified == null ? '' : dates.format(entry.modified))

interface Preview {
  type: 'image' | 'text' | 'binary'
  data: string
  mime?: string
  truncated: boolean
}

export function FilePreview({ box, entry }: { box?: Sandbox; entry?: Entry }) {
  const source =
    entry?.kind === 'file' && box
      ? 'api/sandboxes/' + box.id + '/preview?' + new URLSearchParams({ path: entry.path })
      : undefined
  const { data, error } = useRead<Preview>(source)
  if (!entry)
    return (
      <aside className="file-preview empty-preview">
        <DocumentTextColor />
        <span>选择要预览的文件</span>
      </aside>
    )
  const image = data?.type === 'image' && data.data
  return (
    <aside className="file-preview" aria-label="预览窗格">
      <div className="preview-surface">
        {error ? (
          <span className="failure-summary">{error}</span>
        ) : source && !data ? (
          <Spinner size="small" label="正在读取" />
        ) : image ? (
          <img className="preview-image" src={'data:' + data.mime + ';base64,' + data.data} alt={entry.name} />
        ) : data && data.type !== 'image' && data.data ? (
          <pre>
            {data.type === 'text' && /\.jsonc?$/i.test(entry.name) ? <JsonText text={data.data} /> : data.data}
          </pre>
        ) : (
          <div className="preview-placeholder">
            <FileIcon entry={entry} />
            {data?.type === 'image' ? '图片超过 1 MB' : entry.kind === 'file' ? '空文件' : null}
          </div>
        )}
      </div>
      {data?.truncated && data.type !== 'image' && (
        <small className="preview-limit">{data.type === 'binary' ? '仅显示前 256 字节' : '仅显示前 64 KB'}</small>
      )}
      <div className="preview-name">
        <FileIcon entry={entry} />
        <strong>{entry.name}</strong>
      </div>
      <dl>
        <dt>类型</dt>
        <dd>{fileType(entry)}</dd>
        {entry.sandbox && (
          <>
            <dt>主机名</dt>
            <dd>{entry.sandbox.hostname ?? '未知'}</dd>
            <dt>关联会话</dt>
            <dd>{entry.sandbox.chats.length}</dd>
          </>
        )}
        {entry.kind === 'file' && (
          <>
            <dt>大小</dt>
            <dd>{bytes(entry.size ?? 0)}</dd>
          </>
        )}
        {entry.modified != null && (
          <>
            <dt>修改时间</dt>
            <dd>{modified(entry)}</dd>
          </>
        )}
        {entry.mode && (
          <>
            <dt>权限</dt>
            <dd>
              <code>{entry.mode}</code>
            </dd>
          </>
        )}
        {box && (
          <>
            <dt>路径</dt>
            <dd>{entry.path}</dd>
          </>
        )}
      </dl>
    </aside>
  )
}
