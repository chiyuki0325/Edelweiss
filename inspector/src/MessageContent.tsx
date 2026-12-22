import { memo, type ReactNode } from 'react'
import Markdown, { type Components } from 'react-markdown'
import remarkGfm from 'remark-gfm'
import {
  AttachRegular,
  DocumentTextRegular,
  GifRegular,
  ImageRegular,
  MicRegular,
  MusicNote2Regular,
  StickerRegular,
  VideoRegular,
  VideoPersonRegular,
  type FluentIcon,
} from '@fluentui/react-icons'
import { JsonText } from './JsonText'
import type { Attachment } from './protocol'

const attachmentTypes = new Map<string, [FluentIcon, string]>([
  ['photo', [ImageRegular, '图片']],
  ['sticker', [StickerRegular, '贴纸']],
  ['animation', [GifRegular, '动图']],
  ['video', [VideoRegular, '视频']],
  ['video_note', [VideoPersonRegular, '视频消息']],
  ['audio', [MusicNote2Regular, '音频']],
  ['voice', [MicRegular, '语音']],
  ['document', [DocumentTextRegular, '文档']],
])

export function AttachmentLabel({ file }: { file: Attachment }) {
  const [Icon, label] = attachmentTypes.get(file.type) ?? [AttachRegular, file.type || '附件']
  const name = file.fileName || file.file_name || file.path || file.fallbackEmoji || label
  return (
    <span className="attachment" title={label}>
      <Icon aria-label={label} />
      <span>
        {name}
        {file.altText && '　' + file.altText}
      </span>
    </span>
  )
}

export function MessageLink({ href, children }: { href?: string; children: ReactNode }) {
  if (!href || !/^(https?:\/\/|mailto:)/i.test(href)) return <>{children}</>
  return (
    <a className="chat-link" href={href} title={href} target="_blank" rel="noopener noreferrer">
      {children}
    </a>
  )
}

const components: Components = {
  code: ({ className, children }) => (
    <code className={className}>
      {typeof children === 'string' && /^language-jsonc?$/i.test(className ?? '') ? (
        <JsonText text={children} />
      ) : (
        children
      )}
    </code>
  ),
  a: ({ href, children }) => <MessageLink href={href}>{children}</MessageLink>,
  img: ({ alt }) => <AttachmentLabel file={{ type: 'photo', fileName: alt }} />,
  table: ({ children }) => (
    <div className="table-scroll">
      <table>{children}</table>
    </div>
  ),
}
const plugins = [remarkGfm]

export const MessageText = memo(function MessageText({
  text,
  inline = false,
}: {
  text?: string
  inline?: boolean
}) {
  if (!text) return null
  return (
    <div className={inline ? 'markdown inline' : 'markdown'}>
      <Markdown remarkPlugins={plugins} components={components}>
        {text}
      </Markdown>
    </div>
  )
})
