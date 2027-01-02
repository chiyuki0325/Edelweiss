import {
  AppsListRegular,
  ArrowDownloadRegular,
  BotAddRegular,
  ChatArrowBackRegular,
  ChatOffRegular,
  DismissCircleRegular,
  DocumentArrowDownRegular,
  EditRegular,
  EmojiAddRegular,
  GlobeRegular,
  ImageRegular,
  ImageSearchRegular,
  PlugConnectedRegular,
  PuzzlePieceRegular,
  SearchRegular,
  SendRegular,
  WindowConsoleRegular,
  type FluentIcon,
} from '@fluentui/react-icons'
import { capabilityNames, type Content } from './protocol'

const tools = new Map<string, { title: string; icon: FluentIcon }>([
  ['bash', { title: '执行 Shell 命令', icon: WindowConsoleRegular }],
  ['web_search', { title: '搜索网页', icon: SearchRegular }],
  ['web_fetch', { title: '读取网页', icon: GlobeRegular }],
  ['export_history', { title: '导出会话历史', icon: DocumentArrowDownRegular }],
  ['send_message', { title: '发送消息', icon: SendRegular }],
  ['edit_message', { title: '编辑消息', icon: EditRegular }],
  ['react_message', { title: capabilityNames.reaction, icon: EmojiAddRegular }],
  ['call_platform_api', { title: capabilityNames.platformApi, icon: PlugConnectedRegular }],
  ['download_attachment', { title: '下载附件', icon: ArrowDownloadRegular }],
  ['read_image', { title: '查看图片', icon: ImageRegular }],
  ['ask_about_image', { title: '向视觉模型提问', icon: ImageSearchRegular }],
  ['stay_silent', { title: '保持沉默', icon: ChatOffRegular }],
  ['spawn_agent', { title: '创建子代理', icon: BotAddRegular }],
  ['message_agent', { title: '向其他 Agent 发信', icon: ChatArrowBackRegular }],
  ['kill_task', { title: '终止后台任务', icon: DismissCircleRegular }],
  ['list_mcp_tools', { title: '列出 MCP 工具', icon: AppsListRegular }],
  ['call_mcp_tool', { title: '调用 MCP 工具', icon: PlugConnectedRegular }],
  ['list_mcp_resources', { title: '列出 MCP 资源', icon: AppsListRegular }],
  ['read_mcp_resource', { title: '读取 MCP 资源', icon: DocumentArrowDownRegular }],
])

export function toolTitle(name: string) {
  return tools.get(name)?.title ?? name
}

export function ToolIcon({ name }: { name?: string }) {
  const Icon = tools.get(name ?? '')?.icon ?? PuzzlePieceRegular
  return <Icon aria-hidden />
}

function text(value: unknown) {
  return typeof value === 'string' ? value.trim() : typeof value === 'number' ? String(value) : ''
}

function preview(name: string, args: Record<string, unknown>) {
  switch (name) {
    case 'send_message': {
      const files = Array.isArray(args.attachments)
        ? args.attachments.map((f) => text(f?.file_name) || text(f?.path)).filter(Boolean)
        : []
      return [text(args.text), ...files].filter(Boolean).join('  ')
    }
    case 'bash':
      return text(args.command)
    case 'export_history':
      return toolTitle(name)
    case 'web_search':
      return text(args.query)
    case 'web_fetch':
      return text(args.url)
    case 'stay_silent':
      return text(args.reason)
    case 'spawn_agent':
      return text(args.task)
    case 'message_agent':
      return [text(args.to), text(args.message)].filter(Boolean).join(' → ')
    case 'react_message': {
      const id = text(args.message_id)
      return [text(args.emoji), id && '#' + id].filter(Boolean).join('  ')
    }
    case 'call_platform_api':
      return text(args.method)
    case 'download_attachment':
    case 'read_image':
      return text(args.path) || text(args.file_id) || text(args.image_id)
    case 'ask_about_image':
      return text(args.question)
    case 'kill_task':
      return '终止任务 #' + text(args.task_id)
    case 'list_mcp_resources':
      return text(args.server) || toolTitle(name)
    case 'read_mcp_resource':
      return text(args.uri)
    default:
      return text(args.text) || text(args.query) || text(args.path) || text(args.url)
  }
}

export function describeCall(call: Content) {
  const args =
    call.arguments && typeof call.arguments === 'object' ? (call.arguments as Record<string, unknown>) : {}
  const name = call.name ?? ''
  const body = preview(name, args) || text(call.arguments) || name
  const notes = [
    ...new Set([args.reason, args.original_motivation, args.intention].map(text).filter((v) => v && v !== body)),
  ]
  return { name, body, notes, monospace: name === 'bash' }
}
