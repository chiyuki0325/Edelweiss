import {
  AppsListRegular,
  ArrowDownloadRegular,
  BotAddRegular,
  ChatArrowBackRegular,
  ChatOffRegular,
  DatabaseSearchRegular,
  DismissCircleRegular,
  DocumentArrowDownRegular,
  EmojiAddRegular,
  GlobeRegular,
  ImageRegular,
  ImageSearchRegular,
  PlugConnectedRegular,
  PuzzlePieceRegular,
  SearchRegular,
  SendRegular,
  TargetRegular,
  WindowConsoleRegular,
  type FluentIcon,
} from '@fluentui/react-icons'
import type { Content } from './protocol'

const icons = new Map<string, FluentIcon>([
  ['bash', WindowConsoleRegular],
  ['web_search', SearchRegular],
  ['web_fetch', GlobeRegular],
  ['query_history', DatabaseSearchRegular],
  ['send_message', SendRegular],
  ['react_message', EmojiAddRegular],
  ['call_platform_api', PlugConnectedRegular],
  ['download_attachment', ArrowDownloadRegular],
  ['read_image', ImageRegular],
  ['ask_about_image', ImageSearchRegular],
  ['enter_focus', TargetRegular],
  ['stay_silent', ChatOffRegular],
  ['spawn_agent', BotAddRegular],
  ['message_agent', ChatArrowBackRegular],
  ['kill_task', DismissCircleRegular],
  ['list_mcp_resources', AppsListRegular],
  ['read_mcp_resource', DocumentArrowDownRegular],
])

export function ToolIcon({ name }: { name?: string }) {
  const Icon = icons.get(name ?? '') ?? PuzzlePieceRegular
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
    case 'query_history':
      return text(args.sql)
    case 'web_search':
      return text(args.query)
    case 'web_fetch':
      return text(args.url)
    case 'stay_silent':
      return text(args.reason)
    case 'enter_focus':
      return '进入专注模式'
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
      return text(args.server) || '列出 MCP 资源'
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
  return { name, body, notes, monospace: name === 'bash' || name === 'query_history' }
}
